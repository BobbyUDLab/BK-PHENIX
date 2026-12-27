package ru.bkphenix.app

import android.content.Context
import android.os.Build
import android.os.PowerManager
import ru.bkphenix.app.data.PhenixRepository
import ru.bkphenix.app.data.cells.AssetCellTowerDatabase
import ru.bkphenix.app.data.map.MapFileStore
import ru.bkphenix.app.data.map.PmTilesGateway
import ru.bkphenix.app.data.log.GnssLoggerFormat
import ru.bkphenix.app.data.log.RawLogRecorder
import ru.bkphenix.app.data.source.BleDataSource
import ru.bkphenix.app.data.source.CellDataSource
import ru.bkphenix.app.data.source.GnssDataSource
import ru.bkphenix.app.data.source.LocationDataSource
import ru.bkphenix.app.data.source.NetworkTimeDataSource
import ru.bkphenix.app.data.source.RinexEphemerisSource
import ru.bkphenix.app.data.source.SensorDataSource
import ru.bkphenix.app.data.source.WifiDataSource
import ru.bkphenix.app.data.track.TrackDatabase
import ru.bkphenix.app.data.track.RecordingController
import ru.bkphenix.app.data.track.TrackRecorder
import ru.bkphenix.app.ui.theme.ThemePreferences
import ru.bkphenix.app.data.roads.RoadGraphStore
import ru.bkphenix.app.data.terrain.TerrainStore
import ru.bkphenix.app.data.tunnels.TunnelStore
import ru.bkphenix.app.data.server.ServerSync
import java.io.File

/** Ручное внедрение зависимостей: один репозиторий на процесс. */
class AppContainer(context: Context) {
    private val app = context.applicationContext
    private val gnssProfiles = ru.bkphenix.core.gnss.DeviceGnssProfileSelector()

    val repository: PhenixRepository by lazy {
        PhenixRepository(
            location = LocationDataSource(app, gnssProfiles),
            gnss = GnssDataSource(app, gnssProfiles),
            cells = CellDataSource(app),
            wifi = WifiDataSource(app),
            ble = BleDataSource(app),
            sensors = SensorDataSource(app),
            networkTimeSource = NetworkTimeDataSource(app),
            rinex = RinexEphemerisSource(File(app.filesDir, "ephemeris")),
            cellTowers = AssetCellTowerDatabase(app),
            learnedCellsFile = File(app.filesDir, "cells/learned.bklc"),
            roads = roadGraphs,
            terrain = terrainFiles,
            tunnels = tunnelFiles,
            gnssProfiles = gnssProfiles,
            logRecorder = RawLogRecorder(File(app.filesDir, "logs")) {
                GnssLoggerFormat.header(
                    appVersion = BuildConfig.VERSION_NAME,
                    manufacturer = Build.MANUFACTURER,
                    model = Build.MODEL,
                    platform = Build.VERSION.RELEASE,
                )
            },
        ).also { it.powerInfo = ::powerInfo }
    }

    /** Состояние питания для записей журнала о перерывах в обработке (0.8.3). */
    private fun powerInfo(): Map<String, Any?> {
        val pm = app.getSystemService(PowerManager::class.java) ?: return emptyMap()
        return mapOf(
            "interactive" to pm.isInteractive,
            "deviceIdle" to pm.isDeviceIdleMode,
            "powerSave" to pm.isPowerSaveMode,
            "ignoringBatteryOptimizations" to pm.isIgnoringBatteryOptimizations(app.packageName),
        )
    }

    val trackRecorder: TrackRecorder by lazy {
        TrackRecorder(TrackDatabase.create(app).tracks(), repository.solution, File(app.filesDir, "gpx"))
    }

    val recording: RecordingController by lazy {
        RecordingController(trackRecorder, repository) { trackId, logs -> serverSync.onRecordingFinished(trackId, logs) }
    }

    val serverSync: ServerSync by lazy {
        ServerSync(app, repository, trackRecorder, mapFiles, roadGraphs, terrainFiles, tunnelFiles)
    }

    val mapFiles: MapFileStore by lazy { MapFileStore(app) }

    val mapGateway: PmTilesGateway by lazy {
        PmTilesGateway(File(app.cacheDir, "maps"), mapFiles, { serverSync.client() }, { serverSync.remoteMapName(it) }).also { it.start() }
    }

    val roadGraphs: RoadGraphStore by lazy { RoadGraphStore(app) }

    val terrainFiles: TerrainStore by lazy { TerrainStore(app) }

    val tunnelFiles: TunnelStore by lazy { TunnelStore(app) }

    val themePreferences: ThemePreferences by lazy { ThemePreferences(app) }
}
