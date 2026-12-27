package ru.bkphenix.core.tunnels

import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.integrity.IntegrityReport
import ru.bkphenix.core.integrity.IntegrityState
import ru.bkphenix.core.track.MotionMode
import kotlin.math.min

/** Где машина относительно размеченного автомобильного тоннеля. */
public enum class TunnelPresence {
    NONE,
    NEAR,
    INSIDE,
    EXITING,
}

/** Итог эпохи: близость к тоннелю и ожидаема ли потеря ГНСС. */
public data class TunnelPassage(
    val presence: TunnelPresence,
    val distanceM: Double?,
    /** Потеря ГНСС в этой зоне объясняется тоннелем, а не глушением. */
    val expectedGnssOutage: Boolean,
    /** Только что выехали: первые фиксы принимать мягко. */
    val gentleExit: Boolean,
)

/**
 * Проезд автомобильного тоннеля: приложение знает, что машина в тоннеле или рядом с порталом,
 * поэтому пропадание ГНСС здесь — ожидаемый проезд, а не признак глушения. Подмена с живым
 * фиксом ГНСС тоннелем не объясняется и не маскируется.
 *
 * Работает только в режиме «Авто». Режим сам не переключается.
 */
public class TunnelPassageMonitor(private val layer: TunnelLayer) {
    private var lastPresence = TunnelPresence.NONE
    private var exitUntil = Long.MIN_VALUE

    public fun reset() {
        lastPresence = TunnelPresence.NONE
        exitUntil = Long.MIN_VALUE
    }

    public fun update(
        point: GeoPoint?,
        accuracyM: Double?,
        mode: MotionMode,
        gnssPresent: Boolean,
        nowMillis: Long,
    ): TunnelPassage {
        if (mode != MotionMode.CAR || point == null) {
            lastPresence = TunnelPresence.NONE
            return TunnelPassage(TunnelPresence.NONE, null, expectedGnssOutage = false, gentleExit = false)
        }
        val slack = min(accuracyM ?: DEFAULT_ACCURACY_M, MAX_SLACK_M)
        val hit = layer.nearest(point, NEAR_M + slack)
        val dist = hit?.distanceM
        val inside = dist != null && dist <= IN_M + slack
        val near = dist != null && dist <= NEAR_M + slack
        val wasInsideOrNear = lastPresence == TunnelPresence.INSIDE || lastPresence == TunnelPresence.NEAR
        val presence = when {
            inside -> TunnelPresence.INSIDE
            near -> TunnelPresence.NEAR
            wasInsideOrNear || (lastPresence == TunnelPresence.EXITING && nowMillis <= exitUntil) -> {
                if (wasInsideOrNear) exitUntil = nowMillis + EXIT_MILLIS
                if (nowMillis <= exitUntil) TunnelPresence.EXITING else TunnelPresence.NONE
            }
            else -> TunnelPresence.NONE
        }
        val leaving = wasInsideOrNear && presence != TunnelPresence.INSIDE && presence != TunnelPresence.NEAR
        lastPresence = presence
        val expected = !gnssPresent &&
            (presence == TunnelPresence.INSIDE || presence == TunnelPresence.NEAR || presence == TunnelPresence.EXITING)
        return TunnelPassage(presence, dist, expected, gentleExit = leaving || presence == TunnelPresence.EXITING)
    }

    public companion object {
        /** Считаем машину внутри тоннеля, м (плюс часть заявленной погрешности). */
        public const val IN_M: Double = 40.0
        /** Подъезд к порталу: ГНСС часто пропадает чуть раньше въезда. */
        public const val NEAR_M: Double = 120.0
        public const val EXIT_MILLIS: Long = 15_000
        public const val DEFAULT_ACCURACY_M: Double = 20.0
        public const val MAX_SLACK_M: Double = 30.0

        /**
         * Потеря ГНСС в тоннеле не поднимает тревогу «возможно глушение». Подмена и прочие
         * тревоги не трогаются: тоннель объясняет отсутствие фикса, а не ложную точку.
         */
        public fun adjust(report: IntegrityReport, passage: TunnelPassage): IntegrityReport {
            if (!passage.expectedGnssOutage) return report
            if (report.state != IntegrityState.GNSS_LOST) return report
            val kept = report.reasons.filterNot { it.contains("Нет решения ГНСС") }
            val reason = when (passage.presence) {
                TunnelPresence.INSIDE -> "Проезд автомобильного тоннеля: отсутствие ГНСС ожидаемо"
                TunnelPresence.NEAR -> "Рядом автомобильный тоннель: отсутствие ГНСС ожидаемо"
                TunnelPresence.EXITING -> "Выезд из автомобильного тоннеля: ГНСС восстанавливается"
                TunnelPresence.NONE -> return report
            }
            return IntegrityReport(IntegrityState.SUSPICIOUS, (kept + reason).distinct())
        }
    }
}
