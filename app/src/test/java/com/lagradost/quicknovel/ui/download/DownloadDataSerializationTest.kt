package com.lagradost.quicknovel.ui.download

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.quicknovel.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadDataSerializationTest {

    @Test
    fun roundTripsDownloadDataLoadedSafely() {
        val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

        val original = DownloadFragment.DownloadDataLoaded(
            source = "https://centralnovel.com/series/shadow-slave-20260913/",
            name = "Shadow Slave",
            author = "Guiltythree",
            posterUrl = "https://example.com/cover.png",
            rating = 950,
            peopleVoted = 100,
            views = 1000,
            synopsis = "Synopsis",
            tags = listOf("Ação", "Fantasia"),
            apiName = "Central Novel",
            readCount = 10,
            downloadedCount = 40L,
            downloadedTotal = 3255L,
            ETA = "5m",
            state = DownloadState.IsPaused,
            id = 12345,
            generating = false,
            lastUpdated = 1000L,
            lastDownloaded = 2000L,
        )

        val json = mapper.writeValueAsString(original)
        val restored = mapper.readValue<DownloadFragment.DownloadDataLoaded>(json)

        assertEquals(original.id, restored.id)
        assertEquals(original.name, restored.name)
        assertEquals(original.ETA, restored.ETA)
        assertEquals(original.downloadedCount, restored.downloadedCount)
        assertEquals(original.state, restored.state)
    }
}
