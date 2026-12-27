package ru.bkphenix.core.radio

import ru.bkphenix.core.model.PositionObservation
import ru.bkphenix.core.model.PositionSource
import ru.bkphenix.core.model.SourceGroup

/**
 * Грубая сотовая позиция, расходящаяся с непрерывной ГНСС на десятки километров, — ошибка базы
 * или чужая SIM, а не доказательство подмены ГНСС.
 *
 * Полевой сеанс на версии 0.8.2: неверная позиция по сотам в ~17,8 км от верного фикса дала
 * подозрение на подмену около 75 с, итог прыгнул на 142 м и 229 м. Плавный увод ГНСС на 2 м/с
 * обнаруживается CUSUM за минуты, задолго до порога [OUTLIER_M], поэтому отсев такой соты
 * не маскирует увод.
 */
public object CellOutlierFilter {
    /** Расхождение, выше которого непрерывная ГНСС важнее одной грубой соты, м. */
    public const val OUTLIER_M: Double = 8_000.0

    public fun rejectOutliers(
        observations: List<PositionObservation>,
        gnssContinuous: Boolean,
    ): Pair<List<PositionObservation>, List<PositionObservation>> {
        if (!gnssContinuous) return observations to emptyList()
        val gnss = observations.filter { SourceGroup.GNSS_SIGNAL in it.origin && it.source != PositionSource.NETWORK }
            .minByOrNull { it.accuracyM } ?: return observations to emptyList()
        val dropped = observations.filter { o ->
            o.source == PositionSource.CELL &&
                gnss.point.distanceTo(o.point) > maxOf(OUTLIER_M, 6.0 * o.accuracyM)
        }
        if (dropped.isEmpty()) return observations to emptyList()
        return observations.filterNot { it in dropped } to dropped
    }
}
