package ru.bkphenix.core.map

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Заголовок PMTiles v3 (127 байт). Нужен для проверки файла и размера архива. */
public data class PmTilesHeader(
    val rootOffset: Long,
    val rootLength: Long,
    val metadataOffset: Long,
    val metadataLength: Long,
    val leafOffset: Long,
    val leafLength: Long,
    val tileOffset: Long,
    val tileLength: Long,
    val minZoom: Int,
    val maxZoom: Int,
) {
    public companion object {
        public const val HEADER_SIZE: Int = 127

        public fun parse(bytes: ByteArray): PmTilesHeader {
            require(bytes.size >= HEADER_SIZE) { "короткий заголовок PMTiles" }
            require(String(bytes, 0, 7, Charsets.US_ASCII) == "PMTiles" && bytes[7].toInt() == 3) {
                "это не файл PMTiles v3"
            }
            return PmTilesHeader(
                rootOffset = bytes.leLong(8),
                rootLength = bytes.leLong(16),
                metadataOffset = bytes.leLong(24),
                metadataLength = bytes.leLong(32),
                leafOffset = bytes.leLong(40),
                leafLength = bytes.leLong(48),
                tileOffset = bytes.leLong(56),
                tileLength = bytes.leLong(64),
                minZoom = bytes[100].toInt() and 0xff,
                maxZoom = bytes[101].toInt() and 0xff,
            )
        }

        public fun isValidPrefix(bytes: ByteArray): Boolean =
            bytes.size >= 8 && String(bytes, 0, 7, Charsets.US_ASCII) == "PMTiles" && bytes[7].toInt() == 3

        private fun ByteArray.leLong(off: Int): Long {
            var v = 0L
            for (i in 0..7) v = v or ((this[off + i].toLong() and 0xff) shl (8 * i))
            return v
        }
    }
}

/** Источник байтовых диапазонов архива PMTiles. */
public fun interface RangeSource {
    /** Читает [length] байт с позиции [offset]. */
    public fun read(offset: Long, length: Int): ByteArray
}

/** Чтение диапазонов из локального файла. */
public class FileRangeSource(private val file: File) : RangeSource {
    public val size: Long get() = file.length()

    override fun read(offset: Long, length: Int): ByteArray {
        require(offset >= 0 && length >= 0) { "отрицательный диапазон" }
        if (length == 0) return ByteArray(0)
        RandomAccessFile(file, "r").use { raf ->
            if (offset >= raf.length()) throw IOException("диапазон за концом файла")
            val n = minOf(length.toLong(), raf.length() - offset).toInt()
            val out = ByteArray(n)
            raf.seek(offset)
            raf.readFully(out)
            return out
        }
    }
}

/**
 * Порядок чтения карты: скачанный файл, затем кэш кусков, затем сервер владельца.
 * Сторонние тайловые серверы сюда не подключаются.
 */
public class OrderedRangeSource(
    private val downloaded: RangeSource?,
    private val cache: RangeCache?,
    private val remote: RangeSource?,
    public val archiveSize: Long,
) : RangeSource {
    override fun read(offset: Long, length: Int): ByteArray {
        downloaded?.let { return it.read(offset, length) }
        cache?.get(offset, length)?.let { return it }
        val remoteSource = remote ?: throw IOException("нет локальной карты и нет сервера")
        val bytes = remoteSource.read(offset, length)
        cache?.put(offset, bytes)
        return bytes
    }
}

/**
 * Дисковый кэш кусков PMTiles. Ключ — смещение и длина; вытеснение по суммарному размеру.
 * Кэш не заменяет скачанный файл: файл всегда читается первым.
 */
public class RangeCache(
    private val dir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    init {
        dir.mkdirs()
    }

    @Synchronized
    public fun get(offset: Long, length: Int): ByteArray? {
        val f = file(offset, length)
        if (!f.isFile || f.length() != length.toLong()) return null
        f.setLastModified(System.currentTimeMillis())
        return f.readBytes()
    }

    @Synchronized
    public fun put(offset: Long, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        dir.mkdirs()
        val f = file(offset, bytes.size)
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.writeBytes(bytes)
            tmp.delete()
        }
        evictIfNeeded()
    }

    @Synchronized
    public fun sizeBytes(): Long = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }?.sumOf { it.length() } ?: 0L

    private fun file(offset: Long, length: Int): File = File(dir, "$offset-$length.bin")

    private fun evictIfNeeded() {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= maxBytes) break
            total -= f.length()
            f.delete()
        }
    }

    public companion object {
        public const val DEFAULT_MAX_BYTES: Long = 256L shl 20
    }
}
