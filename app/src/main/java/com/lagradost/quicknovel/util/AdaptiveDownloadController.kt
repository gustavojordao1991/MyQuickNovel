package com.lagradost.quicknovel.util

import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.floor

/**
 * Persisted tuning state discovered for a specific provider.
 */
data class DownloadSweetSpot(
    @JsonProperty("concurrency") val concurrency: Int = AdaptiveDownloadController.DEFAULT_INITIAL_CONCURRENCY,
    @JsonProperty("delayMs") val delayMs: Long = AdaptiveDownloadController.DEFAULT_INITIAL_DELAY_MS,
)

/**
 * Thread-safe AIMD controller tuned to stay near [bestStableSpot] (the fast cruise speed
 * observed on a fresh start/redownload):
 *
 * - Tracks a sliding window of the last [errorWindowSize] outcomes.
 * - Ignores isolated transient errors: only backs off when the failure rate reaches
 *   [errorRateThreshold] (>= 30% with >= 6 samples) or on >= 3 consecutive errors.
 * - Checks [errorCooldownMs] BEFORE resetting streaks so bursts never starve recovery.
 * - Uses a softer backoff (x0.85 concurrency, +50% delay) and snaps back to [bestStableSpot]
 *   after 10 clean successes.
 * - Exposes a shared [awaitCooldown] gate so jobs cool down together without holding slots.
 */
