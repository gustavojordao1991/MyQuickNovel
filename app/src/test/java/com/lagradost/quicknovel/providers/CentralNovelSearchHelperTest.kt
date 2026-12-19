package com.lagradost.quicknovel.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun upgradesSmallSearchThumbnails() {
        val small = "https://i0.wp.com/centralnovel.com/wp-content/uploads/2023/04/Lord-of-Mysteries-capa-central.png?resize=60,85"
        assertEquals(
            "https://i0.wp.com/centralnovel.com/wp-content/uploads/2023/04/Lord-of-Mysteries-capa-central.png?resize=370,500",
            CentralNovelProvider.upgradeCoverUrl(small)
        )
        assertNull(CentralNovelProvider.upgradeCoverUrl(null))
    }

    @Test
    fun parsesAjaxSearchJsonSafely() {
        val sampleJson = """
            {"series":[{"all":[
                {"ID":177776,"post_title":"Lord of Mysteries","post_link":"https:\/\/centralnovel.com\/series\/lord-of-mysteries-20260913\/","post_image":"https:\/\/i0.wp.com\/cover.png?resize=60,85"},
                {"ID":271506,"post_title":"Circle of Inevitability","post_link":"https:\/\/centralnovel.com\/series\/circle-of-inevitability-20260913\/","post_image":"https:\/\/i0.wp.com\/cover2.png?resize=60,85"}
            ]}]}
        """.trimIndent()
        val items = CentralNovelProvider.parseAjaxSearchItems(sampleJson)
        assertEquals(2, items.size)
        assertEquals("Lord of Mysteries", items[0].title)
        assertEquals("https://centralnovel.com/series/lord-of-mysteries-20260913/", items[0].link)

        val emptyJson = """{"series":[{"all":[]}]}"""
        assertTrue(CentralNovelProvider.parseAjaxSearchItems(emptyJson).isEmpty())
        assertTrue(CentralNovelProvider.parseAjaxSearchItems("not-json").isEmpty())
    }
}
