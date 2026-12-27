package ru.bkphenix.core.inertial

import kotlin.math.max
import kotlin.math.min

/**
 * Длина шага (план, пункт про шаг пешехода): формула Вайнберга с калибровкой коэффициента
 * по доверенному пути ГНСС. Пока калибровки нет, используется [DEFAULT_K].
 */
public class StepLengthModel(
    initialK: Double = DEFAULT_K,
) {
    public var weinbergK: Double = initialK
        private set

    private var gnssDistanceM = 0.0
    private var weinbergSum = 0.0

    public fun lengthM(peakToPeak: Double): Double {
        val raw = weinbergK * Math.pow(max(peakToPeak, 1e-3), 0.25)
        return raw.coerceIn(MIN_STEP_M, MAX_STEP_M)
    }

    /** Сырой множитель Вайнберга без K: (a_max − a_min)^¼. */
    public fun weinbergFactor(peakToPeak: Double): Double =
        Math.pow(max(peakToPeak, 1e-3), 0.25)

    /**
     * Копит доверенный отрезок: пройденный путь ГНСС и сумма факторов шагов.
     * Когда путь ≥ [MIN_CALIBRATION_M], K обновляется и ограничивается разумным диапазоном.
     */
    public fun observeTrustedSegment(distanceM: Double, factorSum: Double) {
        if (distanceM <= 0.0 || factorSum <= 0.0) return
        gnssDistanceM += distanceM
        weinbergSum += factorSum
        if (gnssDistanceM < MIN_CALIBRATION_M) return
        val estimated = gnssDistanceM / weinbergSum
        weinbergK = min(MAX_K, max(MIN_K, 0.7 * weinbergK + 0.3 * estimated))
        gnssDistanceM = 0.0
        weinbergSum = 0.0
    }

    public fun resetCalibrationKeepK() {
        gnssDistanceM = 0.0
        weinbergSum = 0.0
    }

    public companion object {
        public const val DEFAULT_K: Double = 0.48
        public const val MIN_K: Double = 0.30
        public const val MAX_K: Double = 0.70
        public const val MIN_STEP_M: Double = 0.3
        public const val MAX_STEP_M: Double = 1.2
        public const val MIN_CALIBRATION_M: Double = 30.0
    }
}
