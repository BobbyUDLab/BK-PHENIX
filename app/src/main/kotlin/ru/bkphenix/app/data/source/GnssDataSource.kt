package ru.bkphenix.app.data.source

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssMeasurement
import android.location.GnssMeasurementsEvent
import android.location.GnssNavigationMessage
import android.location.GnssStatus
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.os.SystemClock
import ru.bkphenix.core.gnss.DeviceGnssProfileSelector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.Executor
import ru.bkphenix.app.data.log.GnssLoggerFormat
import ru.bkphenix.app.data.log.RawLogRecorder
import ru.bkphenix.app.data.log.RawLogRow
import ru.bkphenix.app.data.log.StatusLogRow
import ru.bkphenix.app.data.mapping.GnssMapping
import ru.bkphenix.app.data.mapping.NavigationMessageMapping
import ru.bkphenix.app.data.model.GnssCapabilitiesSnapshot
import ru.bkphenix.app.data.mapping.RawMeasurementMapping
import ru.bkphenix.app.data.model.GnssMeasurementBatch
import ru.bkphenix.app.data.model.MeasurementSummary
import ru.bkphenix.app.data.model.SourceStatus
import ru.bkphenix.app.permissions.Permissions
import ru.bkphenix.core.gnss.NavigationSubframe
import ru.bkphenix.core.gnss.RawGnssEpoch
import ru.bkphenix.core.model.SatelliteStatus

/**
 * Данные ГНСС-чипа: статус спутников, сырые измерения, навигационные сообщения и возможности.
 * Каждый поток регистрируется независимо: отказ одного API не мешает остальным.
 */
