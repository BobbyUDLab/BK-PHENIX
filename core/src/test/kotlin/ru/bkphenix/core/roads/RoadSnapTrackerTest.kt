package ru.bkphenix.core.roads

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.integrity.IntegrityState
import ru.bkphenix.core.track.MotionMode

class RoadSnapTrackerTest {
    private val origin = GeoPoint(55.75, 37.62)

    private fun match(raw: GeoPoint, matched: GeoPoint?, distance: Double?, threshold: Double = 30.0) =
        MatchResult(raw, matched, distance, threshold)

    @Test
    fun `согласованная привязка копится, честная точка не подменяется`() {
        val tracker = RoadSnapTracker()
        var t = 0L
        repeat(8) { i ->
            val raw = origin.offset(i * 20.0, 90.0).offset(4.0, 0.0)
            val onRoad = origin.offset(i * 20.0, 90.0)
            val d = tracker.update(match(raw, onRoad, 4.0), headingDeg = 90.0, speedMps = 15.0, timeMillis = t, mode = MotionMode.CAR)
            assertTrue(d.consistent)
            assertEquals(onRoad.latitude, d.snapped!!.latitude, 1e-9)
            t += 1_000
        }
        assertTrue(tracker.snappedTrack.size >= 4)
        assertTrue(tracker.snappedTrack.all { it.point.distanceTo(origin) < 200.0 })
    }

    @Test
    fun `слой скрывается при рассогласовании курса скорости и режима`() {
        val tracker = RoadSnapTracker()
        val raw = origin.offset(4.0, 0.0)
        val onRoad = origin
        tracker.update(match(raw, onRoad, 4.0), 90.0, 15.0, 0, MotionMode.CAR)
        tracker.update(match(raw.offset(20.0, 90.0), onRoad.offset(20.0, 90.0), 4.0), 90.0, 15.0, 1_000, MotionMode.CAR)

        val slow = tracker.update(match(raw, onRoad, 4.0), 90.0, 1.0, 2_000, MotionMode.CAR)
        assertFalse(slow.consistent)
        assertEquals(SnapReject.SPEED, slow.reject)

        val heading = tracker.update(match(raw.offset(40.0, 90.0), onRoad.offset(40.0, 90.0), 4.0), 0.0, 15.0, 3_000, MotionMode.CAR)
        assertFalse(heading.consistent)
        assertEquals(SnapReject.HEADING, heading.reject)

        val walk = tracker.update(match(raw, onRoad, 4.0), 90.0, 15.0, 4_000, MotionMode.WALK)
        assertEquals(SnapReject.NOT_CAR, walk.reject)

        val far = tracker.update(match(raw.offset(80.0, 0.0), null, 80.0), 90.0, 15.0, 5_000, MotionMode.CAR)
        assertEquals(SnapReject.NO_MATCH, far.reject)
    }

    @Test
    fun `долгий участок вне дорог — сигнал целостности только в авто`() {
        val stretch = OffRoadStretchMonitor()
        var last = IntegrityState.OK
        var reportReasons = emptyList<String>()
        for (i in 0..20) {
            val raw = origin.offset(i * 20.0, 90.0).offset(80.0, 0.0)
            val r = stretch.update(match(raw, null, 80.0), MotionMode.CAR, 15.0)
            last = r.state
            reportReasons = r.reasons
        }
        assertEquals(IntegrityState.SUSPICIOUS, last)
        assertTrue(reportReasons.single().contains("вне дорог"))

        stretch.reset()
        val walk = stretch.update(match(origin.offset(80.0, 0.0), null, 80.0), MotionMode.WALK, 15.0)
        assertEquals(IntegrityState.OK, walk.state)

        stretch.reset()
        val onRoad = stretch.update(match(origin, origin, 2.0), MotionMode.CAR, 15.0)
        assertEquals(IntegrityState.OK, onRoad.state)
    }
}
