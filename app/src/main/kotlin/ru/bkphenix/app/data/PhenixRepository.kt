package ru.bkphenix.app.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.bkphenix.app.data.log.GnssLoggerFormat
import ru.bkphenix.app.data.log.PhenixLogRecords
import ru.bkphenix.app.data.log.RawLogRecorder
import ru.bkphenix.app.data.log.RawLogState
import ru.bkphenix.app.data.mapping.CellMapping
import ru.bkphenix.app.data.mapping.LocationMapping
import ru.bkphenix.app.data.mapping.NavigationMessageMapping
import ru.bkphenix.app.data.model.BleSnapshot
import ru.bkphenix.app.data.model.CellSnapshot
import ru.bkphenix.app.data.model.GnssCapabilitiesSnapshot
import ru.bkphenix.app.data.model.MeasurementSummary
import ru.bkphenix.app.data.model.NetworkTimeSample
import ru.bkphenix.app.data.model.SensorKind
import ru.bkphenix.app.data.model.RawLocation
import kotlin.math.abs
import kotlinx.coroutines.withContext
import ru.bkphenix.app.data.model.SensorSnapshot
import ru.bkphenix.core.inertial.DeadReckoningSource
import ru.bkphenix.core.terrain.GrossAltitudeVeto
import ru.bkphenix.core.integrity.MotionConsistencyMonitor
import ru.bkphenix.core.model.PositionSource
import ru.bkphenix.core.inertial.InertialEstimate
import ru.bkphenix.core.integrity.AppEvent
import ru.bkphenix.core.integrity.AppEventLog
import ru.bkphenix.core.track.MotionMode
import ru.bkphenix.core.track.MotionModeSuggester
import ru.bkphenix.core.track.MotionModeSuggestion
import ru.bkphenix.core.track.NavigationStartGate
import ru.bkphenix.app.data.model.SourceStatus
import ru.bkphenix.app.data.model.WifiSnapshot
import ru.bkphenix.app.data.source.BleDataSource
import ru.bkphenix.app.data.source.CellDataSource
import ru.bkphenix.app.data.source.GnssDataSource
import ru.bkphenix.app.data.source.LocationDataSource
import ru.bkphenix.app.data.source.NetworkTimeDataSource
import ru.bkphenix.app.data.source.RinexEphemerisInfo
import ru.bkphenix.app.data.source.RinexEphemerisSource
import ru.bkphenix.app.data.source.SensorDataSource
import ru.bkphenix.app.data.source.WifiDataSource
import ru.bkphenix.app.ui.satellites.SatelliteSummary
import ru.bkphenix.core.PhenixCore
import ru.bkphenix.core.PhenixSolution
import ru.bkphenix.core.anchor.Anchor
import ru.bkphenix.core.anchor.AnchorFreshness
import ru.bkphenix.core.anchor.AnchorMode
import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.gnss.NavigationSubframe
import ru.bkphenix.core.gnss.Pseudoranges
import ru.bkphenix.core.gnss.RawGnssEpoch
import ru.bkphenix.core.model.SatelliteStatus
import ru.bkphenix.core.model.TimeObservation
import ru.bkphenix.core.model.TimeSource
import ru.bkphenix.app.data.roads.RoadGraphStore
import ru.bkphenix.app.data.terrain.TerrainStore
import ru.bkphenix.app.data.tunnels.TunnelStore
import ru.bkphenix.core.roads.OffRoadStretchMonitor
import ru.bkphenix.core.roads.RoadSnapTracker
import ru.bkphenix.core.roads.SnapDecision
import ru.bkphenix.core.track.TrackPoint
import ru.bkphenix.core.tunnels.TunnelPassage
import ru.bkphenix.core.tunnels.TunnelPassageMonitor
import ru.bkphenix.core.tunnels.TunnelLayer
import ru.bkphenix.core.terrain.BarometricAltimeter
import ru.bkphenix.core.terrain.TerrainModel
import ru.bkphenix.core.terrain.VerticalCheck
import ru.bkphenix.core.terrain.VerticalIntegrityMonitor
import ru.bkphenix.core.roads.MapMatcher
import ru.bkphenix.core.roads.MatchResult
import ru.bkphenix.core.roads.OffRoadMonitor
import ru.bkphenix.core.roads.RoadGraph
import ru.bkphenix.core.integrity.IntegrityReport
import ru.bkphenix.core.integrity.IntegrityState
import ru.bkphenix.core.radio.CellLocator
import ru.bkphenix.core.radio.CellTowerDatabase
import ru.bkphenix.app.data.cells.AssetCellTowerDatabase
import ru.bkphenix.app.data.cells.CellDatabaseInfo
import ru.bkphenix.core.radio.EmptyCellTowerDatabase
import ru.bkphenix.core.radio.LearnedCellDatabase
import ru.bkphenix.core.map.EuropeanRussia

/** Внутренности эпохи для «Диагностики» и журнала: запреты, датчики, счисление, вышки. */
data class EpochDiagnostics(
    val timeMillis: Long,
    val motionMode: MotionMode,
    val altitudeVeto: Boolean,
    val motionVeto: Boolean,
    val motionReasons: List<String>,
    val motion: ru.bkphenix.core.inertial.MotionSummary?,
    val gnssSpeedMps: Double?,
    val deadReckoning: ru.bkphenix.core.inertial.InertialEstimate?,
    val deadReckoningIndependent: Boolean,
    val compassHeadingDeg: Double?,
    val observations: List<ru.bkphenix.core.model.PositionObservation>,
    val cellFix: ru.bkphenix.core.model.PositionObservation?,
    val learnedCells: Int,
)

