package com.lagradost.quicknovel.ui.download

import com.lagradost.quicknovel.BookDownloader2
import com.lagradost.quicknovel.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadStateResolverTest {

    @Test
    fun livePausedStateIsNotOverwrittenByStaleJobState() {
        assertEquals(
            DownloadState.IsPaused,
            BookDownloader2.resolveJobState(DownloadState.IsPaused, DownloadState.IsDownloading)
        )
        assertEquals(
            DownloadState.IsStopped,
            BookDownloader2.resolveJobState(DownloadState.IsStopped, DownloadState.IsDownloading)
        )
    }

    @Test
    fun resumeAndFallbackWorkAsExpected() {
        assertEquals(
            DownloadState.IsDownloading,
            BookDownloader2.resolveJobState(DownloadState.IsDownloading, DownloadState.IsPaused)
        )
        assertEquals(
            DownloadState.IsDownloading,
            BookDownloader2.resolveJobState(null, DownloadState.IsDownloading)
        )
    }
}
