package ru.bkphenix.core.tunnels

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.integrity.IntegrityReport
import ru.bkphenix.core.integrity.IntegrityState
import ru.bkphenix.core.track.MotionMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class TunnelLayerTest {
    private val origin = GeoPoint(55.75, 37.62)

    private fun layer(): TunnelLayer {
        val line = (0..10).map { origin.offset(it * 50.0, 90.0) }
        val bytes = ByteArrayOutputStream().also { TunnelLayer.write(it, listOf(line)) }.toByteArray()
        return TunnelLayer.read(ByteArrayInputStream(bytes))
    }

    @Test
    fun `чтение BKTN и поиск ближайшего тоннеля`() {
        val layer = layer()
        assertEquals(1, layer.tunnelCount)
        val onAxis = origin.offset(120.0, 90.0)
        val hit = layer.nearest(onAxis, 50.0)
        assertNotNull(hit)
        assertEquals(0.0, hit!!.distanceM, 1.5)
        val aside = onAxis.offset(25.0, 0.0)
        assertEquals(25.0, layer.nearest(aside, 50.0)!!.distanceM, 2.0)
        assertNull(layer.nearest(onAxis.offset(400.0, 0.0), 50.0))
    }

    @Test
    fun `повреждённый файл отвергается`() {
        assertThrows<IllegalArgumentException> { TunnelLayer.read(ByteArrayInputStream("BKRG".toByteArray())) }
        val bad = ByteArrayOutputStream().also { out ->
            TunnelLayer.write(out, listOf(listOf(origin, origin.offset(10.0, 90.0))))
        }.toByteArray()
        bad[0] = 'X'.code.toByte()
        assertThrows<IllegalArgumentException> { TunnelLayer.read(ByteArrayInputStream(bad)) }
    }

    @Test
    fun `в тоннеле потеря ГНСС ожидаема, подмена не маскируется`() {
        val mon = TunnelPassageMonitor(layer())
        val inside = origin.offset(200.0, 90.0)
        val lost = mon.update(inside, 10.0, MotionMode.CAR, gnssPresent = false, nowMillis = 1_000)
        assertEquals(TunnelPresence.INSIDE, lost.presence)
        assertTrue(lost.expectedGnssOutage)
        val adjusted = TunnelPassageMonitor.adjust(
            IntegrityReport(IntegrityState.GNSS_LOST, listOf("Нет решения ГНСС при наличии других источников")),
            lost,
        )
        assertEquals(IntegrityState.SUSPICIOUS, adjusted.state)
        assertTrue(adjusted.reasons.any { it.contains("тоннеля") })

        val spoof = TunnelPassageMonitor.adjust(
            IntegrityReport(IntegrityState.SPOOFING_SUSPECTED, listOf("скачок")),
            lost,
        )
        assertEquals(IntegrityState.SPOOFING_SUSPECTED, spoof.state)
    }

    @Test
    fun `вне тоннеля и не в авто потеря ГНСС не объясняется тоннелем`() {
        val mon = TunnelPassageMonitor(layer())
        val far = origin.offset(200.0, 90.0).offset(400.0, 0.0)
        val outside = mon.update(far, 10.0, MotionMode.CAR, gnssPresent = false, nowMillis = 1_000)
        assertEquals(TunnelPresence.NONE, outside.presence)
        assertFalse(outside.expectedGnssOutage)

        val walk = mon.update(origin.offset(200.0, 90.0), 10.0, MotionMode.WALK, gnssPresent = false, nowMillis = 2_000)
        assertEquals(TunnelPresence.NONE, walk.presence)
        assertFalse(walk.expectedGnssOutage)
    }

    @Test
    fun `выезд из тоннеля включает мягкое окно`() {
        val mon = TunnelPassageMonitor(layer())
        mon.update(origin.offset(200.0, 90.0), 8.0, MotionMode.CAR, gnssPresent = true, nowMillis = 1_000)
        val exit = mon.update(origin.offset(200.0, 90.0).offset(300.0, 0.0), 8.0, MotionMode.CAR, gnssPresent = true, nowMillis = 2_000)
        assertEquals(TunnelPresence.EXITING, exit.presence)
        assertTrue(exit.gentleExit)
        val later = mon.update(origin.offset(200.0, 90.0).offset(300.0, 0.0), 8.0, MotionMode.CAR, gnssPresent = true, nowMillis = 20_000)
        assertEquals(TunnelPresence.NONE, later.presence)
        assertFalse(later.gentleExit)
    }
}
