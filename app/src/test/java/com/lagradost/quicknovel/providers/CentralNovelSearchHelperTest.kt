package com.lagradost.quicknovel.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CentralNovelSearchHelperTest {

    @Test
    fun stripsStopwordsForFallbackCandidate() {
        val candidates = CentralNovelProvider.buildSearchCandidates("lord of the mysteries")
        assertEquals("lord of the mysteries", candidates[0])
        assertTrue(candidates.contains("lord mysteries"))
        assertTrue(candidates.contains("mysteries"))
    }

    @Test
    fun trimsAndDeduplicatesSingleWordQuery() {
        val candidates = CentralNovelProvider.buildSearchCandidates("  shadow  ")
        assertEquals(listOf("shadow"), candidates)
    }

    @Test
    fun handlesBlankQuery() {
        val candidates = CentralNovelProvider.buildSearchCandidates("   ")
        assertTrue(candidates.isEmpty())
    }
}
