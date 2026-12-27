package ru.bkphenix.core.tunnels

import ru.bkphenix.core.geo.GeoPoint
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Ближайший автомобильный тоннель: расстояние до оси, точка на оси и курс оси. */
public data class TunnelHit(
    val tunnel: Int,
    val distanceM: Double,
    val point: GeoPoint,
    /** Курс оси тоннеля в точке проекции, градусы [0; 360); направление — от начала полилинии. */
    val bearingDeg: Double,
)

/**
 * Слой автомобильных тоннелей (формат BKTN, см. tools/tunnels/build_tunnels.py).
 * Только проезжие тоннели: без пешеходных, метро и МЦК. Координаты — микроградусы WGS-84.
 */
public class TunnelLayer(
    private val lats: Array<IntArray>,
    private val lons: Array<IntArray>,
) {
    public val tunnelCount: Int get() = lats.size
    public val pointCount: Int get() = lats.sumOf { it.size }

    private val mPerLat = 111_320.0
    private val meanLat = firstLat()
    private val mPerLon = 111_320.0 * cos(meanLat * PI / 180)
    private val cellLat = CELL_M / mPerLat
    private val cellLon = CELL_M / mPerLon

    private val row0: Long
    private val col0: Long
    private val cols: Long
    private val cellIds: IntArray
    private val cellStart: IntArray
    /** Пары (тоннель, отрезок), упакованные подряд. */
    private val cellRefs: IntArray

    init {
        require(lats.size == lons.size)
        for (t in lats.indices) require(lats[t].size == lons[t].size && lats[t].size >= 2)
        var rMin = Long.MAX_VALUE
        var rMax = Long.MIN_VALUE
        var cMin = Long.MAX_VALUE
        var cMax = Long.MIN_VALUE
        for (t in lats.indices) {
            for (i in lats[t].indices) {
                val r = row(lats[t][i] / 1e6)
                val c = col(lons[t][i] / 1e6)
                if (r < rMin) rMin = r
                if (r > rMax) rMax = r
                if (c < cMin) cMin = c
                if (c > cMax) cMax = c
            }
        }
        row0 = if (pointCount == 0) 0 else rMin
        col0 = if (pointCount == 0) 0 else cMin
        cols = if (pointCount == 0) 1 else cMax - cMin + 1

        val cellsOf = ArrayList<Int>()
        val tunnelsOf = ArrayList<Int>()
        val segsOf = ArrayList<Int>()
        for (t in lats.indices) {
            val la = lats[t]
            val lo = lons[t]
            for (s in 0 until la.size - 1) {
                val la1 = la[s] / 1e6
                val lo1 = lo[s] / 1e6
                val la2 = la[s + 1] / 1e6
                val lo2 = lo[s + 1] / 1e6
                for (r in row(min(la1, la2))..row(max(la1, la2))) {
                    for (c in col(min(lo1, lo2))..col(max(lo1, lo2))) {
                        cellsOf.add(cellId(r, c))
                        tunnelsOf.add(t)
                        segsOf.add(s)
                    }
                }
            }
        }
        val n = cellsOf.size
        val order = (0 until n).sortedWith(compareBy<Int> { cellsOf[it] }.thenBy { tunnelsOf[it] }.thenBy { segsOf[it] })
        var cells = 0
        for (i in 0 until n) if (i == 0 || cellsOf[order[i]] != cellsOf[order[i - 1]]) cells++
        cellIds = IntArray(cells)
        cellStart = IntArray(cells + 1)
        cellRefs = IntArray(n * 2)
        var k = 0
        var idx = 0
        for (i in 0 until n) {
            val src = order[i]
            if (i == 0 || cellsOf[src] != cellsOf[order[i - 1]]) {
                cellIds[k] = cellsOf[src]
                cellStart[k] = idx
                k++
            }
            cellRefs[idx++] = tunnelsOf[src]
            cellRefs[idx++] = segsOf[src]
        }
        cellStart[cells] = idx
    }

    private fun firstLat(): Double {
        for (t in lats.indices) if (lats[t].isNotEmpty()) return lats[t][0] / 1e6
        return 55.0
    }

    private fun row(latDeg: Double) = floor(latDeg / cellLat).toLong()
    private fun col(lonDeg: Double) = floor(lonDeg / cellLon).toLong()
    private fun cellId(r: Long, c: Long): Int = ((r - row0) * cols + (c - col0)).toInt()
    private fun x(lonMicro: Int) = lonMicro / 1e6 * mPerLon
    private fun y(latMicro: Int) = latMicro / 1e6 * mPerLat

    /** Ближайший тоннель в пределах [maxM] или null. */
    public fun nearest(p: GeoPoint, maxM: Double): TunnelHit? {
        if (tunnelCount == 0) return null
        val px = p.longitude * mPerLon
        val py = p.latitude * mPerLat
        val r0 = max(row(p.latitude - maxM / mPerLat), row0)
        val r1 = row(p.latitude + maxM / mPerLat)
        val c0 = max(col(p.longitude - maxM / mPerLon), col0)
        val c1 = min(col(p.longitude + maxM / mPerLon), col0 + cols - 1)
        var best: TunnelHit? = null
        val seen = HashSet<Long>()
        for (r in r0..r1) for (c in c0..c1) {
            val i = cellIds.binarySearch(cellId(r, c))
            if (i < 0) continue
            var k = cellStart[i]
            while (k < cellStart[i + 1]) {
                val t = cellRefs[k]
                val s = cellRefs[k + 1]
                k += 2
                val key = (t.toLong() shl 32) or (s.toLong() and 0xFFFFFFFFL)
                if (!seen.add(key)) continue
                val ax = x(lons[t][s])
                val ay = y(lats[t][s])
                val bx = x(lons[t][s + 1])
                val by = y(lats[t][s + 1])
                val dx = bx - ax
                val dy = by - ay
                val l2 = dx * dx + dy * dy
                val frac = if (l2 == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0.0, 1.0)
                val qx = ax + frac * dx
                val qy = ay + frac * dy
                val d = hypot(px - qx, py - qy)
                if (d <= maxM && (best == null || d < best.distanceM)) {
                    val bearing = (Math.toDegrees(atan2(dx, dy)) + 360.0) % 360.0
                    best = TunnelHit(t, d, GeoPoint(qy / mPerLat, qx / mPerLon), bearing)
                }
            }
        }
        return best
    }

    public companion object {
        public const val CELL_M: Double = 250.0
        public const val MAGIC: String = "BKTN"
        public const val VERSION: Int = 1

        public fun read(input: InputStream): TunnelLayer {
            val data = DataInputStream(input.buffered(1 shl 16))
            val magic = ByteArray(4).also { data.readFully(it) }
            require(String(magic, Charsets.US_ASCII) == MAGIC) { "Не слой тоннелей BKTN" }
            val version = data.readInt()
            require(version == VERSION) { "Неизвестная версия слоя тоннелей: $version" }
            val n = data.readInt()
            require(n >= 0) { "Повреждённый слой тоннелей" }
            val lats = Array(n) { IntArray(0) }
            val lons = Array(n) { IntArray(0) }
            for (t in 0 until n) {
                val m = data.readInt()
                require(m >= 2) { "Тоннель $t короче двух точек" }
                val la = IntArray(m)
                val lo = IntArray(m)
                for (i in 0 until m) {
                    la[i] = data.readInt()
                    lo[i] = data.readInt()
                }
                lats[t] = la
                lons[t] = lo
            }
            return TunnelLayer(lats, lons)
        }

        /** Запись слоя (для тестов и сборщика). Координаты — градусы. */
        public fun write(output: OutputStream, tunnels: List<List<GeoPoint>>) {
            val data = DataOutputStream(output.buffered(1 shl 16))
            data.write(MAGIC.toByteArray(Charsets.US_ASCII))
            data.writeInt(VERSION)
            data.writeInt(tunnels.size)
            for (line in tunnels) {
                require(line.size >= 2) { "Тоннель короче двух точек" }
                data.writeInt(line.size)
                for (p in line) {
                    data.writeInt(Math.round(p.latitude * 1e6).toInt())
                    data.writeInt(Math.round(p.longitude * 1e6).toInt())
                }
            }
            data.flush()
        }
    }
}
