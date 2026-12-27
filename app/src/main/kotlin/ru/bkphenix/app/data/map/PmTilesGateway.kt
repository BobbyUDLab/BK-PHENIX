package ru.bkphenix.app.data.map

import android.util.Log
import ru.bkphenix.core.map.FileRangeSource
import ru.bkphenix.core.map.OrderedRangeSource
import ru.bkphenix.core.map.RangeCache
import ru.bkphenix.core.map.RangeSource
import ru.bkphenix.core.map.RemoteRangeSource
import ru.bkphenix.core.server.NextcloudClient
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Локальный HTTP-шлюз для MapLibre: архив PMTiles читается кусками.
 * Порядок: скачанный файл, кэш, сервер владельца. Другие хосты не обслуживаются.
 */
class PmTilesGateway(
    cacheDir: File,
    private val maps: MapFileStore,
    private val clientProvider: () -> NextcloudClient?,
    private val remoteName: (archive: String) -> String?,
) {
    private val cacheRoot = File(cacheDir, "pmtiles-cache")
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    @Volatile var port: Int = 0
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        server = socket
        port = socket.localPort
        pool.execute {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                pool.execute { handle(client) }
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        pool.shutdownNow()
    }

    fun url(archive: String): String = "http://127.0.0.1:$port/$archive"

    private fun handle(socket: Socket) {
        socket.soTimeout = 30_000
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
            val request = reader.readLine() ?: return
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val parts = request.split(' ')
            if (parts.size < 2) {
                write(socket, 400, "text/plain", "bad request".toByteArray())
                return
            }
            val method = parts[0]
            val path = parts[1].substringBefore('?').trimStart('/')
            if (path.contains("..") || path.contains('/') || !path.endsWith(".pmtiles")) {
                write(socket, 404, "text/plain", "not found".toByteArray())
                return
            }
            val source = sourceFor(path.removeSuffix(".pmtiles"))
            if (source == null) {
                write(socket, 404, "text/plain", "no archive".toByteArray())
                return
            }
            val size = source.archiveSize
            if (method == "HEAD") {
                writeHead(socket, size)
                return
            }
            if (method != "GET") {
                write(socket, 405, "text/plain", "method".toByteArray())
                return
            }
            val range = headers["range"]
            val (start, end) = parseRange(range, size)
            val bytes = source.read(start, (end - start + 1).toInt())
            if (range != null) writePartial(socket, start, start + bytes.size - 1, size, bytes)
            else write(socket, 200, "application/vnd.pmtiles", bytes, size)
        } catch (e: Exception) {
            Log.w("BkPhenix", "шлюз PMTiles", e)
            runCatching { write(socket, 502, "text/plain", "range error".toByteArray()) }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun sourceFor(archive: String): Archive? {
        val downloaded = localFile(archive)?.takeIf { MapFileStore.isValid(it) }?.let { FileRangeSource(it) }
        val remotePath = remoteName(archive)
        val client = clientProvider()
        val remote = if (remotePath != null && client != null) RemoteRangeSource(client, remotePath) else null
        if (downloaded == null && remote == null) return null
        val size = downloaded?.size ?: client?.size(remotePath!!) ?: return null
        val cache = RangeCache(File(cacheRoot, archive))
        return Archive(OrderedRangeSource(downloaded, cache, remote, size), size)
    }

    private fun localFile(archive: String): File? = when {
        archive == "overview" -> maps.overviewFile
        archive == "legacy" -> maps.file
        archive.startsWith("region-") -> maps.regionFile(archive.removePrefix("region-"))
        else -> null
    }

    private class Archive(private val source: RangeSource, val archiveSize: Long) {
        fun read(offset: Long, length: Int): ByteArray = source.read(offset, length)
    }

    companion object {
        internal fun parseRange(header: String?, size: Long): Pair<Long, Long> {
            if (header == null || !header.startsWith("bytes=")) return 0L to (size - 1).coerceAtLeast(0)
            val spec = header.removePrefix("bytes=")
            val start = spec.substringBefore("-").toLongOrNull() ?: 0L
            val end = spec.substringAfter("-").toLongOrNull() ?: (size - 1)
            val s = start.coerceIn(0, (size - 1).coerceAtLeast(0))
            val e = end.coerceIn(s, (size - 1).coerceAtLeast(0))
            return s to e
        }

        private fun writeHead(socket: Socket, size: Long) {
            val h = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nContent-Length: $size\r\nContent-Type: application/vnd.pmtiles\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(h.toByteArray(Charsets.US_ASCII))
        }

        private fun writePartial(socket: Socket, start: Long, end: Long, size: Long, body: ByteArray) {
            val h = "HTTP/1.1 206 Partial Content\r\nAccept-Ranges: bytes\r\nContent-Range: bytes $start-$end/$size\r\nContent-Length: ${body.size}\r\nContent-Type: application/vnd.pmtiles\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().use { out ->
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.write(body)
            }
        }

        private fun write(socket: Socket, code: Int, type: String, body: ByteArray, size: Long = body.size.toLong()) {
            val reason = if (code == 200) "OK" else "ERR"
            val h = "HTTP/1.1 $code $reason\r\nAccept-Ranges: bytes\r\nContent-Length: ${if (code == 200) size else body.size}\r\nContent-Type: $type\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().use { out ->
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.write(body)
            }
        }
    }
}
