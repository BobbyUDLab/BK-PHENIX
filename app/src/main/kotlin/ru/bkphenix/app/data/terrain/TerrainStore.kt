package ru.bkphenix.app.data.terrain

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import ru.bkphenix.core.terrain.TerrainModel
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

sealed interface TerrainState {
    data object Missing : TerrainState
    data class Importing(val copiedBytes: Long) : TerrainState
    data object Loading : TerrainState
    data class Ready(val rows: Int, val cols: Int) : TerrainState
    data class Failed(val message: String) : TerrainState
}

/**
 * Рельеф и геоид для проверки высоты (`BK-PHENIX-dem-moscow.bin.gz`: Copernicus DEM GLO-90 и EGM2008).
 * В APK и git не кладётся: импортируется пользователем, как карта, и загружается в фоне при старте.
 */
class TerrainStore(context: Context) {
    private val app = context.applicationContext
    private val dir = File(app.filesDir, "terrain")
    private val file = File(dir, "dem.bin.gz")
    private val _state = MutableStateFlow<TerrainState>(TerrainState.Missing)
    val state: StateFlow<TerrainState> = _state.asStateFlow()

    @Volatile var model: TerrainModel? = null
        private set
    @Volatile var loadedRegion: String? = null
        private set

    fun regionFile(id: String): File = File(dir, "dem-$id.bin.gz")
    fun hasRegion(id: String): Boolean = regionFile(id).isFile || (id == "moscow" && file.isFile)

    suspend fun load() = loadFile(if (file.isFile) file else null, null)

    /** Грузит рельеф региона текущей точки; прежняя сетка выгружается. */
    suspend fun loadRegion(id: String) {
        val regional = regionFile(id)
        val target = when {
            regional.isFile -> regional
            id == "moscow" && file.isFile -> file
            else -> null
        }
        if (loadedRegion == id && model != null) return
        loadFile(target, id)
    }

    private suspend fun loadFile(target: File?, region: String?) = withContext(Dispatchers.IO) {
        if (target == null || !target.isFile) {
            if (region != null && loadedRegion != region) {
                model = null
                loadedRegion = region
                _state.value = TerrainState.Missing
            }
            return@withContext
        }
        if (model != null && loadedRegion == region && region != null) return@withContext
        _state.value = TerrainState.Loading
        _state.value = try {
            val g = read(target)
            model = g
            loadedRegion = region
            TerrainState.Ready(g.rows, g.cols)
        } catch (e: Exception) {
            Log.w("BkPhenix", "Рельеф не загружен", e)
            model = null
            TerrainState.Failed(e.message ?: "файл повреждён")
        } catch (e: OutOfMemoryError) {
            model = null
            TerrainState.Failed("не хватает памяти для рельефа")
        }
    }

    suspend fun import(uri: Uri) = withContext(Dispatchers.IO) {
        val tmp = File(dir, "import.tmp")
        try {
            dir.mkdirs()
            _state.value = TerrainState.Importing(0)
            val input = app.contentResolver.openInputStream(uri) ?: throw IOException("файл недоступен")
            input.use { src ->
                tmp.outputStream().use { dst ->
                    val buf = ByteArray(1 shl 16)
                    var total = 0L
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        dst.write(buf, 0, n)
                        total += n
                        if (total % (4L shl 20) < n) _state.value = TerrainState.Importing(total)
                    }
                }
            }
            _state.value = TerrainState.Loading
            val g = try { read(tmp) } catch (e: IllegalArgumentException) { throw IOException("это не файл рельефа BKDM: ${e.message}") }
            if (!tmp.renameTo(file)) throw IOException("не удалось сохранить файл")
            model = g
            _state.value = TerrainState.Ready(g.rows, g.cols)
        } catch (e: IOException) {
            tmp.delete()
            _state.value = model?.let { TerrainState.Ready(it.rows, it.cols) } ?: TerrainState.Failed(e.message ?: "ошибка импорта")
        }
    }

    suspend fun adoptRegion(id: String, downloaded: File) = withContext(Dispatchers.IO) {
        _state.value = TerrainState.Loading
        val g = try { read(downloaded) } catch (e: Exception) {
            throw IOException("это не файл рельефа BKDM: ${e.message}")
        }
        dir.mkdirs()
        val dest = regionFile(id)
        dest.delete()
        if (!downloaded.renameTo(dest)) throw IOException("не удалось сохранить файл")
        model = g
        loadedRegion = id
        _state.value = TerrainState.Ready(g.rows, g.cols)
    }

    /** Принимает скачанный с сервера и проверенный файл: проверяет формат, загружает и перемещает на место. */
    suspend fun adopt(downloaded: File) = withContext(Dispatchers.IO) {
        _state.value = TerrainState.Loading
        val g = try { read(downloaded) } catch (e: Exception) {
            _state.value = model?.let { g0 -> TerrainState.Ready(g0.rows, g0.cols) } ?: TerrainState.Missing
            throw IOException("это не файл рельефа BKDM: ${e.message}")
        }
        dir.mkdirs()
        if (!downloaded.renameTo(file)) throw IOException("не удалось сохранить файл")
        model = g
        _state.value = TerrainState.Ready(g.rows, g.cols)
    }

    private fun read(f: File): TerrainModel = GZIPInputStream(f.inputStream().buffered(1 shl 16), 1 shl 16).use { TerrainModel.read(it.buffered(1 shl 16)) }

    companion object {
        const val SOURCE = "Copernicus DEM GLO-90 © DLR, Airbus (ЕС, ESA) · геоид EGM2008"
    }
}