class AdaptiveDownloadController(
    initialConcurrency: Int = DEFAULT_INITIAL_CONCURRENCY,
    initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
    val minConcurrency: Int = DEFAULT_MIN_CONCURRENCY,
    val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    val minDelayMs: Long = DEFAULT_MIN_DELAY_MS,
    val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    private val successesToRamp: Int = DEFAULT_SUCCESSES_TO_RAMP,
    private val successesToRaiseSoftCap: Int = DEFAULT_SUCCESSES_TO_RAISE_SOFT_CAP,
    private val delayDecreaseStepMs: Long = DEFAULT_DELAY_DECREASE_STEP_MS,
    private val delayIncreaseStepMs: Long = DEFAULT_DELAY_INCREASE_STEP_MS,
    private val errorCooldownMs: Long = DEFAULT_ERROR_COOLDOWN_MS,
    private val errorWindowSize: Int = DEFAULT_ERROR_WINDOW_SIZE,
    private val errorRateThreshold: Double = DEFAULT_ERROR_RATE_THRESHOLD,
    private val minSamplesForRate: Int = DEFAULT_MIN_SAMPLES_FOR_RATE,
    private val consecutiveErrorsToBackoff: Int = DEFAULT_CONSECUTIVE_ERRORS_TO_BACKOFF,
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val DEFAULT_INITIAL_CONCURRENCY = 8
        const val DEFAULT_INITIAL_DELAY_MS = 300L
        const val DEFAULT_MIN_CONCURRENCY = 2
        const val DEFAULT_MAX_CONCURRENCY = 12
        const val DEFAULT_MIN_DELAY_MS = 80L
        const val DEFAULT_MAX_DELAY_MS = 2000L
        const val DEFAULT_SUCCESSES_TO_RAMP = 6
        const val DEFAULT_SUCCESSES_TO_RAISE_SOFT_CAP = 25
        const val DEFAULT_DELAY_DECREASE_STEP_MS = 50L
        const val DEFAULT_DELAY_INCREASE_STEP_MS = 100L
        const val DEFAULT_ERROR_COOLDOWN_MS = 5000L
        const val DEFAULT_ERROR_WINDOW_SIZE = 20
        const val DEFAULT_ERROR_RATE_THRESHOLD = 0.30
        const val DEFAULT_MIN_SAMPLES_FOR_RATE = 6
        const val DEFAULT_CONSECUTIVE_ERRORS_TO_BACKOFF = 3
        const val STABLE_STREAK_TO_SAVE = 10

        /**
         * Guards against loading an overly throttled trough persisted by older versions.
         */
        fun sanitizeSavedSpot(saved: DownloadSweetSpot?): DownloadSweetSpot {
            if (saved == null || saved.concurrency < 6 || saved.delayMs > 600L) {
                return DownloadSweetSpot(DEFAULT_INITIAL_CONCURRENCY, DEFAULT_INITIAL_DELAY_MS)
            }
            return DownloadSweetSpot(
                concurrency = saved.concurrency.coerceIn(DEFAULT_MIN_CONCURRENCY, DEFAULT_MAX_CONCURRENCY),
                delayMs = saved.delayMs.coerceIn(DEFAULT_MIN_DELAY_MS, DEFAULT_MAX_DELAY_MS),
            )
        }
    }

    private val mutex = Mutex()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()
    private val recentOutcomes = ArrayDeque<Boolean>() // true = success, false = error
    private var inFlight = 0

    @Volatile
    var currentConcurrency: Int = initialConcurrency.coerceIn(minConcurrency, maxConcurrency)
        private set

    @Volatile
    var currentDelayMs: Long = initialDelayMs.coerceIn(minDelayMs, maxDelayMs)
        private set

    @Volatile
    var softCapConcurrency: Int = maxConcurrency
        private set

    @Volatile
    var bestStableSpot: DownloadSweetSpot = DownloadSweetSpot(currentConcurrency, currentDelayMs)
        private set

    @Volatile
    var globalCooldownUntilMs: Long = 0L
        private set

    private var successStreak = 0
    private var cleanAfterErrorStreak = 0
    private var consecutiveErrors = 0
    private var lastErrorBackoffAtMs = Long.MIN_VALUE

    private fun recordOutcome(success: Boolean) {
        if (recentOutcomes.size >= errorWindowSize) {
            recentOutcomes.removeFirst()
        }
        recentOutcomes.addLast(success)
    }

    fun currentErrorRate(): Double {
        if (recentOutcomes.isEmpty()) return 0.0
        val errors = recentOutcomes.count { !it }
        return errors.toDouble() / recentOutcomes.size.toDouble()
    }

    fun triggerGlobalCooldown(durationMs: Long) {
        val target = timeProvider() + durationMs
        if (target > globalCooldownUntilMs) {
            globalCooldownUntilMs = target
        }
    }

    /**
     * Waits out any active global cooldown in 250ms slices so Pause/Stop aborts immediately.
     */
    suspend fun awaitCooldown(shouldAbort: () -> Boolean) {
        while (true) {
            if (shouldAbort()) return
            val remaining = globalCooldownUntilMs - timeProvider()
            if (remaining <= 0L) return
            delay(minOf(250L, remaining))
        }
    }

    suspend fun acquireSlot() {
        val waiter: CompletableDeferred<Unit>
        mutex.withLock {
            if (inFlight < currentConcurrency && waiters.isEmpty()) {
                inFlight++
                return
            }
            waiter = CompletableDeferred()
            waiters.addLast(waiter)
        }
        try {
            waiter.await()
        } catch (t: Throwable) {
            val granted = mutex.withLock {
                if (waiters.remove(waiter)) false else true
            }
            if (granted) releaseSlot()
            throw t
        }
    }

    suspend fun releaseSlot() {
        val toResume = mutableListOf<CompletableDeferred<Unit>>()
        mutex.withLock {
            if (inFlight > 0) inFlight--
            while (inFlight < currentConcurrency && waiters.isNotEmpty()) {
                inFlight++
                toResume.add(waiters.removeFirst())
            }
        }
        toResume.forEach { it.complete(Unit) }
    }

    private fun wakeWaitersLocked(out: MutableList<CompletableDeferred<Unit>>) {
        while (inFlight < currentConcurrency && waiters.isNotEmpty()) {
            inFlight++
            out.add(waiters.removeFirst())
        }
    }

    suspend fun onSuccess(): Boolean {
        val toResume = mutableListOf<CompletableDeferred<Unit>>()
        var changed = false
        mutex.withLock {
            recordOutcome(true)
            consecutiveErrors = 0
            successStreak++
            cleanAfterErrorStreak++

            // Fast return to cruise speed (bestStableSpot) after a short clean streak.
            if (cleanAfterErrorStreak >= STABLE_STREAK_TO_SAVE &&
                (currentConcurrency < bestStableSpot.concurrency || currentDelayMs > bestStableSpot.delayMs)
            ) {
                currentConcurrency = bestStableSpot.concurrency.coerceIn(minConcurrency, maxConcurrency)
                currentDelayMs = bestStableSpot.delayMs.coerceIn(minDelayMs, maxDelayMs)
                changed = true
                wakeWaitersLocked(toResume)
            }

            if (cleanAfterErrorStreak >= successesToRaiseSoftCap && softCapConcurrency < maxConcurrency) {
                softCapConcurrency++
                cleanAfterErrorStreak = 0
            }

            if (successStreak >= successesToRamp) {
                successStreak = 0
                if (currentDelayMs > minDelayMs) {
                    val step = if (currentDelayMs > 300L) maxOf(100L, currentDelayMs / 4L) else delayDecreaseStepMs
                    val nextDelay = (currentDelayMs - step).coerceAtLeast(minDelayMs)
                    if (nextDelay != currentDelayMs) {
                        currentDelayMs = nextDelay
                        changed = true
                    }
                } else if (currentConcurrency < softCapConcurrency) {
                    val nextConcurrency = (currentConcurrency + 1).coerceAtMost(softCapConcurrency)
                    if (nextConcurrency != currentConcurrency) {
                        currentConcurrency = nextConcurrency
                        changed = true
                        wakeWaitersLocked(toResume)
                    }
                }
            }

            if (cleanAfterErrorStreak >= STABLE_STREAK_TO_SAVE) {
                val isBetter = currentConcurrency > bestStableSpot.concurrency ||
                    (currentConcurrency == bestStableSpot.concurrency && currentDelayMs < bestStableSpot.delayMs)
                if (isBetter) {
                    bestStableSpot = DownloadSweetSpot(currentConcurrency, currentDelayMs)
                }
            }
        }
        toResume.forEach { it.complete(Unit) }
        return changed
    }

    /**
     * Records an error/retry attempt. Only backs off when the sliding window error rate
     * reaches [errorRateThreshold] or consecutive errors reach [consecutiveErrorsToBackoff].
     * Checks [errorCooldownMs] BEFORE resetting streaks so isolated/burst errors never starve recovery.
     */
    suspend fun onError(): Boolean {
        return mutex.withLock {
            val now = timeProvider()
            recordOutcome(false)
            consecutiveErrors++

            val rate = currentErrorRate()
            val shouldBackoff = (recentOutcomes.size >= minSamplesForRate && rate >= errorRateThreshold) ||
                consecutiveErrors >= consecutiveErrorsToBackoff

            if (!shouldBackoff) {
                return@withLock false
            }

            if (lastErrorBackoffAtMs != Long.MIN_VALUE && (now - lastErrorBackoffAtMs) < errorCooldownMs) {
                return@withLock false
            }
            lastErrorBackoffAtMs = now
            successStreak = 0
            cleanAfterErrorStreak = 0

            val previousConcurrency = currentConcurrency
            val floorNearBest = (bestStableSpot.concurrency - 2).coerceAtLeast(minConcurrency)
            val nextConcurrency = floor(previousConcurrency * 0.85)
                .toInt()
                .coerceIn(minOf(floorNearBest, previousConcurrency), maxConcurrency)
                .coerceIn(minConcurrency, maxConcurrency)
            val multiplicativeDelay = (currentDelayMs * 1.5).toLong()
            val additiveDelay = currentDelayMs + delayIncreaseStepMs
            val nextDelay = maxOf(multiplicativeDelay, additiveDelay)
                .coerceIn(minDelayMs, maxDelayMs)

            val candidateSoftCap = (previousConcurrency - 1).coerceIn(minConcurrency, maxConcurrency)
            softCapConcurrency = minOf(softCapConcurrency, candidateSoftCap)

            // Share a brief global cooldown (3s..8s) instead of holding slots asleep.
            val cooldownMs = if (rate >= 0.60) 8_000L else 3_000L
            triggerGlobalCooldown(cooldownMs)

            val changed = nextConcurrency != currentConcurrency || nextDelay != currentDelayMs
            currentConcurrency = nextConcurrency
            currentDelayMs = nextDelay
            changed
        }
    }

    /**
     * Resets back to [bestStableSpot] after an automatic global cooldown recovery.
     */
    suspend fun resetToBestStableSpot() {
        val toResume = mutableListOf<CompletableDeferred<Unit>>()
        mutex.withLock {
            recentOutcomes.clear()
            consecutiveErrors = 0
            successStreak = 0
            cleanAfterErrorStreak = 0
            currentConcurrency = bestStableSpot.concurrency.coerceIn(minConcurrency, maxConcurrency)
            currentDelayMs = bestStableSpot.delayMs.coerceIn(minDelayMs, maxDelayMs)
            softCapConcurrency = maxOf(softCapConcurrency, currentConcurrency)
            wakeWaitersLocked(toResume)
        }
        toResume.forEach { it.complete(Unit) }
    }

    fun snapshot(): DownloadSweetSpot = DownloadSweetSpot(
        concurrency = currentConcurrency,
        delayMs = currentDelayMs,
    )

    fun summary(): String =
        "threads=$currentConcurrency, delay=${currentDelayMs}ms, softCap=$softCapConcurrency, errRate=${(currentErrorRate() * 100).toInt()}%, best=${bestStableSpot.concurrency}@${bestStableSpot.delayMs}ms"
}
