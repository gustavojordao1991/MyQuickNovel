package com.lagradost.quicknovel.util

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AdaptiveDownloadControllerTest {

    @Test
    fun startsWithSafeAntiBlockDefaults() {
        val controller = AdaptiveDownloadController()
        assertEquals(8, controller.currentConcurrency)
        assertEquals(300L, controller.currentDelayMs)
        assertEquals(12, controller.maxConcurrency)
        assertEquals(80L, controller.minDelayMs)
        assertEquals(12, controller.softCapConcurrency)
    }

    @Test
    fun ignoresIsolatedErrorWithoutResettingRecovery() = runTest {
        var fakeTime = 1_000L
        val controller = AdaptiveDownloadController(
            initialConcurrency = 8,
            initialDelayMs = 150L,
            successesToRamp = 10,
            timeProvider = { fakeTime },
        )

        repeat(6) { controller.onSuccess() }
        // 1 isolated error out of 7 attempts (~14% < 30%): must NOT back off
        assertFalse(controller.onError())
        assertEquals(8, controller.currentConcurrency)
        assertEquals(150L, controller.currentDelayMs)
    }

    @Test
    fun backsOffOnHighErrorRateAndRespectsCooldown() = runTest {
        var fakeTime = 1_000L
        val controller = AdaptiveDownloadController(
            initialConcurrency = 12,
            initialDelayMs = 100L,
            errorCooldownMs = 5000L,
            timeProvider = { fakeTime },
        )

        // 3 consecutive errors trigger backoff
        assertFalse(controller.onError())
        assertFalse(controller.onError())
        assertTrue(controller.onError())
        assertEquals(10, controller.currentConcurrency) // floor(12 * 0.85) = 10
        assertEquals(11, controller.softCapConcurrency)
        assertEquals(200L, controller.currentDelayMs)
        assertTrue(controller.globalCooldownUntilMs > fakeTime)

        // Within 5s cooldown: ignores burst errors
        fakeTime += 2_000L
        assertFalse(controller.onError())
        assertEquals(10, controller.currentConcurrency)

        // After 5s cooldown: backs off again
        fakeTime += 4_000L
        assertTrue(controller.onError())
        assertTrue(controller.currentConcurrency <= 10)
    }

    @Test
    fun returnsToBestStableSpotAfterCleanStreak() = runTest {
        var fakeTime = 1_000L
        val controller = AdaptiveDownloadController(
            initialConcurrency = 10,
            initialDelayMs = 80L,
            successesToRamp = 10,
            timeProvider = { fakeTime },
        )

        repeat(10) { controller.onSuccess() }
        assertEquals(11, controller.bestStableSpot.concurrency)
        assertEquals(80L, controller.bestStableSpot.delayMs)

        // Trigger backoff with 3 consecutive errors
        controller.onError()
        controller.onError()
        assertTrue(controller.onError())
        assertTrue(controller.currentConcurrency < 11)

        // After 10 clean successes, snaps back to bestStableSpot
        repeat(10) { controller.onSuccess() }
        assertEquals(11, controller.currentConcurrency)
        assertEquals(80L, controller.currentDelayMs)
    }

    @Test
    fun resetToBestStableSpotClearsErrorWindow() = runTest {
        val controller = AdaptiveDownloadController(initialConcurrency = 10, initialDelayMs = 100L)
        repeat(3) { controller.onError() }
        assertTrue(controller.currentErrorRate() > 0.0)

        controller.resetToBestStableSpot()
        assertEquals(0.0, controller.currentErrorRate(), 0.0001)
        assertEquals(10, controller.currentConcurrency)
        assertEquals(100L, controller.currentDelayMs)
    }

    @Test
    fun sanitizesOverlyThrottledSavedSpots() {
        val throttled = AdaptiveDownloadController.sanitizeSavedSpot(DownloadSweetSpot(2, 2000L))
        assertEquals(8, throttled.concurrency)
        assertEquals(300L, throttled.delayMs)

        val valid = AdaptiveDownloadController.sanitizeSavedSpot(DownloadSweetSpot(10, 120L))
        assertEquals(10, valid.concurrency)
        assertEquals(120L, valid.delayMs)
    }

    @Test
    fun neverExceedsCurrentConcurrencyInFlight() = runTest {
        val controller = AdaptiveDownloadController(
            initialConcurrency = 4,
            initialDelayMs = 0L,
            minConcurrency = 2,
            maxConcurrency = 4,
            minDelayMs = 0L,
        )
        val inFlight = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)

        (1..20).map {
            async {
                controller.acquireSlot()
                try {
                    val now = inFlight.incrementAndGet()
                    maxObserved.accumulateAndGet(now, ::maxOf)
                    delay(10)
                } finally {
                    inFlight.decrementAndGet()
                    controller.releaseSlot()
                }
            }
        }.awaitAll()

        assertTrue("Expected maxObserved <= 4, got ${maxObserved.get()}", maxObserved.get() <= 4)
    }
}
