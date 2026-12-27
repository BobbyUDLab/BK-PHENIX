package ru.bkphenix.app.data.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapStyleComposerTest {
    @Test
    fun parseRangeAndComposeKeepLocalhostOnly() {
        val (s, e) = PmTilesGateway.parseRange("bytes=10-19", 100)
        assertEquals(10L, s)
        assertEquals(19L, e)
        val json = MapStyleComposer.compose(
            """{"version":8,"sources":{"protomaps":{"type":"vector","url":"pmtiles://{PMTILES}"}},"layers":[{"id":"earth","type":"fill","source":"protomaps"}]}""",
            "http://127.0.0.1:9/overview.pmtiles",
            "file:///data/region-moscow.pmtiles",
        )
        assertTrue(json.contains("127.0.0.1"))
        assertTrue(json.contains("protomaps-detail"))
        assertTrue(!json.contains("protomaps.com") && !json.contains("openstreetmap.org/tile"))
    }
}
