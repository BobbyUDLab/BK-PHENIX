package ru.bkphenix.core.map

import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Оценка размеров региональных данных по сетке сборщиков репозитория.
 * Рельеф: шаг 3″ × 4,5″, 2 байта на ячейку, gzip обычно около половины сырого объёма
 * (для Москвы и области файл 20 МБ при рамке 54,2–57,0 / 35,1–40,3).
 * Дорожный граф масштабируется от известного файла Москвы (25 МБ, 2,16 млн узлов).
 */
public object MapSizeEstimate {
    public const val DEM_DLAT: Double = 1.0 / 1200.0
    public const val DEM_DLON: Double = 1.0 / 800.0
    public const val MOSCOW_DEM_GZIP_BYTES: Long = 20L shl 20
    public const val MOSCOW_ROADS_GZIP_BYTES: Long = 25L shl 20
    public val MOSCOW_DEM_BBOX: MapBbox = MapBbox(54.2, 35.1, 57.0, 40.3)
    public val MOSCOW_ROADS_BBOX: MapBbox = MapBbox(55.20, 36.80, 56.25, 38.50)

    public data class DemEstimate(val rows: Int, val cols: Int, val rawBytes: Long, val gzipBytes: Long)

    public fun dem(bbox: MapBbox): DemEstimate {
        val rows = ceil((bbox.north - bbox.south) / DEM_DLAT).toInt() + 1
        val cols = ceil((bbox.east - bbox.west) / DEM_DLON).toInt() + 1
        val raw = rows.toLong() * cols.toLong() * 2L
        val moscow = demRaw(MOSCOW_DEM_BBOX)
        val gzip = (MOSCOW_DEM_GZIP_BYTES.toDouble() * raw / moscow).toLong().coerceAtLeast(1L)
        return DemEstimate(rows, cols, raw, gzip)
    }

    public fun roadsGzipBytes(bbox: MapBbox): Long {
        val scale = bbox.areaDeg2 / MOSCOW_ROADS_BBOX.areaDeg2
        return (MOSCOW_ROADS_GZIP_BYTES * scale).toLong().coerceAtLeast(1L)
    }

    public fun formatMb(bytes: Long): String = "${(bytes / (1L shl 20).toDouble()).roundToInt()} МБ"

    private fun demRaw(bbox: MapBbox): Long {
        val rows = ceil((bbox.north - bbox.south) / DEM_DLAT).toInt() + 1
        val cols = ceil((bbox.east - bbox.west) / DEM_DLON).toInt() + 1
        return rows.toLong() * cols.toLong() * 2L
    }
}
