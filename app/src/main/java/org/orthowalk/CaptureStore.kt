package org.orthowalk

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * One capture session on disk: mosaic tiles, plus the source frames with poses and GPS log so the
 * mosaic can be rebuilt with better processing later. Writes happen on a background thread.
 */
class CaptureStore(val dir: File) {
    private val io = Executors.newSingleThreadExecutor()
    private val pendingTiles = ConcurrentHashMap<TileKey, ByteArray>()
    private val pendingFrames = AtomicInteger()
    private val tileDir = File(dir, "tiles").apply { mkdirs() }
    private val frameDir by lazy { File(dir, "frames").apply { mkdirs() } }
    private var frameCount = 0

    @Volatile
    var error: String? = null
        private set

    val busy get() = pendingFrames.get() >= 4

    private fun submit(work: () -> Unit) {
        val task = Runnable {
            try {
                work()
            } catch (e: Exception) {
                Log.e("OrthoWalk", "Write failed", e)
                error = e.message ?: e.toString()
            }
        }
        try {
            io.execute(task)
        } catch (_: RejectedExecutionException) {
            // A late GPS fix raced with close(); the session is already complete.
        }
    }

    private fun tileFile(k: TileKey) = File(tileDir, "${k.i}_${k.j}.rgba.gz")

    fun saveTile(key: TileKey, data: ByteArray) {
        pendingTiles[key] = data
        submit {
            GZIPOutputStream(tileFile(key).outputStream()).use { it.write(data) }
            pendingTiles.remove(key, data)
        }
    }

    fun loadTile(key: TileKey): ByteArray? = pendingTiles[key]
        ?: tileFile(key).takeIf { it.exists() }?.let { f -> GZIPInputStream(f.inputStream()).use { it.readBytes() } }

    fun tileKeys(): Set<TileKey> = tileDir.list().orEmpty().mapTo(HashSet()) { name ->
        val (i, j) = name.substringBefore('.').split('_').map(String::toInt)
        TileKey(i, j)
    }

    /** Copies the image immediately; the caller still closes it. */
    fun saveFrame(image: Image, shot: Shot, quaternion: FloatArray, timestampNanos: Long, depth: DepthMap?) {
        val name = "%06d.jpg".format(frameCount++)
        val nv21 = nv21(image)
        val w = image.width; val h = image.height
        val meta = JSONObject()
            .put("file", "frames/$name").put("t_ns", timestampNanos)
            .put("position", JSONArray(listOf(shot.x, shot.y, shot.z)))
            .put("quaternion_xyzw", JSONArray(quaternion.toList()))
            .put("fx", shot.fx).put("fy", shot.fy).put("cx", shot.cx).put("cy", shot.cy)
            .put("ground_abc", JSONArray(listOf(shot.ground.a, shot.ground.b, shot.ground.c)))
        val depthName = name.replace(".jpg", ".depth16.gz")
        if (depth != null) {
            meta.put("depth", JSONObject().put("file", "frames/$depthName").put("width", depth.width).put("height", depth.height)
                .put("image_u", JSONArray(depth.imageU.toList())).put("image_v", JSONArray(depth.imageV.toList())))
        }
        pendingFrames.incrementAndGet()
        submit {
            try {
                File(frameDir, name).outputStream().buffered().use {
                    YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 88, it)
                }
                if (depth != null) {
                    val raw = ByteBuffer.allocate(depth.mm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    raw.asShortBuffer().put(depth.mm)
                    GZIPOutputStream(File(frameDir, depthName).outputStream()).use { it.write(raw.array()) }
                }
                File(dir, "frames.jsonl").appendText("$meta\n")
            } finally {
                pendingFrames.decrementAndGet()
            }
        }
    }

    fun log(file: String, json: JSONObject) = submit { File(dir, file).appendText("$json\n") }

    fun savePins(pins: List<Pin>) {
        val text = JSONArray(pins.map { it.toJson() }).toString(1)
        submit { File(dir, "pins.json").writeText(text) }
    }

    /** Finishes all queued writes and stops the writer. */
    fun close() {
        io.shutdown()
        check(io.awaitTermination(2, TimeUnit.MINUTES)) { "Timed out writing capture" }
    }

    private fun nv21(image: Image): ByteArray {
        val w = image.width; val h = image.height
        val out = ByteArray(w * h * 3 / 2)
        val y = image.planes[0]
        val yb = y.buffer.duplicate()
        for (row in 0 until h) {
            yb.position(row * y.rowStride)
            yb.get(out, row * w, w)
        }
        val u = image.planes[1]; val v = image.planes[2]
        val ub = u.buffer.duplicate(); val vb = v.buffer.duplicate()
        if (v.pixelStride == 2) {
            // Semi-planar: V rows are already interleaved VU, except the very last U byte.
            for (row in 0 until h / 2) {
                val at = row * v.rowStride
                vb.position(at)
                vb.get(out, w * h + row * w, minOf(w, vb.limit() - at))
            }
            out[out.size - 1] = ub.get((h / 2 - 1) * u.rowStride + (w / 2 - 1) * u.pixelStride)
        } else {
            var o = w * h
            for (row in 0 until h / 2) for (col in 0 until w / 2) {
                out[o++] = vb.get(row * v.rowStride + col * v.pixelStride)
                out[o++] = ub.get(row * u.rowStride + col * u.pixelStride)
            }
        }
        return out
    }
}