/** Статистика проверки чётности GPS LNAV. */
data class NavigationStats(val words: Long = 0, val parityFailures: Long = 0)

/** Статусы всех источников для экрана «Диагностика». */
data class SourceStatuses(val items: Map<String, SourceStatus> = emptyMap())

/**
 * Единая точка сбора данных: подписывается на все источники, складывает наблюдения
 * и раз в секунду решает эпоху в [PhenixCore]. Запускается foreground-сервисом.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhenixRepository(
    private val location: LocationDataSource,
    private val gnss: GnssDataSource,
    private val cells: CellDataSource,
    private val wifi: WifiDataSource,
    private val ble: BleDataSource,
    private val sensors: SensorDataSource,
    private val networkTimeSource: NetworkTimeDataSource,
    private val logRecorder: RawLogRecorder,
    private val rinex: RinexEphemerisSource,
    cellTowers: CellTowerDatabase = EmptyCellTowerDatabase,
    /** Файл своей обучаемой базы вышек; null — база живёт только в памяти. */
    private val learnedCellsFile: java.io.File? = null,
    /** Дорожный граф для привязки к дорогам; null — привязка выключена. */
    private val roads: RoadGraphStore? = null,
    /** Рельеф и геоид для проверки высоты ГНСС; null — проверка выключена. */
    private val terrain: TerrainStore? = null,
    /** Слой автомобильных тоннелей; null — проезд тоннеля не распознаётся. */
    private val tunnels: TunnelStore? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Монотонное время в мс в базе ИИБ (elapsedRealtime). */
    private val realtime: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val gnssProfiles: ru.bkphenix.core.gnss.DeviceGnssProfileSelector = ru.bkphenix.core.gnss.DeviceGnssProfileSelector(),
) {
    /** Ядро не потокобезопасно: все обращения — через один поток. */
    private val coreDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + coreDispatcher)
    private val core = PhenixCore()
    private val cellTowers = cellTowers
    /** Своя обучаемая база поверх офлайн-базы: где телефон видел соты при надёжной позиции. */
    private val learnedCells = LearnedCellDatabase(cellTowers)
    private val cellLocator = CellLocator(learnedCells)
    private val _learnedCellCount = MutableStateFlow(0)
    /** Сколько сот и станций своя база уже знает надёжно — для диагностики. */
    val learnedCellCount: StateFlow<Int> = _learnedCellCount.asStateFlow()
    private var learnedDirty = false
    private var learnedSavedAt = 0L

    /** Офлайн-база вышек: сколько сот и откуда, или null, если не загружена. */
    val cellDatabaseInfo: StateFlow<CellDatabaseInfo?> =
        (cellTowers as? AssetCellTowerDatabase)?.info ?: MutableStateFlow(null)
    private val aggregator = ObservationAggregator()

    // Привязка к дорогам: только для показа и как сигнал целостности. Привязанная точка в компаратор
    // не идёт и решение не подменяет, чтобы не маскировать увод ГНСС.
    private var matcher: Pair<RoadGraph, MapMatcher>? = null
    private val offRoad = OffRoadMonitor()
    private val offRoadStretch = OffRoadStretchMonitor()
    private val snapTracker = RoadSnapTracker()
    private val _roadMatch = MutableStateFlow<MatchResult?>(null)
    private val _snap = MutableStateFlow<SnapDecision?>(null)
    private val _snappedTrack = MutableStateFlow<List<TrackPoint>>(emptyList())
    private var tunnelMonitor: Pair<TunnelLayer, TunnelPassageMonitor>? = null
    private val _tunnelPassage = MutableStateFlow<TunnelPassage?>(null)

    // Высота: барометр против рельефа (шаг 5c). Монитор пересоздаётся при смене файла рельефа,
    // барометр (и его калибровка) — общий.
    private val barometer = BarometricAltimeter()
    private var vertical: Pair<TerrainModel, VerticalIntegrityMonitor>? = null
    private var lastGps: RawLocation? = null
    private var lastGpsElapsedMs = 0L
    private val _verticalCheck = MutableStateFlow<VerticalCheck?>(null)
    private val _diagnostics = MutableStateFlow<EpochDiagnostics?>(null)
    val diagnostics: StateFlow<EpochDiagnostics?> = _diagnostics.asStateFlow()
    @Volatile private var lastCellFix: ru.bkphenix.core.model.PositionObservation? = null
    @Volatile private var loadedMapRegion: String? = null
    /** Итог вертикальной проверки последней эпохи: высоты ГНСС, рельефа, барометра и расхождение. */
    val verticalCheck: StateFlow<VerticalCheck?> = _verticalCheck.asStateFlow()
    /** Итог привязки последней эпохи: исходная точка, точка на дороге, расстояние до дороги. */
    val roadMatch: StateFlow<MatchResult?> = _roadMatch.asStateFlow()
    /** Согласована ли привязка текущей эпохи (слой привязанного трека). */
    val snapDecision: StateFlow<SnapDecision?> = _snap.asStateFlow()
    /** Накопленный привязанный трек режима «Авто»; честный трек не меняется. */
    val snappedTrack: StateFlow<List<TrackPoint>> = _snappedTrack.asStateFlow()
    /** Проезд автомобильного тоннеля последней эпохи. */
    val tunnelPassage: StateFlow<TunnelPassage?> = _tunnelPassage.asStateFlow()
    private val pendingSubframes = ArrayList<NavigationSubframe>()
    private var pendingRaw: RawGnssEpoch? = null
    private var rawTimeOffsetMs: Long? = null
    private var gnssTimeOffsetMs: Long? = null
    private var networkTimeSample: NetworkTimeSample? = null
    private var job: Job? = null
    private var watchdog: Job? = null
    private var resourceJob: Job? = null
    @Volatile private var lastEpochRealtime = 0L

    /** Сведения о питании (сон, экран, батарея) для записей о перерывах; задаёт контейнер приложения. */
    var powerInfo: (() -> Map<String, Any?>)? = null

    private val _solution = MutableStateFlow<PhenixSolution?>(null)
    val solution: StateFlow<PhenixSolution?> = _solution.asStateFlow()
    private val _satellites = MutableStateFlow<List<SatelliteStatus>>(emptyList())
    val satellites: StateFlow<List<SatelliteStatus>> = _satellites.asStateFlow()
    private val _satellitesFromMeasurements = MutableStateFlow(false)

    /** true — список спутников построен по сырым измерениям, потому что GnssStatus не приходит. */
    val satellitesFromMeasurements: StateFlow<Boolean> = _satellitesFromMeasurements.asStateFlow()
    val satelliteStatusCallbacks: StateFlow<Long> get() = gnss.statusCallbacks
    private var lastStatusAtMillis = 0L
    private var lastStatusElapsedMs = 0L
    private val _measurements = MutableStateFlow<MeasurementSummary?>(null)
    val measurements: StateFlow<MeasurementSummary?> = _measurements.asStateFlow()
    private val _navigation = MutableStateFlow(NavigationStats())
    val navigation: StateFlow<NavigationStats> = _navigation.asStateFlow()
    private val _capabilities = MutableStateFlow<GnssCapabilitiesSnapshot?>(null)
    val capabilities: StateFlow<GnssCapabilitiesSnapshot?> = _capabilities.asStateFlow()
    private val _cells = MutableStateFlow<List<CellSnapshot>>(emptyList())
    val cellList: StateFlow<List<CellSnapshot>> = _cells.asStateFlow()
    private val _wifi = MutableStateFlow<List<WifiSnapshot>>(emptyList())
    val wifiList: StateFlow<List<WifiSnapshot>> = _wifi.asStateFlow()
    private val _ble = MutableStateFlow<List<BleSnapshot>>(emptyList())
    val bleList: StateFlow<List<BleSnapshot>> = _ble.asStateFlow()
    private val _sensors = MutableStateFlow<Map<SensorKind, SensorSnapshot>>(emptyMap())
    /** Счисление пути по ИИБ: источник компаратора и позиция карты при пропадании ГНСС. */
    private val deadReckoning = DeadReckoningSource()
    private val altitudeVeto = GrossAltitudeVeto()
    private val motionMonitor = MotionConsistencyMonitor()
    private val pedestrianSmoother = ru.bkphenix.core.track.PedestrianSmoother()
    private var motionVeto = false
    private val modeSuggester = MotionModeSuggester()
    private val startGate = NavigationStartGate()
    private val eventLog = AppEventLog()
    private var lastIntegrity: IntegrityState? = null
    private val _modeSuggestion = MutableStateFlow<MotionModeSuggestion?>(null)
    val modeSuggestion: StateFlow<MotionModeSuggestion?> = _modeSuggestion.asStateFlow()
    private val _navigationAllowed = MutableStateFlow(false)
    val navigationAllowed: StateFlow<Boolean> = _navigationAllowed.asStateFlow()
    private val _events = MutableStateFlow<List<AppEvent>>(emptyList())
    val events: StateFlow<List<AppEvent>> = _events.asStateFlow()

    /** Режим счисления; задаётся человеком с карты. Предложение режима само его не меняет. */
    var motionMode: MotionMode
        get() = deadReckoning.mode
        set(value) {
            if (deadReckoning.mode != value) recordEvent("mode", "режим: ${value.displayName}")
            deadReckoning.mode = value
            core.anchorManager.motionMode = value
            core.motionMode = value
            modeSuggester.reset()
            _modeSuggestion.value = null
        }

    /** Текущая оценка счисления пути или null. */
    fun deadReckoningEstimate(): InertialEstimate? = deadReckoning.estimate(realtime())

    /** Курс верха телефона по компасу (истинный), градусы; null — магнитометра нет. */
    fun compassHeadingDeg(): Double? = deadReckoning.compassHeadingDeg()

    val sensorReadings: StateFlow<Map<SensorKind, SensorSnapshot>> = _sensors.asStateFlow()
    private val _networkTime = MutableStateFlow<NetworkTimeSample?>(null)
    val networkTime: StateFlow<NetworkTimeSample?> = _networkTime.asStateFlow()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Запись сырого лога (GnssLogger txt + JSONL) для разбора на ПК. */
    val logState: StateFlow<RawLogState> get() = logRecorder.state

    init {
        gnss.logSink = logRecorder
    }

    fun startLog() = logRecorder.start()

    fun stopLog() = logRecorder.stop()

    /** Файлы последнего завершённого журнала (txt и JSONL). */
    val lastLogFiles: List<java.io.File> get() = logRecorder.lastFinished

    fun flushLog() = logRecorder.flush()

    fun deleteLogs() = logRecorder.deleteFinished()

    fun localLogNames(): Set<String> = logRecorder.finishedNames()

    fun deleteUploadedLogs(names: Collection<String>) = logRecorder.deleteNamed(names)

    /** Статусы источников по имени для диагностики. */
    val statusFlows: Map<String, StateFlow<SourceStatus>> = linkedMapOf(
        "Местоположение" to location.status,
        "Спутники" to gnss.status,
        "Сырые измерения" to gnss.measurementsStatus,
        "Навигационные сообщения" to gnss.navigationStatus,
        "Сотовые вышки" to cells.status,
        "Wi-Fi" to wifi.status,
        "Wi-Fi RTT" to wifi.rttStatus,
        "Bluetooth/BLE" to ble.status,
        "Датчики" to sensors.status,
        "Сетевое время" to networkTimeSource.status,
        "Эфемериды RINEX" to rinex.status,
    )

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        lastEpochRealtime = realtime()
        // Базы и эфемериды — один раз на запуск сервиса: перезапуск источников (сторож, новая запись) их не трогает.
        if (resourceJob?.isActive != true) resourceJob = scope.launch {
            (cellTowers as? AssetCellTowerDatabase)?.let { launch { it.load() } }
            launch { loadLearnedCells() }
            roads?.let { launch { it.load() } }
            terrain?.let { launch { it.load() } }
            tunnels?.let { launch { it.load() } }
            launch { refreshEphemerides() }
        }
        job = scope.launch {
            _capabilities.value = gnss.capabilities()
            collectSafely(location.locations()) { raw ->
                LocationMapping.toObservation(raw)?.let(aggregator::put)
                if (raw.provider == "gps") {
                    gnssTimeOffsetMs = raw.timeMillis - clock()
                    lastGps = raw
                    lastGpsElapsedMs = raw.elapsedRealtimeNanos / 1_000_000L
                }
                if (logRecorder.isRecording) {
                    logRecorder.text(
                        GnssLoggerFormat.fix(
                            raw.provider, raw.latitude, raw.longitude, raw.altitude, raw.accuracy68M,
                            raw.timeMillis, raw.elapsedRealtimeNanos, raw.isMock,
                        ),
                    )
                }
            }
            collectSafely(gnss.satellites()) {
                lastStatusAtMillis = clock()
                lastStatusElapsedMs = realtime()
                _satellitesFromMeasurements.value = false
                _satellites.value = it
            }
            collectSafely(gnss.measurements()) { batch ->
                _measurements.value = batch.summary
                pendingRaw = batch.epoch
                if (clock() - lastStatusAtMillis > STATUS_STALE_MILLIS) {
                    _satellitesFromMeasurements.value = true
                    _satellites.value = SatelliteSummary.fromMeasurements(batch.epoch)
                }
                val leap = batch.leapSeconds ?: Pseudoranges.DEFAULT_LEAP_SECONDS
                rawTimeOffsetMs = Pseudoranges.utcMillis(batch.epoch.clock, leap)?.let { it - batch.receivedAtMillis }
            }
            collectSafely(gnss.navigationSubframes()) { subframe ->
                pendingSubframes += subframe
                val failures = NavigationMessageMapping.parityFailureCount(subframe.words)
                _navigation.update { NavigationStats(it.words + subframe.words.size, it.parityFailures + failures) }
            }
            collectSafely(cells.cells()) { list ->
                _cells.value = list
                cellLocator.locate(list.map(CellMapping::toMeasurement), clock()).also { lastCellFix = it }?.let(aggregator::put)
            }
            collectSafely(wifi.scans()) { _wifi.value = it }
            collectSafely(ble.beacons()) { _ble.value = it }
            collectSafely(sensors.readings()) { s ->
                _sensors.update { it + (s.kind to s) }
                if (s.kind == SensorKind.BAROMETER) s.values.firstOrNull()?.let { barometer.onPressure(it.toDouble()) }
            }
            collectSafely(sensors.imu()) { deadReckoning.onImu(it) }
            collectSafely(networkTimeSource.samples()) {
                networkTimeSample = it
                _networkTime.value = it
            }
            lastEpochRealtime = realtime()
            while (true) {
                val rt = realtime()
                val gap = rt - lastEpochRealtime
                if (gap > STALL_MILLIS) onStall(gap)
                lastEpochRealtime = rt
                guardedEpoch()
                delay(EPOCH_MILLIS)
            }
        }
        _running.value = true
        startWatchdog()
    }

    /**
     * Эпоха без права уронить цикл (0.8.3): исключение в одной эпохе пишется в журнал и логкат,
     * а цикл и подписки на источники продолжают работать.
     */
    private fun guardedEpoch() {
        try {
            solveEpoch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            epochErrors++
            Log.e(TAG, "Ошибка в эпохе", e)
            if (logRecorder.isRecording) {
                logRecorder.json("error", clock(), mapOf("where" to "epoch", "error" to e.toString(), "stack" to e.stackTraceToString().take(STACK_LIMIT)))
            }
        }
    }

    /**
     * Перерыв в обработке эпох (0.8.3). Поездка 18.11.2026 18:39: обработка встала на 24 минуты при живом процессе,
     * GPS и датчики перестали приходить, трек не писался 9 км. После такого перерыва прошлое состояние (счисление,
     * фильтр непрерывности, устаревшие наблюдения) — уже не свидетель, а подписки на источники перерегистрируются.
     */
    private fun onStall(gapMillis: Long) {
        stalls++
        Log.w(TAG, "Перерыв в обработке эпох: $gapMillis мс")
        if (logRecorder.isRecording) logRecorder.json("stall", clock(), stallFields(gapMillis))
        resyncState()
        if (gapMillis > SOURCE_RESTART_GAP_MILLIS) scope.launch { restartSources() }
    }

    /** Состояние питания для разбора перерывов: сон, экран, исключение из оптимизации батареи. */
    private fun stallFields(gapMillis: Long): Map<String, Any?> = buildMap {
        put("gapMs", gapMillis)
        powerInfo?.invoke()?.let { putAll(it) }
    }

    /** Сброс состояния, которое после перерыва или в новой записи врёт: счисление, непрерывность, сглаживание, наблюдения. */
    private fun resyncState() {
        deadReckoning.reset()
        core.continuity.reset()
        motionMonitor.reset()
        core.reset()
        pedestrianSmoother.reset()
        altitudeVeto.reset()
        offRoad.reset()
        offRoadStretch.reset()
        snapTracker.reset()
        _snap.value = null
        _snappedTrack.value = emptyList()
        tunnelMonitor?.second?.reset()
        _tunnelPassage.value = null
        matcher?.second?.reset()
        motionVeto = false
        aggregator.clear()
        pendingRaw = null
        pendingSubframes.clear()
        lastGps = null
    }

    /** Перезапуск подписок на все источники (GPS, датчики, соты): так же, как при перезапуске приложения. */
    private fun restartSources() {
        synchronized(this) {
            job?.cancel()
            job = null
        }
        start()
    }

    /**
     * Сторож цикла (0.8.3): если эпохи не идут дольше [WATCHDOG_STALE_MILLIS] (цикл остановился, а процесс жив),
     * источники перезапускаются. Работает вне задачи цикла, поэтому её гибель не останавливает и сторожа.
     */
    private fun startWatchdog() {
        if (watchdog?.isActive == true) return
        watchdog = scope.launch {
            while (true) {
                delay(WATCHDOG_TICK_MILLIS)
                if (!_running.value) continue
                val idle = realtime() - lastEpochRealtime
                if (job?.isActive != true || idle > WATCHDOG_STALE_MILLIS) {
                    Log.w(TAG, "Сторож: эпох нет $idle мс, перезапуск источников")
                    watchdogRestarts++
                    if (logRecorder.isRecording) logRecorder.json("watchdog", clock(), stallFields(idle))
                    resyncState()
                    restartSources()
                }
            }
        }
    }

    /**
     * Начало новой записи (0.8.3): «Запись» начинается с чистого листа, как после перезапуска приложения.
     * 16.11.2026 запись началась с якоря и счисления прошлой поездки в 20 км: настоящая GNSS 25 с отвергалась.
     * Якорь сохраняется, только если он актуален по свежей оценке (человек часто ставит его прямо перед записью).
     */
    fun beginSession() {
        scope.launch {
            val a = _solution.value?.anchor
            // Оценка якоря должна быть свежей: если эпох давно не было (сервис стоял, телефон спал), «актуален» — устаревшее.
            val keepAnchor = a?.anchor != null && a.freshness == AnchorFreshness.ACTUAL &&
                realtime() - lastEpochRealtime <= SESSION_ANCHOR_FRESH_MILLIS
            if (!keepAnchor) core.anchorManager.clear()
            resyncState()
            restartSources()
            if (logRecorder.isRecording) {
                logRecorder.json("session", clock(), mapOf("anchorKept" to keepAnchor) + (powerInfo?.invoke() ?: emptyMap()))
            }
        }
    }

    /** Счётчики для диагностики: ошибки эпох, перерывы, перезапуски сторожем. */
    @Volatile var epochErrors: Int = 0
        private set
    @Volatile var stalls: Int = 0
        private set
    @Volatile var watchdogRestarts: Int = 0
        private set

    @Synchronized
    fun stop() {
        scope.launch { saveLearnedCells(force = true) }
        watchdog?.cancel()
        watchdog = null
        resourceJob?.cancel()
        resourceJob = null
        job?.cancel()
        job = null
        _running.value = false
    }

    fun setAnchor(point: GeoPoint, accuracyM: Double, mode: AnchorMode = AnchorMode.MANUAL) {
        scope.launch {
            core.anchorManager.setAnchor(Anchor(point, accuracyM, clock(), mode))
            verticalMonitor()?.calibrateAtAnchor(point, clock())
            if (mode == AnchorMode.MANUAL) {
                startGate.confirmStart()
                refreshNavigationAllowed()
                recordEvent("anchor", "якорь установлен")
            }
            solveEpoch()
        }
    }

    fun clearAnchor() {
        scope.launch {
            core.anchorManager.clear()
            solveEpoch()
        }
    }

    /** «Да» на предложение поставить якорь на остановке: точка становится ручным (доверенным) якорем. */
    fun confirmAnchorSuggestion() {
        scope.launch {
            val now = clock()
            val p = _solution.value?.anchor?.suggestion
            if (core.anchorManager.confirmSuggestion(now)) {
                p?.let { verticalMonitor()?.calibrateAtAnchor(it, now) }
                startGate.confirmStart()
                refreshNavigationAllowed()
                recordEvent("anchor", "якорь подтверждён")
                solveEpoch()
            }
        }
    }

    /** Стартовая точка: навигация разрешается, якорь при этом не становится доверенным сам. */
    fun confirmStartPoint() {
        scope.launch {
            startGate.confirmStart()
            refreshNavigationAllowed()
            recordEvent("start", "стартовая точка подтверждена")
        }
    }

    fun acceptModeSuggestion() {
        val suggested = _modeSuggestion.value?.suggested ?: return
        modeSuggester.accept()
        motionMode = suggested
        recordEvent("mode", "принят предложенный режим ${suggested.displayName}")
    }

    fun dismissModeSuggestion() {
        modeSuggester.dismiss(clock())
        _modeSuggestion.value = null
        recordEvent("mode", "предложение режима отклонено")
    }

    fun recordEvent(kind: String, message: String) {
        eventLog.add(clock(), kind, message)
        _events.value = eventLog.events
    }

    private fun refreshNavigationAllowed() {
        _navigationAllowed.value = startGate.allowed(core.anchorManager.isTrusted)
    }

    /** «Позже»: предложения якоря не показываются 10 минут. */
    fun dismissAnchorSuggestion() {
        scope.launch {
            core.anchorManager.dismissSuggestion(clock())
            solveEpoch()
        }
    }

    /** Сведения о запасных эфемеридах RINEX. */
    val rinexInfo: StateFlow<RinexEphemerisInfo?> get() = rinex.info

    /**
     * Запасные эфемериды: сразу из кэша, затем из сети каждые [RINEX_REFRESH_MILLIS]
     * (при неудаче — повтор через [RINEX_RETRY_MILLIS]). Загрузка в хранилище идёт в потоке ядра.
     */
    private suspend fun refreshEphemerides() {
        rinex.loadCached(clock())?.let { core.gnssProcessor.ephemerides.replaceExternalNav(it.ephemerides, it.ionosphere) }
        while (true) {
            val fresh = rinex.download(clock())
            if (fresh != null) core.gnssProcessor.ephemerides.replaceExternalNav(fresh.ephemerides, fresh.ionosphere)
            delay(if (fresh != null) RINEX_REFRESH_MILLIS else RINEX_RETRY_MILLIS)
        }
    }

    private fun matchRoad(solution: PhenixSolution): MatchResult? {
        val graph = roads?.graph ?: return null
        val point = solution.point ?: return null
        val m = matcher?.takeIf { it.first === graph }?.second ?: MapMatcher(graph).also { matcher = graph to it }
        return m.match(point, solution.accuracyM, motionMode)
    }

    private fun updateTunnel(solution: PhenixSolution, gnssPresent: Boolean, now: Long): TunnelPassage? {
        val layer = tunnels?.layer ?: return null
        val monitor = tunnelMonitor?.takeIf { it.first === layer }?.second
            ?: TunnelPassageMonitor(layer).also { tunnelMonitor = layer to it }
        val point = solution.point ?: deadReckoning.estimate(realtime())?.point
        return monitor.update(point, solution.accuracyM, motionMode, gnssPresent, now)
    }

    private fun verticalMonitor(): VerticalIntegrityMonitor? {
        val model = terrain?.model ?: return null
        return vertical?.takeIf { it.first === model }?.second
            ?: VerticalIntegrityMonitor(model, barometer).also { vertical = model to it }
    }

    /**
     * Высота ГНСС — только свежий фикс провайдера gps (эллипсоидальная высота Location). Рельеф берётся
     * под самим фиксом: проверяется согласованность фикса, а не итога — иначе после запрета GNSS по
     * высоте (итог без GNSS) проверять стало бы нечего и запрет снимался бы сам.
     */
    private fun checkVertical(solution: PhenixSolution, now: Long): VerticalCheck? {
        val monitor = verticalMonitor() ?: return null
        val gps = lastGps?.takeIf { abs(now - it.timeMillis) < GPS_FRESH_MILLIS }
        val trusted = solution.integrity.state == IntegrityState.OK
        val point = gps?.let { GeoPoint(it.latitude, it.longitude) } ?: solution.point
        return monitor.update(
            point, gps?.altitude, gps?.verticalAccuracyM?.toDouble(), motionMode, trusted, now,
        )
    }

    private fun ensureRegionData(point: GeoPoint?) {
        val region = point?.let { EuropeanRussia.regionAt(it) } ?: return
        if (region.id == loadedMapRegion) return
        loadedMapRegion = region.id
        scope.launch {
            roads?.loadRegion(region.id)
            terrain?.loadRegion(region.id)
        }
    }

    private fun solveEpoch() {
        val now = clock()
        core.motionMode = motionMode
        ensureRegionData(_solution.value?.point ?: lastGps?.let { GeoPoint(it.latitude, it.longitude) })
        gnssProfiles.observe(
            nowElapsedMs = realtime(),
            lastFixElapsedMs = lastGpsElapsedMs,
            lastStatusElapsedMs = lastStatusElapsedMs,
            lastMeasurementsElapsedMs = gnss.lastMeasurementElapsedMs,
        )
        val time = buildList {
            // Время по часам приёмника точнее времени Location; если сырых данных нет — берём Location.
            (rawTimeOffsetMs ?: gnssTimeOffsetMs)?.let { add(TimeObservation(TimeSource.GNSS, now + it, GNSS_TIME_UNCERTAINTY_MS)) }
            networkTimeSample?.let { add(TimeObservation(TimeSource.NITZ, now + it.offsetMillis, it.uncertaintyMillis)) }
        }
        val subframes = pendingSubframes.toList().also { pendingSubframes.clear() }
        val raw = pendingRaw.also { pendingRaw = null }
        // Прогноз счисления берём до учёта решения этой эпохи, чтобы он проверял его независимо.
        val rt = realtime()
        deadReckoning.observation(rt, now)?.let(aggregator::put)
        val fresh = aggregator.fresh(now)
        val solved = core.solve(
            observations = fresh,
            nowMillis = now,
            timeObservations = time,
            rawGnss = raw,
            navigationSubframes = subframes,
            gnssVetoed = altitudeVeto.active || motionVeto,
        )
        val match = matchRoad(solved)
        _roadMatch.value = match
        val gnssPresent = lastGps?.let { abs(now - it.timeMillis) < GPS_FRESH_MILLIS } == true
        val passage = updateTunnel(solved, gnssPresent, now)
        _tunnelPassage.value = passage
        if (passage?.gentleExit == true) core.continuity.beginWarmup(now)
        val dr = deadReckoning.estimate(rt)
        val snap = snapTracker.update(
            match,
            headingDeg = dr?.bearingDeg,
            speedMps = dr?.speedMps?.takeIf { it > 0.0 },
            timeMillis = now,
            mode = motionMode,
            accuracyM = solved.accuracyM,
            integrity = solved.integrity.state.name,
        )
        _snap.value = snap
        _snappedTrack.value = snapTracker.snappedTrack
        val check = checkVertical(solved, now)
        _verticalCheck.value = check
        // Грубая ошибка высоты (подмена у Шереметьево: +780 м) — запрет GNSS со следующей эпохи;
        // счисление, привязанное к подменённой GNSS, сбрасывается.
        if (altitudeVeto.update(check?.residualM)) deadReckoning.resetIfUnconfirmed()
        // Движение ГНСС против датчиков (шаги, покой, поворот): подменённая точка у Шереметьево едет ~100 км/ч,
        // а человек идёт пешком. Сверяется фикс чипа, а не итог — запрет со следующей эпохи.
        val motion = deadReckoning.motionSummary(rt)
        // В машине вибрация похожа на шаги: правило «шаги против скорости» только пешком и без режима (0.8.1;
        // DOOGEE 12.11 — 336 ложных запретов ГНСС в «Авто»).
        motionMonitor.stepsRule = !motionMode.wheeled
        // Движение ГНСС подтверждено сотами или сетью — правила «шаги/покой» не применяются (вагон МЦК, 15.11.2026).
        val corroborated = solved.comparison.accepted.any { it.source == PositionSource.GNSS } &&
            solved.comparison.accepted.any { (it.source == PositionSource.CELL || it.source == PositionSource.NETWORK) && !it.gnssDerived }
        val motionCheck = motionMonitor.update(fresh.firstOrNull { it.source == PositionSource.GNSS }, motion, now, corroborated)
        val offRoadReport = offRoad.update(match, motionCheck.gnssSpeedMps)
        val stretchReport = offRoadStretch.update(match, motionMode, motionCheck.gnssSpeedMps)
        if (motionCheck.veto && !motionVeto) deadReckoning.resetIfUnconfirmed()
        motionVeto = motionCheck.veto
        val extra = listOfNotNull(offRoadReport, stretchReport, check?.report, altitudeVeto.report(), motionCheck.report).filter { it.state != IntegrityState.OK }
        val mergedCore = if (extra.isEmpty()) solved
        else solved.copy(integrity = IntegrityReport.merge(listOf(solved.integrity) + extra))
        val merged = if (passage != null) mergedCore.copy(integrity = TunnelPassageMonitor.adjust(mergedCore.integrity, passage)) else mergedCore
        // Пешком на грубых источниках точка не скачет быстрее пешехода (0.8.3).
        val solution = merged.point?.let { p ->
            val out = pedestrianSmoother.apply(p, merged.accuracyM ?: DEFAULT_SMOOTH_SIGMA_M, now, motionMode)
            if (out.limited) merged.copy(point = out.point, accuracyM = out.accuracyM) else merged
        } ?: merged
        _solution.value = solution
        refreshNavigationAllowed()
        val motionNow = deadReckoning.motionSummary(rt)
        _modeSuggestion.value = modeSuggester.update(
            nowMillis = now,
            current = motionMode,
            speedMps = motionCheck.gnssSpeedMps,
            walking = motionNow?.walking == true,
            steps = motionNow?.steps ?: 0,
        )
        _modeSuggestion.value?.let { recordEvent("mode", "предложен режим ${it.suggested.displayName}") }
        if (lastIntegrity != solution.integrity.state) {
            lastIntegrity = solution.integrity.state
            recordEvent("integrity", solution.integrity.state.description)
        }
        if (altitudeVeto.active) recordEvent("veto", "запрет ГНСС по высоте")
        if (motionVeto) recordEvent("veto", "запрет ГНСС по движению")
        // Независимость привязки и запрет подпитки собственным итогом — в DeadReckoningSource.onSolution.
        deadReckoning.onSolution(solution, rt)
        solution.point?.let { updateDeclination(it, now) }
        learnCells(solution, now)
        val diag = EpochDiagnostics(
            timeMillis = now,
            motionMode = motionMode,
            altitudeVeto = altitudeVeto.active,
            motionVeto = motionVeto,
            motionReasons = motionCheck.report.reasons,
            motion = motion,
            gnssSpeedMps = motionCheck.gnssSpeedMps,
            deadReckoning = deadReckoning.estimate(rt),
            deadReckoningIndependent = deadReckoning.isAnchorIndependent,
            compassHeadingDeg = deadReckoning.compassHeadingDeg(),
            observations = fresh,
            cellFix = lastCellFix,
            learnedCells = learnedCells.matureCount,
        )
        _diagnostics.value = diag
        if (logRecorder.isRecording) {
            logRecorder.json(
                "epoch",
                now,
                PhenixLogRecords.epoch(
                    solution = solution,
                    measurements = _measurements.value,
                    satellites = _satellites.value.size,
                    satellitesFromMeasurements = _satellitesFromMeasurements.value,
                    cells = _cells.value,
                    sensors = _sensors.value.values,
                    networkTime = networkTimeSample,
                    observations = fresh,
                    motion = motion,
                    gnssSpeedMps = motionCheck.gnssSpeedMps,
                    context = PhenixLogRecords.context(diag, check, match, _wifi.value, _ble.value, lastGps, passage, snap.consistent),
                ),
            )
        }
    }

    /**
     * Обучение своей базы вышек — только по фиксу чипа при целостности «OK», без запрета ГНСС по высоте и движению,
     * с точностью не хуже 30 м и в пределах 30 м от итога: подменённая ГНСС не должна отравить базу, а итог,
     * собранный из самих вышек, — учить их по себе.
     */
    private fun learnCells(solution: PhenixSolution, now: Long) {
        if (solution.integrity.state != IntegrityState.OK || altitudeVeto.active || motionVeto) return
        val gps = lastGps?.takeIf { abs(now - it.timeMillis) < GPS_FRESH_MILLIS && !it.isMock } ?: return
        val acc = gps.accuracy68M?.toDouble() ?: return
        val point = GeoPoint(gps.latitude, gps.longitude)
        val out = solution.point ?: return
        if (out.distanceTo(point) > LearnedCellDatabase.MAX_ACCURACY_M) return
        val cellsNow = _cells.value.map(CellMapping::toMeasurement)
        if (learnedCells.learn(cellsNow, point, acc, now) > 0) {
            learnedDirty = true
            _learnedCellCount.value = learnedCells.matureCount
        }
        if (now - learnedSavedAt > LEARNED_SAVE_MILLIS) saveLearnedCells(force = false)
    }

    private suspend fun loadLearnedCells() {
        val file = learnedCellsFile ?: return
        val bytes = withContext(Dispatchers.IO) { runCatching { file.takeIf { it.exists() }?.readBytes() }.getOrNull() } ?: return
        runCatching { learnedCells.merge(bytes.inputStream()) }.onFailure { Log.w(TAG, "Своя база вышек не прочитана", it) }
        _learnedCellCount.value = learnedCells.matureCount
        learnedSavedAt = clock()
    }

    /** Снимок пишется в потоке ядра, на диск — в IO через временный файл (обрыв записи не портит базу). */
    private fun saveLearnedCells(force: Boolean) {
        val file = learnedCellsFile ?: return
        // Сохраняем, только если есть что: и по таймеру, и при остановке (force — не ждать таймера).
        if (!learnedDirty || (!force && clock() - learnedSavedAt < LEARNED_SAVE_MILLIS)) return
        learnedDirty = false
        learnedSavedAt = clock()
        val bytes = java.io.ByteArrayOutputStream().also { learnedCells.write(it) }.toByteArray()
        scope.launch(Dispatchers.IO) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = java.io.File(file.path + ".tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            }.onFailure { Log.w(TAG, "Своя база вышек не сохранена", it) }
        }
    }

    /** Экспорт своей базы вышек (формат BKLC 1) — перенести на другой телефон или сохранить. */
    suspend fun exportLearnedCells(out: java.io.OutputStream) {
        val bytes = withContext(coreDispatcher) { java.io.ByteArrayOutputStream().also { learnedCells.write(it) }.toByteArray() }
        withContext(Dispatchers.IO) { out.write(bytes); out.flush() }
    }

    /** Импорт: соты складываются со своими, а не затирают их. Возвращает число прочитанных записей. */
    suspend fun importLearnedCells(input: java.io.InputStream): Int {
        val bytes = withContext(Dispatchers.IO) { input.readBytes() }
        return withContext(coreDispatcher) {
            learnedCells.merge(bytes.inputStream()).also {
                learnedDirty = true
                _learnedCellCount.value = learnedCells.matureCount
                saveLearnedCells(force = true)
            }
        }
    }

    /** Склонение по модели WMM; пересчёт при смещении больше [DECLINATION_REFRESH_M]. */
    private fun updateDeclination(p: ru.bkphenix.core.geo.GeoPoint, now: Long) {
        val last = declinationAt
        if (last != null && last.distanceTo(p) < DECLINATION_REFRESH_M) return
        declinationAt = p
        deadReckoning.declinationDeg = android.hardware.GeomagneticField(
            p.latitude.toFloat(), p.longitude.toFloat(), (p.altitude ?: 0.0).toFloat(), now,
        ).declination.toDouble()
    }

    private var declinationAt: ru.bkphenix.core.geo.GeoPoint? = null

    private fun <T> CoroutineScope.collectSafely(flow: Flow<T>, action: suspend (T) -> Unit) {
        launch {
            flow.catch { Log.w(TAG, "Источник остановлен с ошибкой", it) }.collect {
                // Ошибка обработки одного значения не роняет подписку и весь цикл (0.8.3).
                try {
                    action(it)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Ошибка обработки источника", e)
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_SMOOTH_SIGMA_M = 50.0
        const val TAG = "BkPhenix"
        const val EPOCH_MILLIS = 1_000L
        /** Перерыв между эпохами, после которого состояние сбрасывается, мс. */
        const val STALL_MILLIS = 15_000L
        /** Перерыв, после которого и подписки на источники перерегистрируются, мс. */
        const val SOURCE_RESTART_GAP_MILLIS = 30_000L
        const val WATCHDOG_TICK_MILLIS = 5_000L
        const val WATCHDOG_STALE_MILLIS = 20_000L
        /** Оценка якоря старше этого при начале записи не доказывает его актуальность, мс. */
        const val SESSION_ANCHOR_FRESH_MILLIS = 60_000L
        const val STACK_LIMIT = 2_000
        const val STATUS_STALE_MILLIS = 5_000L
        const val GPS_FRESH_MILLIS = 3_000L
        /**
         * Файл BKG дополняется каждые 15 мин, а эфемериды ГЛОНАСС действуют ±15 мин от tb:
         * при обновлении раз в 2 ч ГЛОНАСС выпадал из решения через полчаса после загрузки
         * (журнал 2026-11-04: 1625 вместо 5520 спутнико-эпох). ~0,5 МБ за загрузку.
         */
        const val RINEX_REFRESH_MILLIS = 20 * 60_000L
        const val RINEX_RETRY_MILLIS = 10 * 60_000L
        const val GNSS_TIME_UNCERTAINTY_MS = 1_000L
        const val DECLINATION_REFRESH_M = 10_000.0
        const val LEARNED_SAVE_MILLIS = 5 * 60_000L
    }
}
