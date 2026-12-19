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
    fun startsWithExpectedDefaults() {
        val controller = AdaptiveDownloadController()
        assertEquals(10, controller.currentConcurrency)
        assertEquals(300L, controller.currentDelayMs)
        assertEquals(20, controller.softCapConcurrency)
    }

    @Test
    fun reducesDelayThenIncreasesConcurrencyOnSuccessStreak() = runTest {
        val controller = AdaptiveDownloadController(
            initialConcurrency = 10,
            initialDelayMs = 100L,
            successesToRamp = 5,
        )

        repeat(5) { controller.onSuccess() }
        assertEquals(50L, controller.currentDelayMs)
        assertEquals(10, controller.currentConcurrency)

        repeat(5) { controller.onSuccess() }
        assertEquals(0L, controller.currentDelayMs)
        assertEquals(10, controller.currentConcurrency)

        repeat(5) { controller.onSuccess() }
        assertEquals(0L, controller.currentDelayMs)
        assertEquals(11, controller.currentConcurrency)
    }

    @Test
    fun backsOffOnErrorAndLowersSoftCap() = runTest {
        var fakeTime = 1_000L
        val controller = AdaptiveDownloadController(
            initialConcurrency = 12,
            initialDelayMs = 100L,
            errorCooldownMs = 1500L,
            timeProvider = { fakeTime },
        )

        val changed = controller.onError()
        assertTrue(changed)
        assertEquals(9, controller.currentConcurrency)
        assertEquals(250L, controller.currentDelayMs)
        assertEquals(9, controller.softCapConcurrency)

        // Within cooldown window: should not double-penalize the same burst
        fakeTime += 500L
        val changedWithinCooldown = controller.onError()
        assertFalse(changedWithinCooldown)
        assertEquals(9, controller.currentConcurrency)

        // After cooldown window: backs off further
        fakeTime += 2_000L
        assertTrue(controller.onError())
        assertEquals(6, controller.currentConcurrency)
        assertEquals(400L, controller.currentDelayMs)
    }

    @Test
    fun respectsMinAndMaxBounds() = runTest {
        var fakeTime = 10_000L
        val controller = AdaptiveDownloadController(
            initialConcurrency = 2,
            initialDelayMs = 1950L,
            minConcurrency = 2,
            maxConcurrency = 4,
            minDelayMs = 0L,
            maxDelayMs = 2000L,
            successesToRamp = 1,
            errorCooldownMs = 0L,
            timeProvider = { fakeTime },
        )

        controller.onError()
        assertEquals(2, controller.currentConcurrency)
        assertEquals(2000L, controller.currentDelayMs)

        val fastController = AdaptiveDownloadController(
            initialConcurrency = 3,
            initialDelayMs = 0L,
            minConcurrency = 2,
            maxConcurrency = 4,
            successesToRamp = 1,
        )
        repeat(10) { fastController.onSuccess() }
        assertEquals(4, fastController.currentConcurrency)
        assertEquals(0L, fastController.currentDelayMs)
    }

    @Test
    fun neverExceedsCurrentConcurrencyInFlight() = runTest {
        val controller = AdaptiveDownloadController(
            initialConcurrency = 4,
            initialDelayMs = 0L,
            minConcurrency = 2,
            maxConcurrency = 4,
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
