package org.orthowalk

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor

/** Tiled, deflate-compressed RGBA GeoTIFF in EPSG:3857. */
class GeoTiffWriter(
    file: File,
    private val width: Int,
    private val height: Int,
    private val west: Double,
    private val north: Double,
    private val pixelSize: Double,
) : AutoCloseable {
    private val cols = (width + TILE - 1) / TILE
    private val rows = (height + TILE - 1) / TILE
    private val out = RandomAccessFile(file, "rw").apply { setLength(0) }
    private val offsets = LongArray(cols * rows)
    private val sizes = IntArray(cols * rows)
    private val buf = ByteArray(TILE * TILE * 4 + 1024)
    private val emptyOffset: Long
    private val emptySize: Int

    init {
        out.write(ByteArray(8))
        emptyOffset = out.filePointer
        emptySize = append(ByteArray(TILE * TILE * 4))
    }

    fun writeTile(col: Int, row: Int, rgba: ByteArray) {
        val i = row * cols + col
        offsets[i] = out.filePointer
        sizes[i] = append(rgba)
    }

    private fun append(data: ByteArray): Int {
        val d = Deflater(6)
        try {
            d.setInput(data)
            d.finish()
            var total = 0
            while (!d.finished()) {
                val n = d.deflate(buf)
                out.write(buf, 0, n)
                total += n
            }
            return total
        } finally {
            d.end()
        }
    }

    override fun close() = out.use {
        // Empty tiles all share one blob, which readers without sparse-TIFF support can handle.
        for (i in offsets.indices) if (sizes[i] == 0) { offsets[i] = emptyOffset; sizes[i] = emptySize }
        if (out.filePointer % 2 == 1L) out.write(0)

        val entries = ArrayList<Triple<Int, Int, ByteArray>>() // tag, type, little-endian payload
        fun shorts(tag: Int, vararg v: Int) = entries.add(Triple(tag, 3, bytes(v.size * 2) { b -> v.forEach { b.putShort(it.toShort()) } }))
        fun ints(tag: Int, v: IntArray) = entries.add(Triple(tag, 4, bytes(v.size * 4) { b -> v.forEach { b.putInt(it) } }))
        fun doubles(tag: Int, vararg v: Double) = entries.add(Triple(tag, 12, bytes(v.size * 8) { b -> v.forEach { b.putDouble(it) } }))
        ints(256, intArrayOf(width))
        ints(257, intArrayOf(height))
        shorts(258, 8, 8, 8, 8)
        shorts(259, 8) // Adobe deflate
        shorts(262, 2) // RGB
        shorts(277, 4)
        shorts(284, 1)
        shorts(322, TILE)
        shorts(323, TILE)
        ints(324, IntArray(offsets.size) { offsets[it].toInt() })
        ints(325, sizes)
        shorts(338, 2) // unassociated alpha
        doubles(33550, pixelSize, pixelSize, 0.0)
        doubles(33922, 0.0, 0.0, 0.0, west, north, 0.0)
        shorts(34735, 1, 1, 0, 3, 1024, 0, 1, 1, 1025, 0, 1, 1, 3072, 0, 1, 3857)

        val typeSize = mapOf(3 to 2, 4 to 4, 12 to 8)
        val ifd = out.filePointer
        check(ifd < 0xFFFFFFFFL) { "Mosaic too large for a TIFF" }
        var extra = ifd + 2 + entries.size * 12 + 4
        val extras = ArrayList<ByteArray>()
        out.write(bytes(2 + entries.size * 12 + 4) { b ->
            b.putShort(entries.size.toShort())
            for ((tag, type, data) in entries) {
                b.putShort(tag.toShort()).putShort(type.toShort()).putInt(data.size / typeSize.getValue(type))
                if (data.size <= 4) {
                    b.put(data.copyOf(4))
                } else {
                    b.putInt(extra.toInt())
                    extra += data.size
                    extras.add(data)
                }
            }
            b.putInt(0)
        })
        extras.forEach(out::write)
        out.seek(0)
        out.write(bytes(8) { b -> b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(ifd.toInt()) })
    }

    private fun bytes(n: Int, fill: (ByteBuffer) -> Unit) =
        ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).also(fill).array()

    companion object { const val TILE = 256 }
}

