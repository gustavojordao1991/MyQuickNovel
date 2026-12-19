package com.lagradost.quicknovel.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SharedSweetSpotManagerTest {

    @Test
    fun parsesValidCatalogAndClampsExtremeValues() {
        val json = """
            {
              "version": 1,
              "updatedAt": "2026-12-19T18:57:00Z",
              "providers": {
                "Central Novel": { "concurrency": 8, "delayMs": 150 },
                "Extreme": { "concurrency": 99, "delayMs": 0 }
              }
            }
        """.trimIndent()

        val catalog = SharedSweetSpotManager.parseCatalog(json)
        assertNotNull(catalog)

        val central = SharedSweetSpotManager.sanitizeEntry(catalog?.providers?.get("Central Novel"))
        assertEquals(DownloadSweetSpot(8, 150L), central)

        val extreme = SharedSweetSpotManager.sanitizeEntry(catalog?.providers?.get("Extreme"))
        assertEquals(
            DownloadSweetSpot(
                AdaptiveDownloadController.DEFAULT_MAX_CONCURRENCY,
                AdaptiveDownloadController.DEFAULT_MIN_DELAY_MS
            ),
            extreme
        )
    }

    @Test
    fun returnsNullOnInvalidJsonOrMissingProvider() {
        assertNull(SharedSweetSpotManager.parseCatalog("not-json"))
        assertNull(SharedSweetSpotManager.parseCatalog("   "))
        assertNull(SharedSweetSpotManager.sanitizeEntry(null))
    }

    @Test
    fun prioritizesLocalThenRemoteThenDefault() {
        val localValid = DownloadSweetSpot(10, 120L)
        val localThrottled = DownloadSweetSpot(2, 2000L)
        val remote = DownloadSweetSpot(9, 140L)

        val fromLocal = SharedSweetSpotManager.chooseInitialSpot(localValid, remote)
        assertEquals("local", fromLocal.source)
        assertEquals(localValid, fromLocal.spot)

        val fromRemote = SharedSweetSpotManager.chooseInitialSpot(localThrottled, remote)
        assertEquals("remote", fromRemote.source)
        assertEquals(remote, fromRemote.spot)

        val fromDefault = SharedSweetSpotManager.chooseInitialSpot(null, null)
        assertEquals("default", fromDefault.source)
        assertEquals(DownloadSweetSpot(8, 300L), fromDefault.spot)
    }
}
