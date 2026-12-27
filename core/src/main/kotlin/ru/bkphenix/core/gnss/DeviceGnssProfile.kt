package ru.bkphenix.core.gnss

/**
 * Профиль поведения ГНСС-модуля: пороги вместо разовых правок под конкретный телефон.
 *
 * Наблюдаемый класс отказа: фиксы пропадают, а статус спутников продолжает приходить.
 * Профиль выбирается по факту потока, без серийного номера и без привязки к модели в репозитории.
 */
public data class DeviceGnssProfile(
    public val id: String,
    /** Нет фикса gps дольше этого — перерегистрировать подписку, мс. */
    public val gpsStaleMs: Long,
    /** Не чаще этого повторять перерегистрацию gps, мс. */
    public val gpsRestartMinMs: Long,
    /** Нет сырых измерений при живом статусе спутников — перерегистрировать измерения, мс. */
    public val measurementsStaleMs: Long,
    /** Считать поток «фиксы пропали, спутники есть». */
    public val detectFixesLostWithSatellites: Boolean,
) {
    public companion object {
        public val DEFAULT: DeviceGnssProfile = DeviceGnssProfile(
            id = "default",
            gpsStaleMs = 60_000L,
            gpsRestartMinMs = 120_000L,
            measurementsStaleMs = 45_000L,
            detectFixesLostWithSatellites = true,
        )

        /** Модуль перестаёт отдавать фиксы, продолжая сообщать спутники. */
        public val FIXES_LOST_WITH_SATELLITES: DeviceGnssProfile = DeviceGnssProfile(
            id = "fixes-lost-with-satellites",
            gpsStaleMs = 20_000L,
            gpsRestartMinMs = 30_000L,
            measurementsStaleMs = 20_000L,
            detectFixesLostWithSatellites = true,
        )
    }
}

/** Выбирает профиль по наблюдаемому потоку: фиксы, статус спутников, сырые измерения. */
public class DeviceGnssProfileSelector(
    private val defaultProfile: DeviceGnssProfile = DeviceGnssProfile.DEFAULT,
    private val stalledProfile: DeviceGnssProfile = DeviceGnssProfile.FIXES_LOST_WITH_SATELLITES,
) {
    public var profile: DeviceGnssProfile = defaultProfile
        private set

    public fun observe(
        nowElapsedMs: Long,
        lastFixElapsedMs: Long,
        lastStatusElapsedMs: Long,
        lastMeasurementsElapsedMs: Long,
    ): DeviceGnssProfile {
        val statusAlive = lastStatusElapsedMs > 0 && nowElapsedMs - lastStatusElapsedMs <= STATUS_ALIVE_MS
        val fixesLost = lastFixElapsedMs > 0 && nowElapsedMs - lastFixElapsedMs >= stalledProfile.gpsStaleMs
        val measurementsLost = lastMeasurementsElapsedMs > 0 &&
            nowElapsedMs - lastMeasurementsElapsedMs >= stalledProfile.measurementsStaleMs
        profile = if (defaultProfile.detectFixesLostWithSatellites && statusAlive && (fixesLost || measurementsLost)) {
            stalledProfile
        } else if (!fixesLost && !measurementsLost) {
            defaultProfile
        } else {
            profile
        }
        return profile
    }

    public fun reset() {
        profile = defaultProfile
    }

    private companion object {
        const val STATUS_ALIVE_MS = 5_000L
    }
}