/** Resamples the AR-aligned mosaic tiles into a north-up web-mercator GeoTIFF. */
object GeoTiffExporter {
    /** [load] returns [TileKey.PX]² RGBA pixels (alpha 0 = no data), row 0 at the tile's minimum z. */
    fun export(keys: Set<TileKey>, load: (TileKey) -> ByteArray?, align: Alignment, file: File, progress: (Int) -> Unit = {}) {
        require(keys.isNotEmpty()) { "Nothing captured" }
        val size = TileKey.METERS.toDouble()
        var west = Double.MAX_VALUE; var east = -Double.MAX_VALUE
        var south = Double.MAX_VALUE; var north = -Double.MAX_VALUE
        for (k in keys) for (cx in 0..1) for (cz in 0..1) {
            val x = (k.i + cx) * size; val z = (k.j + cz) * size
            val mx = Mercator.x(align.lon(x, z)); val my = Mercator.y(align.lat(x, z))
            west = minOf(west, mx); east = maxOf(east, mx)
            south = minOf(south, my); north = maxOf(north, my)
        }
        val res = TileKey.METERS / TileKey.PX / cos(Math.toRadians(align.frame.lat0))
        val w = ceil((east - west) / res).toInt()
        val h = ceil((north - south) / res).toInt()
        val t = GeoTiffWriter.TILE
        val cache = object : LinkedHashMap<TileKey, ByteArray?>(32, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<TileKey, ByteArray?>) = size > 32
        }
        fun tile(k: TileKey): ByteArray? {
            if (k !in keys) return null
            if (!cache.containsKey(k)) cache[k] = load(k)
            return cache[k]
        }

        GeoTiffWriter(file, w, h, west, north, res).use { out ->
            val rows = (h + t - 1) / t
            val eastings = DoubleArray(t)
            val rgba = ByteArray(t * t * 4)
            val acc = FloatArray(4)
            for (row in 0 until rows) {
                for (col in 0 until (w + t - 1) / t) {
                    for (px in 0 until t) eastings[px] = align.frame.east(Mercator.lon(west + (col * t + px + 0.5) * res))
                    val nTop = align.frame.north(Mercator.lat(north - row * t * res))
                    val nBottom = align.frame.north(Mercator.lat(north - (row + 1) * t * res))
                    if (!touches(keys, align, eastings[0], eastings[t - 1], nBottom, nTop)) continue
                    rgba.fill(0)
                    var any = false
                    for (py in 0 until t) {
                        val n = align.frame.north(Mercator.lat(north - (row * t + py + 0.5) * res))
                        for (px in 0 until t) {
                            val u = align.arX(eastings[px], n) / size * TileKey.PX - 0.5
                            val v = align.arZ(eastings[px], n) / size * TileKey.PX - 0.5
                            if (sample(::tile, u, v, acc)) {
                                val o = (py * t + px) * 4
                                for (ch in 0..2) rgba[o + ch] = (acc[ch] / acc[3] + 0.5f).toInt().coerceAtMost(255).toByte()
                                rgba[o + 3] = -1
                                any = true
                            }
                        }
                    }
                    if (any) out.writeTile(col, row, rgba)
                }
                progress(100 * (row + 1) / rows)
            }
        }
    }

    private fun touches(keys: Set<TileKey>, a: Alignment, e0: Double, e1: Double, n0: Double, n1: Double): Boolean {
        val xs = doubleArrayOf(a.arX(e0, n0), a.arX(e1, n0), a.arX(e0, n1), a.arX(e1, n1))
        val zs = doubleArrayOf(a.arZ(e0, n0), a.arZ(e1, n0), a.arZ(e0, n1), a.arZ(e1, n1))
        val pad = 0.05
        for (i in TileKey.index(xs.min() - pad)..TileKey.index(xs.max() + pad))
            for (j in TileKey.index(zs.min() - pad)..TileKey.index(zs.max() + pad))
                if (TileKey(i, j) in keys) return true
        return false
    }

    /** Bilinear over covered pixels only; the nearest pixel must be covered so edges don't grow. */
    private fun sample(tile: (TileKey) -> ByteArray?, u: Double, v: Double, acc: FloatArray): Boolean {
        acc.fill(0f)
        val u0 = floor(u).toInt(); val v0 = floor(v).toInt()
        val fu = (u - u0).toFloat(); val fv = (v - v0).toFloat()
        val nearest = (if (fu >= 0.5f) 1 else 0) + (if (fv >= 0.5f) 2 else 0)
        for (corner in 0..3) {
            val dx = corner and 1; val dy = corner shr 1
            val x = u0 + dx; val y = v0 + dy
            val data = tile(TileKey(Math.floorDiv(x, TileKey.PX), Math.floorDiv(y, TileKey.PX)))
            val o = (Math.floorMod(y, TileKey.PX) * TileKey.PX + Math.floorMod(x, TileKey.PX)) * 4
            if (data == null || data[o + 3].toInt() == 0) {
                if (corner == nearest) return false
                continue
            }
            val w = (if (dx == 1) fu else 1 - fu) * (if (dy == 1) fv else 1 - fv)
            for (ch in 0..2) acc[ch] += w * (data[o + ch].toInt() and 255)
            acc[3] += w
        }
        return acc[3] > 0
    }
}
