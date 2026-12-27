package ru.bkphenix.app.data.map

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import ru.bkphenix.core.map.EuropeanRussia
import ru.bkphenix.core.map.PmTilesHeader
import java.io.File
import java.io.IOException

sealed interface MapFileState {
    data object Missing : MapFileState
    data class Importing(val copiedBytes: Long) : MapFileState
    data class Ready(val file: File) : MapFileState
    data class Failed(val message: String) : MapFileState
}

/**
 * Офлайн-карты PMTiles: прежний одиночный файл региона, обзор европейской России
 * и подробные карты регионов. Онлайн-чтение не заменяет скачанный файл.
 */
class MapFileStore(context: Context) {
    private val app = context.applicationContext
    private val dir = File(app.filesDir, "maps")
    val file = File(dir, "region.pmtiles")
    val overviewFile = File(dir, "overview.pmtiles")
    private val _state = MutableStateFlow(currentReady())
    val state: StateFlow<MapFileState> = _state.asStateFlow()

    fun regionFile(id: String): File = File(dir, "region-$id.pmtiles")

    fun hasOverview(): Boolean = isValid(overviewFile)
    fun hasLegacy(): Boolean = isValid(file)
    fun hasRegion(id: String): Boolean = isValid(regionFile(id)) || (id == EuropeanRussia.LEGACY_REGION_ID && hasLegacy())

    fun detailFile(id: String): File? = when {
        isValid(regionFile(id)) -> regionFile(id)
        id == EuropeanRussia.LEGACY_REGION_ID && hasLegacy() -> file
        else -> null
    }

    fun anyLocalMap(): Boolean = hasOverview() || hasLegacy() || EuropeanRussia.regions.any { hasRegion(it.id) }

    suspend fun import(uri: Uri) = importInto(uri, file)

    suspend fun importOverview(uri: Uri) = importInto(uri, overviewFile)

    suspend fun importRegion(id: String, uri: Uri) = importInto(uri, regionFile(id))

    suspend fun adopt(downloaded: File) = adoptInto(downloaded, file)

    suspend fun adoptOverview(downloaded: File) = adoptInto(downloaded, overviewFile)

    suspend fun adoptRegion(id: String, downloaded: File) = adoptInto(downloaded, regionFile(id))

    fun refresh() {
        _state.value = currentReady()
    }

    private fun currentReady(): MapFileState = when {
        hasLegacy() -> MapFileState.Ready(file)
        hasOverview() -> MapFileState.Ready(overviewFile)
        else -> EuropeanRussia.regions.firstNotNullOfOrNull { detailFile(it.id) }?.let { MapFileState.Ready(it) }
            ?: MapFileState.Missing
    }

    private suspend fun importInto(uri: Uri, dest: File) = withContext(Dispatchers.IO) {
        val tmp = File(dir, "import.tmp")
        try {
            dir.mkdirs()
            _state.value = MapFileState.Importing(0)
            val input = app.contentResolver.openInputStream(uri) ?: throw IOException("файл недоступен")
            input.use { src ->
                tmp.outputStream().use { dst ->
                    val buf = ByteArray(1 shl 16)
                    var total = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        dst.write(buf, 0, n)
                        total += n
                        if (total - lastReport > REPORT_STEP) {
                            lastReport = total
                            _state.value = MapFileState.Importing(total)
                        }
                    }
                }
            }
            if (!isValid(tmp)) throw IOException("это не файл PMTiles v3")
            dest.delete()
            if (!tmp.renameTo(dest)) throw IOException("не удалось сохранить файл")
            _state.value = currentReady()
        } catch (e: IOException) {
            tmp.delete()
            _state.value = if (anyLocalMap()) currentReady() else MapFileState.Failed(e.message ?: "ошибка импорта")
        }
    }

    private suspend fun adoptInto(downloaded: File, dest: File) = withContext(Dispatchers.IO) {
        if (!isValid(downloaded)) throw IOException("это не файл PMTiles v3")
        dir.mkdirs()
        dest.delete()
        if (!downloaded.renameTo(dest)) throw IOException("не удалось сохранить файл карты")
        _state.value = currentReady()
    }

    companion object {
        private const val REPORT_STEP = 8L shl 20

        fun isValid(f: File): Boolean = f.isFile && f.length() > 127 && f.inputStream().use { s ->
            val h = ByteArray(8)
            s.read(h) == 8 && PmTilesHeader.isValidPrefix(h)
        }
    }
}