// Разрешения проверяются через Permissions, SecurityException перехватывается в guarded().
@SuppressLint("MissingPermission")
class GnssDataSource(
    private val context: Context,
    private val profiles: DeviceGnssProfileSelector = DeviceGnssProfileSelector(),
) : DataSource("ГНСС") {
    private val manager = context.getSystemService(LocationManager::class.java)
    // Отдельный поток для колбэков: не зависим от загрузки главного потока и его Looper.
    private val callbackThread = HandlerThread("bkphenix-gnss").apply { start() }
    private val handler = Handler(callbackThread.looper)
    private val executor = Executor { handler.post(it) }

    /** Куда писать лог GnssLogger; null — запись выключена. */
    @Volatile
    var logSink: RawLogRecorder? = null

    private val _statusCallbacks = MutableStateFlow(0L)

    /** Сколько раз чип прислал GnssStatus: 0 при работающих измерениях — признак урезанного HAL. */
    val statusCallbacks: StateFlow<Long> = _statusCallbacks.asStateFlow()

    @Volatile var measurementRestarts: Int = 0
        private set

    @Volatile var lastMeasurementElapsedMs: Long = 0L
        private set

    private val _measurementsStatus = MutableStateFlow<SourceStatus>(SourceStatus.Idle)
    val measurementsStatus: StateFlow<SourceStatus> = _measurementsStatus.asStateFlow()
    private val _navigationStatus = MutableStateFlow<SourceStatus>(SourceStatus.Idle)
    val navigationStatus: StateFlow<SourceStatus> = _navigationStatus.asStateFlow()

    fun capabilities(): GnssCapabilitiesSnapshot {
        val m = manager
        val model = if (m != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            guarded("getGnssHardwareModelName") { m.gnssHardwareModelName }
        } else {
            null
        }
        val year = if (m != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            guarded("getGnssYearOfHardware") { m.gnssYearOfHardware }?.takeIf { it > 0 }
        } else {
            null
        }
        val caps = if (m != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            guarded("getGnssCapabilities") { m.gnssCapabilities }
        } else {
            null
        }
        val s = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        return GnssCapabilitiesSnapshot(
            hardwareModel = model,
            yearOfHardware = year,
            measurements = if (s && caps != null) caps.hasMeasurements() else null,
            navigationMessages = if (s && caps != null) caps.hasNavigationMessages() else null,
            antennaInfo = if (s && caps != null) caps.hasAntennaInfo() else null,
            measurementCorrections = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && caps != null) {
                caps.hasMeasurementCorrections()
            } else {
                null
            },
            accumulatedDeltaRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && caps != null) {
                caps.hasAccumulatedDeltaRange() == android.location.GnssCapabilities.CAPABILITY_SUPPORTED
            } else {
                null
            },
        )
    }

    fun satellites(): Flow<List<SatelliteStatus>> = callbackFlow {
        val m = manager
        if (m == null || !Permissions.hasFineLocation(context)) {
            setStatus(if (m == null) SourceStatus.Unsupported("LocationManager недоступен") else SourceStatus.PermissionDenied)
            awaitClose { }
            return@callbackFlow
        }
        val callback = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                setStatus(SourceStatus.Active)
                _statusCallbacks.value += 1
                logSink?.takeIf { it.isRecording }?.let { status.log(it) }
                trySend(status.toSatellites())
            }
        }
        val ok = guarded("registerGnssStatusCallback") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                m.registerGnssStatusCallback(executor, callback)
            } else {
                m.registerGnssStatusCallback(callback, handler)
            }
        } == true
        setStatus(if (ok) SourceStatus.Waiting else SourceStatus.Unavailable("Статус спутников недоступен"))
        awaitClose { guarded("unregisterGnssStatusCallback") { m.unregisterGnssStatusCallback(callback) } }
    }

    fun measurements(): Flow<GnssMeasurementBatch> = callbackFlow {
        val m = manager
        if (m == null || !Permissions.hasFineLocation(context)) {
            _measurementsStatus.value = SourceStatus.PermissionDenied
            awaitClose { }
            return@callbackFlow
        }
        var lastMeasurementAt = SystemClock.elapsedRealtime()
        val callback = object : GnssMeasurementsEvent.Callback() {
            override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
                lastMeasurementAt = SystemClock.elapsedRealtime()
                lastMeasurementElapsedMs = lastMeasurementAt
                _measurementsStatus.value = SourceStatus.Active
                logSink?.takeIf { it.isRecording }?.let { event.log(it) }
                trySend(event.toBatch())
            }

            @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // единственный способ узнать статус до API 33
            override fun onStatusChanged(status: Int) {
                _measurementsStatus.value = when (status) {
                    // READY означает лишь готовность API; «Работает» ставится по первым данным.
                    STATUS_READY -> _measurementsStatus.value.takeIf { it == SourceStatus.Active } ?: SourceStatus.Waiting
                    STATUS_NOT_SUPPORTED -> SourceStatus.Unsupported("Чип не выдаёт сырые измерения")
                    else -> SourceStatus.Unavailable("Сырые измерения выключены (код $status)")
                }
            }
        }
        val ok = guarded("registerGnssMeasurementsCallback") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                m.registerGnssMeasurementsCallback(executor, callback)
            } else {
                @Suppress("DEPRECATION")
                m.registerGnssMeasurementsCallback(callback, handler)
            }
        } == true
        _measurementsStatus.value = if (ok) SourceStatus.Waiting else SourceStatus.Unsupported("Регистрация отклонена")
        // Сеанс 0.8.2: сырые измерения остановились вместе с записью. Если статус спутников жив,
        // а измерений нет дольше порога профиля — перерегистрировать callback.
        if (ok) launch {
            var lastRestart = 0L
            while (isActive) {
                delay(5_000L)
                val now = SystemClock.elapsedRealtime()
                val stale = profiles.profile.measurementsStaleMs
                if (now - lastMeasurementAt > stale && now - lastRestart > stale) {
                    lastRestart = now
                    measurementRestarts++
                    guarded("unregisterGnssMeasurementsCallback") { m.unregisterGnssMeasurementsCallback(callback) }
                    guarded("registerGnssMeasurementsCallback") {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            m.registerGnssMeasurementsCallback(executor, callback)
                        } else {
                            @Suppress("DEPRECATION")
                            m.registerGnssMeasurementsCallback(callback, handler)
                        }
                    }
                }
            }
        }
        awaitClose { guarded("unregisterGnssMeasurementsCallback") { m.unregisterGnssMeasurementsCallback(callback) } }
    }

    /** Подкадры GPS LNAV из навигационных сообщений; прочие типы пока не разбираются. */
    fun navigationSubframes(): Flow<NavigationSubframe> = callbackFlow {
        val m = manager
        if (m == null || !Permissions.hasFineLocation(context)) {
            _navigationStatus.value = SourceStatus.PermissionDenied
            awaitClose { }
            return@callbackFlow
        }
        val callback = object : GnssNavigationMessage.Callback() {
            override fun onGnssNavigationMessageReceived(event: GnssNavigationMessage) {
                _navigationStatus.value = SourceStatus.Active
                logSink?.takeIf { it.isRecording }?.text(
                    GnssLoggerFormat.nav(event.svid, event.type, event.status, event.messageId, event.submessageId, event.data),
                )
                NavigationMessageMapping.gpsL1caSubframe(event.svid, event.type, event.data)?.let { trySend(it) }
            }

            @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // единственный способ узнать статус до API 33
            override fun onStatusChanged(status: Int) {
                _navigationStatus.value = when (status) {
                    STATUS_READY -> _navigationStatus.value.takeIf { it == SourceStatus.Active } ?: noNavigationYet()
                    STATUS_NOT_SUPPORTED -> SourceStatus.Unsupported("Чип не выдаёт навигационные сообщения")
                    else -> SourceStatus.Unavailable("Навигационные сообщения выключены (код $status)")
                }
            }
        }
        val ok = guarded("registerGnssNavigationMessageCallback") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                m.registerGnssNavigationMessageCallback(executor, callback)
            } else {
                @Suppress("DEPRECATION")
                m.registerGnssNavigationMessageCallback(callback, handler)
            }
        } == true
        _navigationStatus.value = if (ok) noNavigationYet() else SourceStatus.Unsupported("Регистрация отклонена")
        awaitClose {
            guarded("unregisterGnssNavigationMessageCallback") { m.unregisterGnssNavigationMessageCallback(callback) }
        }
    }

    /** Пока сообщений не было: если чип заявляет, что не умеет их выдавать, говорим об этом прямо. */
    private fun noNavigationYet(): SourceStatus =
        if (capabilities().navigationMessages == false) SourceStatus.Unsupported(NO_NAV_REASON) else SourceStatus.Waiting

    private fun GnssStatus.log(sink: RawLogRecorder) {
        val now = System.currentTimeMillis()
        for (i in 0 until satelliteCount) {
            sink.text(
                GnssLoggerFormat.status(
                    StatusLogRow(
                        unixTimeMillis = now,
                        signalCount = satelliteCount,
                        signalIndex = i,
                        constellationType = getConstellationType(i),
                        svid = getSvid(i),
                        carrierFrequencyHz = if (hasCarrierFrequencyHz(i)) getCarrierFrequencyHz(i).toDouble() else null,
                        cn0DbHz = getCn0DbHz(i).toDouble(),
                        azimuthDegrees = getAzimuthDegrees(i).toDouble(),
                        elevationDegrees = getElevationDegrees(i).toDouble(),
                        usedInFix = usedInFix(i),
                        hasAlmanac = hasAlmanacData(i),
                        hasEphemeris = hasEphemerisData(i),
                    ),
                ),
            )
        }
    }

    @Suppress("DEPRECATION") // AGC на уровне измерения: на API 33+ дублируется GnssAutomaticGainControl.
    private fun GnssMeasurementsEvent.log(sink: RawLogRecorder) {
        val c = clock
        val now = System.currentTimeMillis()
        measurements.forEach { m ->
            sink.text(
                GnssLoggerFormat.raw(
                    RawLogRow(
                        utcTimeMillis = now,
                        timeNanos = c.timeNanos,
                        leapSecond = if (c.hasLeapSecond()) c.leapSecond else null,
                        timeUncertaintyNanos = if (c.hasTimeUncertaintyNanos()) c.timeUncertaintyNanos else null,
                        fullBiasNanos = if (c.hasFullBiasNanos()) c.fullBiasNanos else null,
                        biasNanos = if (c.hasBiasNanos()) c.biasNanos else null,
                        biasUncertaintyNanos = if (c.hasBiasUncertaintyNanos()) c.biasUncertaintyNanos else null,
                        driftNanosPerSecond = if (c.hasDriftNanosPerSecond()) c.driftNanosPerSecond else null,
                        driftUncertaintyNanosPerSecond = if (c.hasDriftUncertaintyNanosPerSecond()) {
                            c.driftUncertaintyNanosPerSecond
                        } else {
                            null
                        },
                        hardwareClockDiscontinuityCount = c.hardwareClockDiscontinuityCount,
                        svid = m.svid,
                        timeOffsetNanos = m.timeOffsetNanos,
                        state = m.state,
                        receivedSvTimeNanos = m.receivedSvTimeNanos,
                        receivedSvTimeUncertaintyNanos = m.receivedSvTimeUncertaintyNanos,
                        cn0DbHz = m.cn0DbHz,
                        pseudorangeRateMps = m.pseudorangeRateMetersPerSecond,
                        pseudorangeRateUncertaintyMps = m.pseudorangeRateUncertaintyMetersPerSecond,
                        accumulatedDeltaRangeState = m.accumulatedDeltaRangeState,
                        accumulatedDeltaRangeMeters = m.accumulatedDeltaRangeMeters,
                        accumulatedDeltaRangeUncertaintyMeters = m.accumulatedDeltaRangeUncertaintyMeters,
                        carrierFrequencyHz = if (m.hasCarrierFrequencyHz()) m.carrierFrequencyHz.toDouble() else null,
                        multipathIndicator = m.multipathIndicator,
                        snrInDb = if (m.hasSnrInDb()) m.snrInDb else null,
                        constellationType = m.constellationType,
                        agcDb = if (m.hasAutomaticGainControlLevelDb()) m.automaticGainControlLevelDb else null,
                    ),
                ),
            )
        }
    }

    private fun GnssStatus.toSatellites(): List<SatelliteStatus> = (0 until satelliteCount).map { i ->
        val constellation = GnssMapping.constellation(getConstellationType(i))
        SatelliteStatus(
            constellation = constellation,
            svid = getSvid(i),
            band = GnssMapping.band(if (hasCarrierFrequencyHz(i)) getCarrierFrequencyHz(i).toDouble() else null),
            cn0DbHz = getCn0DbHz(i).toDouble(),
            elevationDeg = getElevationDegrees(i).toDouble(),
            azimuthDeg = getAzimuthDegrees(i).toDouble(),
            usedInFix = usedInFix(i),
        )
    }

    @Suppress("DEPRECATION") // AGC на уровне измерения: на API 33+ дублируется GnssAutomaticGainControl.
    private fun GnssMeasurementsEvent.toBatch(): GnssMeasurementBatch {
        val c = clock
        val raw = measurements.map { m ->
            RawMeasurementMapping.measurement(
                constellationType = m.constellationType,
                svid = m.svid,
                carrierFrequencyHz = if (m.hasCarrierFrequencyHz()) m.carrierFrequencyHz.toDouble() else null,
                cn0DbHz = m.cn0DbHz,
                receivedSvTimeNanos = m.receivedSvTimeNanos,
                receivedSvTimeUncertaintyNanos = m.receivedSvTimeUncertaintyNanos,
                timeOffsetNanos = m.timeOffsetNanos,
                state = m.state,
                pseudorangeRateMps = m.pseudorangeRateMetersPerSecond,
                pseudorangeRateUncertaintyMps = m.pseudorangeRateUncertaintyMetersPerSecond,
                agcDb = if (m.hasAutomaticGainControlLevelDb()) m.automaticGainControlLevelDb else null,
            )
        }
        val rawClock = RawMeasurementMapping.clock(
            timeNanos = c.timeNanos,
            fullBiasNanos = if (c.hasFullBiasNanos()) c.fullBiasNanos else null,
            biasNanos = if (c.hasBiasNanos()) c.biasNanos else null,
            driftNanosPerSecond = if (c.hasDriftNanosPerSecond()) c.driftNanosPerSecond else null,
            hardwareClockDiscontinuityCount = c.hardwareClockDiscontinuityCount,
            elapsedRealtimeNanos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && c.hasElapsedRealtimeNanos()) {
                c.elapsedRealtimeNanos
            } else {
                null
            },
        )
        return GnssMeasurementBatch(
            summary = toSummary(),
            epoch = RawGnssEpoch(rawClock, raw),
            leapSeconds = if (c.hasLeapSecond()) c.leapSecond else null,
            receivedAtMillis = System.currentTimeMillis(),
        )
    }

    @Suppress("DEPRECATION") // AGC на уровне измерения: на API 33+ дублируется GnssAutomaticGainControl.
    private fun GnssMeasurementsEvent.toSummary(): MeasurementSummary {
        val list = measurements.toList()
        val agc = list.filter { it.hasAutomaticGainControlLevelDb() }.map { it.automaticGainControlLevelDb }
        return MeasurementSummary(
            count = list.size,
            withCarrierPhase = list.count {
                it.accumulatedDeltaRangeState and GnssMeasurement.ADR_STATE_VALID != 0
            },
            bands = list.map { GnssMapping.band(if (it.hasCarrierFrequencyHz()) it.carrierFrequencyHz.toDouble() else null) }.toSet(),
            agcDb = agc.takeIf { it.isNotEmpty() }?.average(),
            timeMillis = System.currentTimeMillis(),
        )
    }

    private companion object {
        const val NO_NAV_REASON = "чип не отдаёт навигационные сообщения"
    }
}
