package com.lagradost.quicknovel.util

import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.coroutines.CompletableDeferred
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
 * Thread-safe AIMD (Additive Increase, Multiplicative Decrease) controller with fast
 * proportional recovery and anti-block safety bounds:
 *
 * - Defaults: starts at 8 threads / 300ms delay, max 12 threads, min 80ms delay.
 * - On sustained successes (every 6): decreases delay proportionally when high (>300ms),
 *   then trims -50ms down to 80ms, then raises concurrency +1 up to softCapConcurrency.
 * - On errors (5s cooldown): eases concurrency (x0.75) and raises delay immediately,
 *   while lowering softCapConcurrency only to (previousConcurrency - 1) so one rate-limit
 *   wave never permanently locks downloads at 2 threads.
 * - After 25 clean successes, re-probes softCapConcurrency +1 up to maxConcurrency.
 * - Tracks [bestStableSpot] strictly on clean streaks (>= 10 successes) so panicked trough
 *   states are never persisted to DataStore.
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
        const val DEFAULT_DELAY_INCREASE_STEP_MS = 150L
        const val DEFAULT_ERROR_COOLDOWN_MS = 5000L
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

    private var successStreak = 0
    private var cleanAfterErrorStreak = 0
    private var lastErrorBackoffAtMs = Long.MIN_VALUE

    /**
     * Acquires a dynamic concurrency slot, suspending while [inFlight] >= [currentConcurrency].
     */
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
                if (waiters.remove(waiter)) {
                    false
                } else {
                    true
                }
            }
            if (granted) {
                releaseSlot()
            }
            throw t
        }
    }

    /**
     * Releases a previously acquired slot and wakes waiting coroutines up to [currentConcurrency].
     */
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

    /**
     * Records a successful chapter download.
     * Returns true if tuning parameters changed.
     */
    suspend fun onSuccess(): Boolean {
        val toResume = mutableListOf<CompletableDeferred<Unit>>()
        var changed = false
        mutex.withLock {
            successStreak++
            cleanAfterErrorStreak++

            if (cleanAfterErrorStreak >= successesToRaiseSoftCap && softCapConcurrency < maxConcurrency) {
                softCapConcurrency++
                cleanAfterErrorStreak = 0
            }

            if (successStreak >= successesToRamp) {
                successStreak = 0
                if (currentDelayMs > minDelayMs) {
                    val step = if (currentDelayMs > 300L) {
                        maxOf(100L, currentDelayMs / 4L)
                    } else {
                        delayDecreaseStepMs
                    }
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
                        while (inFlight < currentConcurrency && waiters.isNotEmpty()) {
                            inFlight++
                            toResume.add(waiters.removeFirst())
                        }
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
     * Records an error/retry attempt and backs off immediately (subject to [errorCooldownMs]).
     * Never overwrites [bestStableSpot] and never collapses [softCapConcurrency] to the floor.
     */
    suspend fun onError(): Boolean {
        return mutex.withLock {
            val now = timeProvider()
            successStreak = 0
            cleanAfterErrorStreak = 0

            if (lastErrorBackoffAtMs != Long.MIN_VALUE && (now - lastErrorBackoffAtMs) < errorCooldownMs) {
                return@withLock false
            }
            lastErrorBackoffAtMs = now

            val previousConcurrency = currentConcurrency
            val nextConcurrency = floor(previousConcurrency * 0.75)
                .toInt()
                .coerceIn(minConcurrency, maxConcurrency)
            val multiplicativeDelay = (currentDelayMs * 1.5).toLong()
            val additiveDelay = currentDelayMs + delayIncreaseStepMs
            val nextDelay = maxOf(multiplicativeDelay, additiveDelay)
                .coerceIn(minDelayMs, maxDelayMs)

            // Remember one step below the failing point instead of locking at the panicked trough.
            val candidateSoftCap = (previousConcurrency - 1).coerceIn(minConcurrency, maxConcurrency)
            softCapConcurrency = minOf(softCapConcurrency, candidateSoftCap)

            val changed = nextConcurrency != currentConcurrency || nextDelay != currentDelayMs
            currentConcurrency = nextConcurrency
            currentDelayMs = nextDelay
            changed
        }
    }

    fun snapshot(): DownloadSweetSpot = DownloadSweetSpot(
        concurrency = currentConcurrency,
        delayMs = currentDelayMs,
    )

    fun summary(): String =
        "threads=$currentConcurrency, delay=${currentDelayMs}ms, softCap=$softCapConcurrency, best=${bestStableSpot.concurrency}@${bestStableSpot.delayMs}ms"
}
