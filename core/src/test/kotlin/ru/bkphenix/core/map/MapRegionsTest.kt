package ru.bkphenix.core.map

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

class MapRegionsTest {
    @Test
    fun `москва попадает в свой регион а не в соседний центр`() {
        val r = EuropeanRussia.regionAt(55.75, 37.62)
        assertEquals("moscow", r?.id)
        assertEquals("kaliningrad", EuropeanRussia.regionAt(54.71, 20.51)?.id)
        assertEquals("ural-south", EuropeanRussia.regionAt(55.16, 61.40)?.id)
        assertTrue(EuropeanRussia.inCoverage(55.75, 37.62))
        assertNull(EuropeanRussia.regionAt(55.0, 80.0), "Сибирь за Уралом не входит")
    }

    @Test
    fun `рамки регионов покрывают европейскую часть и помещаются в сетку рельефа`() {
        assertEquals(15, EuropeanRussia.regions.size)
        for (region in EuropeanRussia.regions) {
            val dem = MapSizeEstimate.dem(region.bbox)
            assertTrue(dem.rows in 2..20_000 && dem.cols in 2..20_000, "${region.id}: ${dem.rows}×${dem.cols}")
            assertTrue(region.bbox.south >= EuropeanRussia.overviewBbox.south - 0.01)
            assertTrue(region.bbox.north <= EuropeanRussia.overviewBbox.north + 0.01)
        }
        val whole = MapSizeEstimate.dem(EuropeanRussia.overviewBbox)
        assertTrue(whole.rows > 20_000, "весь рельеф Европейской России не читается текущим загрузчиком")
    }

    @Test
    fun `оценка рельефа москвы близка к известному файлу`() {
        val dem = MapSizeEstimate.dem(MapSizeEstimate.MOSCOW_DEM_BBOX)
        val mb = dem.gzipBytes / (1L shl 20)
        assertTrue(mb in 15..30, "ожидали около 20 МБ, получили $mb")
    }
}

class PmTilesRangeTest {
    @Test
    fun `заголовок v3 и порядок файл затем кэш затем сервер`() {
        val header = ByteArray(200)
        "PMTiles".toByteArray().copyInto(header)
        header[7] = 3
        header[101] = 12
        assertTrue(PmTilesHeader.isValidPrefix(header))
        assertEquals(12, PmTilesHeader.parse(header).maxZoom)

        val dir = Files.createTempDirectory("pmtiles-cache").toFile()
        val cache = RangeCache(dir, maxBytes = 1 shl 20)
        var remoteReads = 0
        val remote = RangeSource { offset, length ->
            remoteReads++
            ByteArray(length) { (offset + it).toByte() }
        }
        val orderedRemote = OrderedRangeSource(null, cache, remote, 200)
        val first = orderedRemote.read(10, 4)
        val second = orderedRemote.read(10, 4)
        assertEquals(1, remoteReads, "повтор берётся из кэша")
        assertTrue(first.contentEquals(second))

        val file = Files.createTempFile("map", ".pmtiles").toFile()
        file.writeBytes(ByteArray(200) { 7 })
        val orderedFile = OrderedRangeSource(FileRangeSource(file), cache, remote, 200)
        val fromFile = orderedFile.read(10, 4)
        assertEquals(7, fromFile[0].toInt())
        assertEquals(1, remoteReads, "скачанный файл важнее кэша и сервера")
        dir.deleteRecursively()
        file.delete()
    }

    @Test
    fun `чужой путь карты на сервере отклоняется`() {
        val client = ru.bkphenix.core.server.NextcloudClient("https://example.org/nc")
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            RemoteRangeSource(client, "https://tiles.example/planet.pmtiles")
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            RemoteRangeSource(client, "upload/map.pmtiles")
        }
        assertNotNull(RemoteRangeSource(client, "resources/overview.pmtiles"))
    }
}
