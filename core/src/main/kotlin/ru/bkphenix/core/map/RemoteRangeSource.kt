package ru.bkphenix.core.map

import ru.bkphenix.core.server.NextcloudClient
import ru.bkphenix.core.server.ServerFormats

/**
 * Чтение PMTiles с сервера владельца кусками HTTP Range.
 * Адрес всегда WebDAV того же сервера, куда телефон уже вошёл паролем приложения.
 */
public class RemoteRangeSource(
    private val client: NextcloudClient,
    private val path: String,
) : RangeSource {
    init {
        require(path.startsWith("${ServerFormats.RESOURCES_DIR}/")) { "карта читается только из папки ресурсов" }
        require(!path.contains("..")) { "недопустимый путь карты" }
    }

    override fun read(offset: Long, length: Int): ByteArray {
        require(length > 0) { "пустой диапазон" }
        return client.readRange(path, offset, offset + length - 1)
    }
}
