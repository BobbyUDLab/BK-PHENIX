package ru.bkphenix.app.data.tunnels

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import ru.bkphenix.core.tunnels.TunnelLayer
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

sealed interface TunnelState {
    data object Missing : TunnelState
    data class Importing(val copiedBytes: Long) : TunnelState
    data object Loading : TunnelState
    data class Ready(val tunnels: Int, val points: Int) : TunnelState
    data class Failed(val message: String) : TunnelState
}

/**
 * Слой автомобильных тоннелей (`BK-PHENIX-tunnels-moscow.bin.gz`, OSM, ODbL). В APK и git не
 * кладётся: пользователь импортирует файл или скачивает его с сервера по манифесту, как дороги.
 */
class TunnelStore(context: Context) {
    private val app = context.applicationContext
    private val dir = File(app.filesDir, "tunnels")
    private val file = File(dir, "tunnels.bin.gz")
    private val _state = MutableStateFlow<TunnelState>(TunnelState.Missing)
    val state: StateFlow<TunnelState> = _state.asStateFlow()

    @Volatile var layer: TunnelLayer? = null
        private set

    suspend fun load() = withContext(Dispatchers.IO) {
        if (layer != null || !file.isFile) return@withContext
        _state.value = TunnelState.Loading
        _state.value = try {
            val g = read(file)
            layer = g
            TunnelState.Ready(g.tunnelCount, g.pointCount)
        } catch (e: Exception) {
            Log.w("BkPhenix", "Слой тоннелей не загружен", e)
            TunnelState.Failed(e.message ?: "файл повреждён")
        } catch (e: OutOfMemoryError) {
            TunnelState.Failed("не хватает памяти для слоя тоннелей")
        }
    }

    suspend fun import(uri: Uri) = withContext(Dispatchers.IO) {
        val tmp = File(dir, "import.tmp")
        try {
            dir.mkdirs()
            _state.value = TunnelState.Importing(0)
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
                        if (total % (4L shl 20) < n) _state.value = TunnelState.Importing(total)
                    }
                }
            }
            _state.value = TunnelState.Loading
            val g = try { read(tmp) } catch (e: IllegalArgumentException) { throw IOException("это не слой тоннелей BKTN: ${e.message}") }
            if (!tmp.renameTo(file)) throw IOException("не удалось сохранить файл")
            layer = g
            _state.value = TunnelState.Ready(g.tunnelCount, g.pointCount)
        } catch (e: IOException) {
            tmp.delete()
            _state.value = layer?.let { TunnelState.Ready(it.tunnelCount, it.pointCount) } ?: TunnelState.Failed(e.message ?: "ошибка импорта")
        }
    }

    /** Принимает скачанный с сервера и проверенный файл: проверяет формат, загружает и перемещает на место. */
    suspend fun adopt(downloaded: File) = withContext(Dispatchers.IO) {
        _state.value = TunnelState.Loading
        val g = try { read(downloaded) } catch (e: Exception) {
            _state.value = layer?.let { g0 -> TunnelState.Ready(g0.tunnelCount, g0.pointCount) } ?: TunnelState.Missing
            throw IOException("это не слой тоннелей BKTN: ${e.message}")
        }
        dir.mkdirs()
        if (!downloaded.renameTo(file)) throw IOException("не удалось сохранить файл")
        layer = g
        _state.value = TunnelState.Ready(g.tunnelCount, g.pointCount)
    }

    private fun read(f: File): TunnelLayer = GZIPInputStream(f.inputStream().buffered(1 shl 16), 1 shl 16).use { TunnelLayer.read(it.buffered(1 shl 16)) }

    companion object {
        const val SOURCE = "© участники OpenStreetMap (ODbL)"
        const val LOCAL_NAME = "tunnels.bin.gz"
    }
}
