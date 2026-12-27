package ru.bkphenix.core.geo

import ru.bkphenix.core.track.MotionMode

/**
 * Нижняя граница заявленной погрешности итога.
 *
 * Полевые испытания 08–12.11.2026: медиана σ 1–3 м не соответствует практической точности.
 * Нижняя граница 2 м (круг 95 % ≥ 5 м) оставляла пеший режим слишком оптимистичным.
 * Согласованные значения: пешком около 5 м (1σ), в машине без RAIM 8–10 м.
 */
public object ReportedAccuracy {
    public const val WALK_SIGMA_M: Double = 5.0
    public const val SCOOTER_SIGMA_M: Double = 6.0
    public const val CAR_WITH_RAIM_SIGMA_M: Double = 5.0
    public const val CAR_WITHOUT_RAIM_SIGMA_M: Double = 9.0
    public const val NONE_SIGMA_M: Double = 5.0

    public fun floorSigmaM(mode: MotionMode, raimAvailable: Boolean): Double = when (mode) {
        MotionMode.WALK -> WALK_SIGMA_M
        MotionMode.SCOOTER -> SCOOTER_SIGMA_M
        MotionMode.CAR -> if (raimAvailable) CAR_WITH_RAIM_SIGMA_M else CAR_WITHOUT_RAIM_SIGMA_M
        MotionMode.NONE -> NONE_SIGMA_M
    }

    public fun apply(sigmaM: Double?, mode: MotionMode, raimAvailable: Boolean): Double? =
        sigmaM?.coerceAtLeast(floorSigmaM(mode, raimAvailable))
}
