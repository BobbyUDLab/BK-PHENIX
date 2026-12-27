package ru.bkphenix.core.roads

import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.integrity.IntegrityReport
import ru.bkphenix.core.integrity.IntegrityState
import ru.bkphenix.core.track.MotionMode
import kotlin.math.roundToInt

/**
 * Долгий участок вне дорог в режиме «Авто» — сигнал целостности. Короткие съезды во двор
 * и на парковку уже покрывает [OffRoadMonitor] (3 эпохи). Здесь копится путь: сотни метров
 * без дороги в графе при скорости машины — либо увод, либо дыра в данных OSM.
 */
public class OffRoadStretchMonitor(
    private val stretchM: Double = STRETCH_M,
) {
    private var traveledM = 0.0
    private var last: GeoPoint? = null

    public fun reset() {
        traveledM = 0.0
        last = null
    }

    public fun update(
        match: MatchResult?,
        mode: MotionMode,
        speedMps: Double?,
    ): IntegrityReport {
        if (mode != MotionMode.CAR || match == null || match.offRoadThresholdM == Double.MAX_VALUE) {
            reset()
            return IntegrityReport.OK
        }
        if (speedMps != null && speedMps < OffRoadMonitor.MIN_SPEED_MPS) {
            reset()
            return IntegrityReport.OK
        }
        val raw = match.raw
        if (!match.offRoad) {
            reset()
            last = raw
            return IntegrityReport.OK
        }
        val prev = last
        if (prev != null) traveledM += prev.distanceTo(raw)
        last = raw
        if (traveledM < stretchM) return IntegrityReport.OK
        return IntegrityReport(
            IntegrityState.SUSPICIOUS,
            listOf("Долгий участок вне дорог в режиме «Авто»: ${traveledM.roundToInt()} м без дороги в графе"),
        )
    }

    public companion object {
        /** Путь вне дорог, после которого участок считается долгим, м. */
        public const val STRETCH_M: Double = 250.0
    }
}
