package ru.bkphenix.app.ui.map

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.bkphenix.app.data.PhenixRepository
import ru.bkphenix.app.data.log.RawLogState
import ru.bkphenix.app.data.map.MapFileState
import ru.bkphenix.app.data.map.MapFileStore
import ru.bkphenix.app.data.map.PmTilesGateway
import ru.bkphenix.app.data.server.ServerSync
import ru.bkphenix.core.map.EuropeanRussia
import ru.bkphenix.core.map.MapRegion
import ru.bkphenix.app.data.roads.RoadGraphState
import ru.bkphenix.app.data.roads.RoadGraphStore
import ru.bkphenix.app.data.terrain.TerrainState
import ru.bkphenix.app.data.terrain.TerrainStore
import ru.bkphenix.app.data.tunnels.TunnelState
import ru.bkphenix.app.data.tunnels.TunnelStore
import ru.bkphenix.core.roads.SnapDecision
import ru.bkphenix.core.tunnels.TunnelPassage
import ru.bkphenix.core.terrain.VerticalCheck
import ru.bkphenix.core.roads.MatchResult
import ru.bkphenix.app.data.track.RecordingController
import ru.bkphenix.app.data.track.TrackRecorder
import ru.bkphenix.app.data.track.TrackRecordingState
import ru.bkphenix.app.data.track.toTrackPoint
import ru.bkphenix.app.ui.coordinate.AnchorInput
import ru.bkphenix.core.PhenixSolution
import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.track.HeldPosition
import ru.bkphenix.core.track.MotionMode
import ru.bkphenix.core.track.MotionModel
import ru.bkphenix.core.inertial.PositionFusion
import ru.bkphenix.core.track.TrackPoint
import java.io.File

/** Что показывает карта: следит за позицией или показывает трек целиком. */
enum class MapViewMode(val displayName: String) { LOCATION("Местоположение"), TRACK("Трек") }

