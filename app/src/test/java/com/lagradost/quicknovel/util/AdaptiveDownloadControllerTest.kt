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
    fun reducesDelayProportionallyThenIncreasesConcurrency() = runTest {
        val controller = AdaptiveDownloadController(
            initialConcurrency = 8,
            initialDelayMs = 1200L,
            successesToRamp = 2,
        )

        // High delay (>300ms) drops proportionally by 25%
        repeat(2) { controller.onSuccess() }
        assertEquals(900L, controller.currentDelayMs)

        // Keep ramping down to the safe floor of 80ms
        repeat(40) { controller.onSuccess() }
        assertEquals(80L, controller.currentDelayMs)
        assertTrue("Expected concurrency to climb above 8, got ${controller.currentConcurrency}", controller.currentConcurrency > 8)
        assertTrue("Expected concurrency <= 12, got ${controller.currentConcurrency}", controller.currentConcurrency <= 12)
    }

    @Test
    fun backsOffWithoutCollapsingSoftCapAndRespectsCooldown() = runTest {
        var fakeTime = 1_000L
        val controller = AdaptiveDownloadController(
            initialConcurrency = 12,
            initialDelayMs = 100L,
            errorCooldownMs = 5000L,
            timeProvider = { fakeTime },
        )

        assertTrue(controller.onError())
        // Eases immediately to 9 (x0.75), while softCap stays at 11 (one below failure point)
        assertEquals(9, controller.currentConcurrency)
        assertEquals(11, controller.softCapConcurrency)
        assertEquals(250L, controller.currentDelayMs)

        // Within 5s cooldown: ignores burst errors
        fakeTime += 2_000L
        assertFalse(controller.onError())
        assertEquals(9, controller.currentConcurrency)
        assertEquals(11, controller.softCapConcurrency)

        // After 5s cooldown: backs off again
        fakeTime += 4_000L
        assertTrue(controller.onError())
        assertEquals(6, controller.currentConcurrency)
        assertEquals(8, controller.softCapConcurrency)
        assertEquals(400L, controller.currentDelayMs)
    }

    @Test
    fun neverOverwritesBestStableSpotOnError() = runTest {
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

        // Error drops currentConcurrency, but bestStableSpot remains intact
        controller.onError()
        assertEquals(8, controller.currentConcurrency)
        assertEquals(11, controller.bestStableSpot.concurrency)
        assertEquals(80L, controller.bestStableSpot.delayMs)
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
