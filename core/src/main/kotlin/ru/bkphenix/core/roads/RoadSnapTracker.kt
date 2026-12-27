package ru.bkphenix.core.roads

import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.track.MotionMode
import ru.bkphenix.core.track.TrackPoint
import kotlin.math.abs

/** Почему привязанная точка сейчас не показывается. */
public enum class SnapReject {
    NOT_CAR,
    NO_MATCH,
    DISTANCE,
    HEADING,
    SPEED,
}

/** Решение по одной эпохе: показывать ли привязанную точку. */
public data class SnapDecision(
    val consistent: Boolean,
    val snapped: GeoPoint?,
    val reject: SnapReject? = null,
)

/**
 * Отдельный слой трека, привязанного к дороге, только в режиме «Авто».
 * Честный трек и его GPX не меняются: сюда попадают лишь эпохи, где привязка согласована
 * по расстоянию, курсу и скорости. Иначе слой скрывается, а исходная точка остаётся главной.
 */
public class RoadSnapTracker {
    private val points = ArrayList<TrackPoint>()
    private var lastRaw: GeoPoint? = null
    private var lastMatched: GeoPoint? = null
    private var lastTime = 0L

    public val snappedTrack: List<TrackPoint> get() = points.toList()

    public fun reset() {
        points.clear()
        lastRaw = null
        lastMatched = null
        lastTime = 0L
    }

    public fun update(
        match: MatchResult?,
        headingDeg: Double?,
        speedMps: Double?,
        timeMillis: Long,
        mode: MotionMode,
        accuracyM: Double? = null,
        integrity: String? = null,
    ): SnapDecision {
        if (mode != MotionMode.CAR) {
            remember(match?.raw, null, timeMillis)
            return SnapDecision(false, null, SnapReject.NOT_CAR)
        }
        if (match == null || match.matched == null) {
            remember(match?.raw, null, timeMillis)
            return SnapDecision(false, null, SnapReject.NO_MATCH)
        }
        if (match.offRoad) {
            remember(match.raw, match.matched, timeMillis)
            return SnapDecision(false, null, SnapReject.DISTANCE)
        }
        val speed = speedMps ?: estimatedSpeed(match.raw, timeMillis)
        if (speed == null || speed < MIN_SPEED_MPS || speed > MAX_SPEED_MPS) {
            remember(match.raw, match.matched, timeMillis)
            return SnapDecision(false, null, SnapReject.SPEED)
        }
        val heading = headingDeg ?: movementHeading(match.raw, timeMillis)
        val roadHeading = roadHeading(match.matched)
        if (heading != null && roadHeading != null && headingDiff(heading, roadHeading) > MAX_HEADING_DIFF_DEG) {
            remember(match.raw, match.matched, timeMillis)
            return SnapDecision(false, null, SnapReject.HEADING)
        }
        val snapped = match.matched
        val point = TrackPoint(timeMillis, snapped, accuracyM, integrity)
        val prev = points.lastOrNull()
        if (prev == null || prev.point.distanceTo(snapped) >= MIN_STEP_M || timeMillis - prev.timeMillis >= MAX_INTERVAL_MS) {
            points.add(point)
        }
        lastRaw = match.raw
        lastMatched = snapped
        lastTime = timeMillis
        return SnapDecision(true, snapped)
    }

    private fun remember(raw: GeoPoint?, matched: GeoPoint?, timeMillis: Long) {
        lastRaw = raw
        lastMatched = matched
        lastTime = timeMillis
    }

    private fun estimatedSpeed(raw: GeoPoint, timeMillis: Long): Double? {
        val prev = lastRaw ?: return null
        val dt = (timeMillis - lastTime) / 1000.0
        if (dt <= 0.0) return null
        return prev.distanceTo(raw) / dt
    }

    private fun movementHeading(raw: GeoPoint, timeMillis: Long): Double? {
        val prev = lastRaw ?: return null
        if (timeMillis - lastTime <= 0 && lastTime != 0L) return null
        if (prev.distanceTo(raw) < MIN_HEADING_STEP_M) return null
        return prev.bearingTo(raw)
    }

    private fun roadHeading(matched: GeoPoint): Double? {
        val prev = lastMatched ?: return null
        if (prev.distanceTo(matched) < MIN_HEADING_STEP_M) return null
        return prev.bearingTo(matched)
    }

    public companion object {
        public const val MIN_SPEED_MPS: Double = 5.0
        public const val MAX_SPEED_MPS: Double = 45.0
        public const val MAX_HEADING_DIFF_DEG: Double = 50.0
        public const val MIN_STEP_M: Double = 3.0
        public const val MAX_INTERVAL_MS: Long = 5_000
        public const val MIN_HEADING_STEP_M: Double = 8.0

        public fun headingDiff(a: Double, b: Double): Double {
            val d = ((a - b) % 360.0 + 540.0) % 360.0 - 180.0
            val absd = abs(d)
            // Ось дороги неориентирована: встречный курс той же дороги тоже согласован.
            return if (absd > 90.0) 180.0 - absd else absd
        }
    }
}
