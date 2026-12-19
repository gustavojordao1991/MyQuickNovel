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
 * Thread-safe AIMD (Additive Increase, Multiplicative Decrease) controller that dynamically
 * adjusts both download concurrency (threads/coroutines in flight) and inter-chapter delay.
 *
 * - Starts at [initialConcurrency] (default 10) and [initialDelayMs] (default 300ms).
 * - On sustained successes, first lowers delayMs toward [minDelayMs] (0ms), then increases
 *   concurrency toward the current [softCapConcurrency].
 * - On errors, immediately reduces concurrency and increases delayMs, lowering the soft cap
 *   to settle just below the server's error threshold (the "sweet spot").
 * - After a long clean streak without errors, slowly raises the soft cap by +1 to re-probe.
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
        const val DEFAULT_INITIAL_CONCURRENCY = 10
        const val DEFAULT_INITIAL_DELAY_MS = 300L
        const val DEFAULT_MIN_CONCURRENCY = 2
        const val DEFAULT_MAX_CONCURRENCY = 20
        const val DEFAULT_MIN_DELAY_MS = 0L
        const val DEFAULT_MAX_DELAY_MS = 2000L
        const val DEFAULT_SUCCESSES_TO_RAMP = 10
        const val DEFAULT_SUCCESSES_TO_RAISE_SOFT_CAP = 40
        const val DEFAULT_DELAY_DECREASE_STEP_MS = 50L
        const val DEFAULT_DELAY_INCREASE_STEP_MS = 150L
        const val DEFAULT_ERROR_COOLDOWN_MS = 1500L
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
            // If cancelled while waiting, release the slot if it was already granted to us.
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
                    val nextDelay = (currentDelayMs - delayDecreaseStepMs).coerceAtLeast(minDelayMs)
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
        }
        toResume.forEach { it.complete(Unit) }
        return changed
    }

    /**
     * Records an error/retry attempt and backs off immediately (subject to [errorCooldownMs]).
     * Returns true if tuning parameters changed.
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

            val nextConcurrency = floor(currentConcurrency * 0.75)
                .toInt()
                .coerceIn(minConcurrency, maxConcurrency)
            val multiplicativeDelay = (currentDelayMs * 1.5).toLong()
            val additiveDelay = currentDelayMs + delayIncreaseStepMs
            val nextDelay = maxOf(multiplicativeDelay, additiveDelay)
                .coerceIn(minDelayMs, maxDelayMs)

            val changed = nextConcurrency != currentConcurrency || nextDelay != currentDelayMs
            currentConcurrency = nextConcurrency
            currentDelayMs = nextDelay
            softCapConcurrency = nextConcurrency.coerceIn(minConcurrency, maxConcurrency)
            changed
        }
    }

    fun snapshot(): DownloadSweetSpot = DownloadSweetSpot(
        concurrency = currentConcurrency,
        delayMs = currentDelayMs,
    )

    fun summary(): String =
        "threads=$currentConcurrency, delay=${currentDelayMs}ms, softCap=$softCapConcurrency"
}