class MapViewModel(
    private val repository: PhenixRepository,
    private val recorder: TrackRecorder,
    private val control: RecordingController,
    private val mapFiles: MapFileStore,
    private val roadGraphs: RoadGraphStore,
    private val terrainFiles: TerrainStore,
    private val tunnelFiles: TunnelStore,
    private val gateway: PmTilesGateway,
    private val serverSync: ServerSync,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    val mapFile: StateFlow<MapFileState> = mapFiles.state
    val mapFilesStore: MapFileStore get() = mapFiles
    val tilesGateway: PmTilesGateway get() = gateway
    val serverConnected: Boolean get() = serverSync.state.value.connected
    private val _selectedRegion = MutableStateFlow(EuropeanRussia.LEGACY_REGION_ID)
    val selectedRegion: StateFlow<String> = _selectedRegion.asStateFlow()
    val regions: List<MapRegion> = EuropeanRussia.regions

    fun selectRegion(id: String) { _selectedRegion.value = id }

    fun mapAvailable(): Boolean = mapFiles.anyLocalMap() || serverSync.state.value.connected
    val solution: StateFlow<PhenixSolution?> = repository.solution
    val recording: StateFlow<TrackRecordingState> = recorder.state
    val roadGraph: StateFlow<RoadGraphState> = roadGraphs.state
    val roadMatch: StateFlow<MatchResult?> = repository.roadMatch
    val terrain: StateFlow<TerrainState> = terrainFiles.state
    val vertical: StateFlow<VerticalCheck?> = repository.verticalCheck
    val tunnelLayer: StateFlow<TunnelState> = tunnelFiles.state
    val tunnelPassage: StateFlow<TunnelPassage?> = repository.tunnelPassage
    val snapDecision: StateFlow<SnapDecision?> = repository.snapDecision
    val snappedTrack: StateFlow<List<TrackPoint>> = repository.snappedTrack
    val modeSuggestion = repository.modeSuggestion
    val navigationAllowed = repository.navigationAllowed

    private val motion = MotionModel(MotionMode.CAR).also { repository.motionMode = it.mode }
    private val _motionMode = MutableStateFlow(motion.mode)
    val motionMode: StateFlow<MotionMode> = _motionMode.asStateFlow()
    /** Карта всегда севером вверх (по умолчанию) или поворачивается по курсу в «Авто». */
    private val _northUp = MutableStateFlow(true)
    val northUp: StateFlow<Boolean> = _northUp.asStateFlow()

    fun setNorthUp(value: Boolean) {
        _northUp.value = value
    }

    /** Курс верха телефона по компасу для режима «По курсу», 4 раза в секунду. */
    private val _heading = MutableStateFlow<Double?>(null)
    val heading: StateFlow<Double?> = _heading.asStateFlow()
    val logState: StateFlow<RawLogState> = repository.logState

    /** Круги источников на карте (по умолчанию скрыты — меньше мельтешения при движении). */
    private val _showSources = MutableStateFlow(false)
    val showSources: StateFlow<Boolean> = _showSources.asStateFlow()
    fun toggleSources() { _showSources.value = !_showSources.value }

    private val _viewMode = MutableStateFlow(MapViewMode.LOCATION)
    val viewMode: StateFlow<MapViewMode> = _viewMode.asStateFlow()

    /** Позиция для карты: свежая или удержанная по скорости. Пересчитывается раз в секунду. */
    private val _held = MutableStateFlow<HeldPosition?>(null)
    val held: StateFlow<HeldPosition?> = _held.asStateFlow()

    /** Трек: текущий записываемый, иначе последний сохранённый. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val track: StateFlow<List<TrackPoint>> = recorder.state
        .flatMapLatest { s -> s.trackId?.let(recorder::points) ?: recorder.latestPoints() }
        .map { list -> list.map { it.toTrackPoint() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            var lastTime = 0L
            repository.solution.collect { s ->
                val p = s?.point ?: return@collect
                val t = clock()
                if (t != lastTime) motion.update(TrackPoint(t, p, s.accuracyM))
                lastTime = t
                _held.value = current()
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(1_000)
                _held.value = current()
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(250)
                _heading.value = repository.compassHeadingDeg()
            }
        }
    }

    private fun current() = PositionFusion.choose(
        motion.position(clock()),
        repository.deadReckoningEstimate().takeIf { repository.navigationAllowed.value },
    )

    fun setMotionMode(mode: MotionMode) {
        motion.mode = mode
        repository.motionMode = mode
        _motionMode.value = mode
    }

    fun setViewMode(mode: MapViewMode) {
        _viewMode.value = mode
    }

    fun setAnchor(point: GeoPoint) = repository.setAnchor(point, AnchorInput.DEFAULT_ACCURACY_M)

    fun clearAnchor() = repository.clearAnchor()
    fun confirmAnchorSuggestion() = repository.confirmAnchorSuggestion()
    fun dismissAnchorSuggestion() = repository.dismissAnchorSuggestion()
    fun confirmStartPoint() = repository.confirmStartPoint()
    fun acceptModeSuggestion() = repository.acceptModeSuggestion()
    fun dismissModeSuggestion() = repository.dismissModeSuggestion()

    /** Трек и полный журнал — одной кнопкой. */
    fun toggleTrack() = control.toggle()

    fun importTerrain(uri: Uri) {
        viewModelScope.launch { terrainFiles.import(uri) }
    }

    fun importRoads(uri: Uri) {
        viewModelScope.launch { roadGraphs.import(uri) }
    }

    fun importTunnels(uri: Uri) {
        viewModelScope.launch { tunnelFiles.import(uri) }
    }

    suspend fun exportSnappedGpx(): File? = recorder.exportSnappedGpx(snappedTrack.value)

    fun importMap(uri: Uri) {
        viewModelScope.launch { mapFiles.import(uri) }
    }

    fun importOverview(uri: Uri) {
        viewModelScope.launch { mapFiles.importOverview(uri) }
    }

    fun importRegionMap(uri: Uri) {
        viewModelScope.launch { mapFiles.importRegion(_selectedRegion.value, uri) }
    }
}
