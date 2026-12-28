package org.orthowalk

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.DMatch
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc

/** A photo saved by [CaptureStore.saveFrame], read back with its pose. */
class SavedFrame(val file: File, val t: Long, val shot: Shot, private val dir: File, private val depth: JSONObject?) {
    fun readDepth(): DepthMap? = depth?.let { d ->
        val raw = GZIPInputStream(File(dir, d.getString("file")).inputStream()).use { it.readBytes() }
        val mm = ShortArray(raw.size / 2)
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(mm)
        DepthMap(d.getInt("width"), d.getInt("height"), mm, floats(d.getJSONArray("image_u")), floats(d.getJSONArray("image_v")))
    }

    /** The photo, shrunk by [shrink] (a power of two). */
    fun image(shrink: Int = 1): Bitmap? =
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = shrink; inScaled = false })

    companion object {
        fun readAll(dir: File): List<SavedFrame> = File(dir, "frames.jsonl").takeIf { it.exists() }?.readLines().orEmpty()
            .filter { it.isNotBlank() }.map { read(JSONObject(it), dir) }

        private fun read(j: JSONObject, dir: File): SavedFrame {
            val p = floats(j.getJSONArray("position"))
            val (x, y, z, w) = floats(j.getJSONArray("quaternion_xyzw")).toList()
            val g = floats(j.getJSONArray("ground_abc"))
            val file = File(dir, j.getString("file"))
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, size)
            val wide = size.outWidth.toFloat(); val high = size.outHeight.toFloat()
            val shot = Shot(
                floatArrayOf(
                    1 - 2 * (y * y + z * z), 2 * (x * y + z * w), 2 * (x * z - y * w),
                    2 * (x * y - z * w), 1 - 2 * (x * x + z * z), 2 * (y * z + x * w),
                    2 * (x * z + y * w), 2 * (y * z - x * w), 1 - 2 * (x * x + y * y),
                ),
                p[0], p[1], p[2],
                j.getDouble("fx").toFloat(), j.getDouble("fy").toFloat(), j.getDouble("cx").toFloat(), j.getDouble("cy").toFloat(),
                wide, high, floatArrayOf(1 / wide, 0f, 0f), floatArrayOf(0f, 1 / high, 0f), Plane(g[0], g[1], g[2]),
            )
            return SavedFrame(file, j.getLong("t_ns"), shot, dir, j.optJSONObject("depth"))
        }

        private fun floats(a: JSONArray) = FloatArray(a.length()) { a.getDouble(it).toFloat() }
    }
}

/**
 * Removes tracking drift once a capture is complete. ARCore's idea of where it is wanders by tens of
 * centimetres over a few minutes, so ground seen twice doesn't line up. This lays every photo flat,
 * matches the ones that overlap, and solves for a small move of each that makes them agree. It then
 * does it again: with the photos nearly in place, far more of each one can be matched reliably.
 */
class Refiner(private val frames: List<SavedFrame>) {
    /** [points] are ground points as x, z pairs; [original] are the same before the photo was moved. */
    private class Flat(
        val points: FloatArray, val original: FloatArray, val descriptors: Mat, val cells: Set<Long>, val cx: Double, val cz: Double,
    )

    val views = frames.map { View(it.shot) }

    lateinit var track: Track
        private set
    var matches = 0
        private set
    /** How many times a pin sighted twice was used to line photos up. */
    var ties = 0
        private set

    /** Matches and solves, also pulling together what [pins] say is the same spot. Call from a background thread. */
    fun solve(pins: List<Pin> = emptyList(), progress: (Int) -> Unit) {
        check(OpenCVLoader.initLocal()) { "OpenCV failed to load" }
        Core.setNumThreads(1) // Parallel over photos instead.
        val pool = Executors.newFixedThreadPool((Runtime.getRuntime().availableProcessors() - 2).coerceIn(1, 5))
        try {
            val steps = DoubleArray(maxOf(frames.size - 1, 0)) { i ->
                val a = frames[i].shot; val b = frames[i + 1].shot
                sqrt(((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y) + (a.z - b.z) * (a.z - b.z)).toDouble())
            }
            val marked = pins.flatMap { it.ties() }.mapNotNull { (a, b) -> tie(a, b) }
            ties = marked.size
            var cx = DoubleArray(0); var cz = DoubleArray(0)
            var moves: List<Move>? = null
            var flats = emptyList<Flat>()
            for (pass in 0 until PASSES) {
                fun step(part: Int) = progress((100 * pass + part) / PASSES)
                val by = moves
                flats = if (by == null) pool.map(frames.indices.toList(), { step(60 * it / frames.size) }) { flatten(frames[it]) }
                    else flats.mapIndexed { i, f -> moved(f, by[i], views[i]) }
                val pairs = pairs(flats, close = pass > 0)
                val links = pool.map(pairs, { step(60 + 35 * it / pairs.size) }) { (i, j) ->
                    if (pass == 0) match(i, j, flats[i], flats[j]) else matchClosely(i, j, flats[i], flats[j])
                }.filterNotNull()
                if (pass == 0) {
                    cx = DoubleArray(frames.size) { flats[it].cx }; cz = DoubleArray(frames.size) { flats[it].cz }
                } else if (links.size < frames.size / 2) break // Not enough to improve on the first pass.
                matches = links.count { it.j - it.i > NEAR }
                moves = PoseGraph.solve(cx, cz, steps, links + marked, views)
            }
            flats.forEach { it.descriptors.release() }
            track = Track(LongArray(frames.size) { frames[it].t }, moves!!)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun <A, B> java.util.concurrent.ExecutorService.map(items: List<A>, done: (Int) -> Unit, work: (A) -> B): List<B> =
        items.map { submit(Callable { work(it) }) }.mapIndexed { i, f -> f.get().also { done(i) } }

    /** Redraws the mosaic from the photos at their corrected positions, evening out brightness between them. */
    fun render(store: CaptureStore, progress: (Int) -> Unit) {
        val shots = frames.indices.map { track.moves[it].apply(frames[it].shot) }
        val pool = Executors.newFixedThreadPool((Runtime.getRuntime().availableProcessors() - 2).coerceIn(1, 5))
        val gains = try {
            Brightness.solve(pool.map(frames.indices.toList(), { progress(20 * it / frames.size) }) { sample(frames[it], shots[it]) })
        } finally {
            pool.shutdownNow()
        }
        val photos = frames.indices.map { i ->
            Blender.Photo(shots[i], gains[i], { SurfaceMesh.build(shots[i], frames[i].readDepth(), frames[i].shot) }) { frames[i].image(it) }
        }
        offscreenGl { Blender(photos).draw(store) { progress(20 + 80 * it / 100) } }
    }

    /** The colours of the ground in a photo, in 10 cm squares, skipping whatever stands above it. */
    private fun sample(frame: SavedFrame, shot: Shot): Brightness.Sample {
        val none = Brightness.Sample(LongArray(0), FloatArray(0))
        val bitmap = frame.image(8) ?: return none
        val w = bitmap.width; val h = bitmap.height
        val argb = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        bitmap.recycle()
        val depth = frame.readDepth()
        val cells = ArrayList<Long>(); val log = ArrayList<Float>()
        val ray = FloatArray(3)
        val i0 = Math.floor(shot.x / SQUARE.toDouble()).toInt(); val j0 = Math.floor(shot.z / SQUARE.toDouble()).toInt()
        val reach = (REACH / SQUARE).toInt()
        for (i in i0 - reach..i0 + reach) for (j in j0 - reach..j0 + reach) {
            val x = (i + 0.5f) * SQUARE; val z = (j + 0.5f) * SQUARE
            if (shot.quality(x, z) < 0.12f) continue
            val (u, v) = shot.pixel(x, z) ?: continue
            if (depth != null) {
                frame.shot.ray(u, v, ray)
                val ground = frame.shot.groundDepth(ray) ?: continue
                if (abs((depth.at(u, v) ?: continue) - ground) > 0.12f) continue
            }
            val col = (u / shot.width * w).toInt(); val row = (v / shot.height * h).toInt()
            if (col < 2 || row < 2 || col > w - 3 || row > h - 3) continue
            val sum = IntArray(3)
            for (r in row - 2..row + 2) for (c in col - 2..col + 2) {
                val p = argb[r * w + c]
                sum[0] += p shr 16 and 255; sum[1] += p shr 8 and 255; sum[2] += p and 255
            }
            if (sum.min() < 12 * 25 || sum.max() > 243 * 25) continue // too dark or blown out to compare
            cells.add(cell(i, j))
            for (s in sum) log.add(Brightness.log(s / 25f))
        }
        val order = cells.indices.sortedBy { cells[it] }
        return Brightness.Sample(LongArray(order.size) { cells[order[it]] }, FloatArray(3 * order.size) { log[3 * order[it / 3] + it % 3] })
    }

    /** The photo a sighting was made against: for a spot on the map, the one that had drawn it. */
    fun photoOf(s: Sighting): Int = if (s.onMap) {
        // The live map showed the best view so far of each spot.
        frames.indices.filter { s.t == 0L || frames[it].t <= s.t }.maxByOrNull { frames[it].shot.quality(s.origin[0], s.origin[2]) } ?: 0
    } else {
        frames.indices.minBy { abs(frames[it].t - s.t) }
    }

    private fun tie(a: Sighting, b: Sighting): PoseGraph.Link? {
        val i = photoOf(a); val j = photoOf(b)
        // Photos taken close together are already held to each other by tracking.
        if (abs(frames[i].t - frames[j].t) < REVISIT_NANOS) return null
        val sigma = sqrt(a.spread * a.spread + b.spread * b.spread + TIE_FLOOR * TIE_FLOOR)
        return PoseGraph.Link(
            i, j, doubleArrayOf(a.x.toDouble(), a.z.toDouble()), doubleArrayOf(b.x.toDouble(), b.z.toDouble()), sigma.toDouble()
        )
    }

    /** Resamples a photo as seen from straight above, 1 cm per pixel, and finds its features. */
    private fun flatten(frame: SavedFrame): Flat {
        val s = frame.shot
        val x0 = Math.floor((s.x - REACH) * PX_PER_M).toInt(); val z0 = Math.floor((s.z - REACH) * PX_PER_M).toInt()
        val n = (2 * REACH * PX_PER_M).toInt()
        val r = s.rotation; val g = s.ground
        // Patch pixel (col, row, 1) -> offset from the camera -> camera axes -> image, as one 3x3 matrix.
        val k = 1 / PX_PER_M
        val d = arrayOf(
            doubleArrayOf(k, 0.0, (x0 + 0.5) * k - s.x),
            doubleArrayOf(g.a * k, g.b * k, g.a * (x0 + 0.5) * k + g.b * (z0 + 0.5) * k + g.c - s.y),
            doubleArrayOf(0.0, k, (z0 + 0.5) * k - s.z),
        )
        val c = Array(3) { i -> DoubleArray(3) { j -> r[3 * i] * d[0][j] + r[3 * i + 1] * d[1][j] + r[3 * i + 2] * d[2][j] } }
        val h = DoubleArray(9)
        for (j in 0..2) {
            h[j] = s.fx * c[0][j] - s.cx * c[2][j]
            h[3 + j] = -s.fy * c[1][j] - s.cy * c[2][j]
            h[6 + j] = -c[2][j]
        }
        val valid = ByteArray(n * n)
        val cells = HashSet<Long>()
        var sx = 0.0; var sz = 0.0; var count = 0
        for (row in 0 until n) for (col in 0 until n) {
            val w = h[6] * col + h[7] * row + h[8]
            if (w < 0.2) continue
            val u = (h[0] * col + h[1] * row + h[2]) / w; val v = (h[3] * col + h[4] * row + h[5]) / w
            if (u < 4 || v < 4 || u > s.width - 5 || v > s.height - 5) continue
            val dx = d[0][0] * col + d[0][2]; val dz = d[2][1] * row + d[2][2]
            val dy = d[1][0] * col + d[1][1] * row + d[1][2]
            if (dx * dx + dy * dy + dz * dz > MAX_RANGE * MAX_RANGE) continue
            valid[row * n + col] = -1
            sx += col; sz += row; count++
            if (row % CELL == 0 && col % CELL == 0) {
                cells.add(cell(Math.floorDiv(x0 + col, CELL), Math.floorDiv(z0 + row, CELL)))
            }
        }
        val photo = Imgcodecs.imread(frame.file.path, Imgcodecs.IMREAD_GRAYSCALE)
        val patch = Mat(); val mask = Mat(n, n, CvType.CV_8UC1); val matrix = Mat(3, 3, CvType.CV_64F)
        matrix.put(0, 0, *h)
        mask.put(0, 0, valid)
        val keys = MatOfKeyPoint(); val descriptors = Mat()
        if (!photo.empty() && count > 0) {
            Imgproc.warpPerspective(photo, patch, matrix, Size(n.toDouble(), n.toDouble()), Imgproc.INTER_LINEAR or Imgproc.WARP_INVERSE_MAP)
            Imgproc.GaussianBlur(patch, patch, Size(0.0, 0.0), 1.0)
            Imgproc.createCLAHE(3.0, Size(8.0, 8.0)).apply(patch, patch)
            Imgproc.erode(mask, mask, Mat.ones(9, 9, CvType.CV_8UC1))
            SIFT.create(FEATURES, 3, 0.02, 10.0, 1.6, CvType.CV_8U).detectAndCompute(patch, mask, keys, descriptors)
        }
        val list = keys.toArray()
        val points = FloatArray(2 * list.size) { i ->
            val p = list[i / 2].pt
            ((if (i % 2 == 0) p.x + x0 else p.y + z0) + 0.5).toFloat() / PX_PER_M.toFloat()
        }
        listOf(photo, patch, mask, matrix, keys).forEach { it.release() }
        val centred = count > 0
        return Flat(
            points, points, descriptors, cells,
            if (centred) (sx / count + x0) * k else s.x.toDouble(), if (centred) (sz / count + z0) * k else s.z.toDouble()
        )
    }

    /** The same features where [move] puts them. Finding them again takes far longer, and they hardly change. */
    private fun moved(f: Flat, move: Move, view: View): Flat {
        val points = FloatArray(f.original.size)
        for (k in points.indices step 2) {
            val at = move.ground(view, f.original[k].toDouble(), f.original[k + 1].toDouble())
            points[k] = at[0].toFloat(); points[k + 1] = at[1].toFloat()
        }
        val centre = move.ground(view, f.cx, f.cz)
        // The cells only tell which photos overlap, so it's enough to shift them together.
        val di = Math.round((centre[0] - f.cx) * PX_PER_M / CELL).toInt(); val dj = Math.round((centre[1] - f.cz) * PX_PER_M / CELL).toInt()
        val cells = f.cells.mapTo(HashSet()) { cell((it shr 32).toInt() + di, it.toInt() + dj) }
        return Flat(points, f.original, f.descriptors, cells, centre[0], centre[1])
    }

    /**
     * Neighbours in time, plus revisits: pairs that overlap but were taken a while apart. Once photos
     * are [close] to their places, any overlap will do.
     */
    private fun pairs(flats: List<Flat>, close: Boolean): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        val random = Random(1)
        for (i in flats.indices) {
            val a = flats[i]
            fun overlaps(j: Int): Boolean {
                val b = flats[j]
                if (hypot(a.cx - b.cx, a.cz - b.cz) > 2 * REACH) return false
                return a.cells.count { it in b.cells } > 0.25 * minOf(a.cells.size, b.cells.size)
            }
            for (j in i + 1..minOf(i + NEAR, flats.lastIndex)) if (overlaps(j)) out.add(i to j)
            out.addAll(
                (i + NEAR + 1..flats.lastIndex).filter { (close || frames[it].t - frames[i].t > REVISIT_NANOS) && overlaps(it) }
                    .shuffled(random).take(MAX_REVISITS).map { i to it }
            )
        }
        return out
    }

    private fun match(i: Int, j: Int, a: Flat, b: Flat): PoseGraph.Link? {
        if (a.points.size < 40 || b.points.size < 40) return null
        val found = ArrayList<MatOfDMatch>()
        // Comparing floats takes half as long as comparing bytes, but they are too big to keep for every photo.
        val fa = Mat(); val fb = Mat()
        a.descriptors.convertTo(fa, CvType.CV_32F); b.descriptors.convertTo(fb, CvType.CV_32F)
        BFMatcher.create(Core.NORM_L2, false).knnMatch(fa, fb, found, 2)
        fa.release(); fb.release()
        val good = ArrayList<DMatch>()
        for (m in found) {
            val two = m.toArray()
            m.release()
            if (two.size < 2 || two[0].distance >= 0.8f * two[1].distance) continue
            val p = 2 * two[0].queryIdx; val q = 2 * two[0].trainIdx
            if (hypot(a.points[p] - b.points[q], a.points[p + 1] - b.points[q + 1]) < MAX_SHIFT) good.add(two[0])
        }
        if (good.size < MIN_INLIERS) return null
        fun cv(f: Flat, index: (DMatch) -> Int) = MatOfPoint2f(*Array(good.size) {
            val k = 2 * index(good[it])
            Point((f.points[k] - a.cx) * PX_PER_M, (f.points[k + 1] - a.cz) * PX_PER_M)
        })
        val from = cv(a) { it.queryIdx }; val to = cv(b) { it.trainIdx }; val inliers = Mat()
        val h = Calib3d.estimateAffinePartial2D(from, to, inliers, Calib3d.RANSAC, 4.0, 3000, 0.99, 10)
        try {
            if (h.empty()) return null
            val c = h.get(0, 0)[0]; val s = h.get(1, 0)[0]
            val keep = good.indices.filter { inliers.get(it, 0)[0] != 0.0 }
            if (keep.size < MIN_INLIERS || keep.size < 0.2 * good.size) return null
            if (abs(hypot(c, s) - 1) > 0.06 || abs(Math.toDegrees(atan2(s, c))) > 12) return null
            val xs = keep.map { a.points[2 * good[it].queryIdx] }; val zs = keep.map { a.points[2 * good[it].queryIdx + 1] }
            if (maxOf(xs.max() - xs.min(), zs.max() - zs.min()) < 0.4f) return null // too bunched up to fix a rotation
            val use = keep.shuffled(Random(i * 31 + j)).take(25)
            return PoseGraph.Link(
                i, j,
                DoubleArray(2 * use.size) { a.points[2 * good[use[it / 2]].queryIdx + it % 2].toDouble() },
                DoubleArray(2 * use.size) { b.points[2 * good[use[it / 2]].trainIdx + it % 2].toDouble() },
            )
        } finally {
            listOf(from, to, inliers, h).forEach { it.release() }
        }
    }

    /** As [match], for photos already within a few centimetres: only looks right around each feature. */
    private fun matchClosely(i: Int, j: Int, a: Flat, b: Flat): PoseGraph.Link? {
        val na = a.points.size / 2; val nb = b.points.size / 2
        if (na < 20 || nb < 20) return null
        val da = ByteArray(na * 128).also { a.descriptors.get(0, 0, it) }
        val db = ByteArray(nb * 128).also { b.descriptors.get(0, 0, it) }
        val grid = HashMap<Long, ArrayList<Int>>()
        fun square(v: Float) = Math.floorDiv((v * 1000).toInt(), (CLOSE * 1000).toInt())
        for (q in 0 until nb) grid.getOrPut(cell(square(b.points[2 * q]), square(b.points[2 * q + 1]))) { ArrayList() }.add(q)
        val best = IntArray(na) { -1 }
        val claimed = IntArray(nb) { -1 }; val claim = IntArray(nb) { Int.MAX_VALUE }
        for (p in 0 until na) {
            val x = a.points[2 * p]; val z = a.points[2 * p + 1]
            var first = Int.MAX_VALUE; var second = Int.MAX_VALUE; var at = -1
            for (gx in square(x) - 1..square(x) + 1) for (gz in square(z) - 1..square(z) + 1) for (q in grid[cell(gx, gz)] ?: continue) {
                if (hypot(b.points[2 * q] - x, b.points[2 * q + 1] - z) > CLOSE) continue
                var d = 0
                for (k in 0 until 128) {
                    val e = (da[p * 128 + k].toInt() and 255) - (db[q * 128 + k].toInt() and 255)
                    d += e * e
                }
                if (d < first) { second = first; first = d; at = q } else if (d < second) second = d
                if (d < claim[q]) { claim[q] = d; claimed[q] = p }
            }
            if (at >= 0 && first < MAX_DISTANCE && first < CLOSE_RATIO * CLOSE_RATIO * second) best[p] = at
        }
        val good = (0 until na).filter { best[it] >= 0 && claimed[best[it]] == it }
        if (good.size < MIN_INLIERS) return null
        fun cv(f: Flat, index: (Int) -> Int) = MatOfPoint2f(*Array(good.size) {
            val k = 2 * index(good[it])
            Point((f.points[k] - a.cx) * PX_PER_M, (f.points[k + 1] - a.cz) * PX_PER_M)
        })
        val from = cv(a) { it }; val to = cv(b) { best[it] }; val inliers = Mat()
        // A tilted photo of flat ground differs by a full homography.
        val h = Calib3d.findHomography(from, to, Calib3d.RANSAC, 1.5, inliers, 2000, 0.99)
        try {
            if (h.empty()) return null
            val keep = good.indices.filter { inliers.get(it, 0)[0] != 0.0 }.map { good[it] }
            if (keep.size < MIN_INLIERS || keep.size < 0.35 * good.size) return null
            val xs = keep.map { a.points[2 * it] }; val zs = keep.map { a.points[2 * it + 1] }
            if (maxOf(xs.max() - xs.min(), zs.max() - zs.min()) < 0.4f) return null
            val use = keep.shuffled(Random(i * 31 + j)).take(25)
            return PoseGraph.Link(
                i, j,
                DoubleArray(2 * use.size) { a.original[2 * use[it / 2] + it % 2].toDouble() },
                DoubleArray(2 * use.size) { b.original[2 * best[use[it / 2]] + it % 2].toDouble() },
            )
        } finally {
            listOf(from, to, inliers, h).forEach { it.release() }
        }
    }

    private companion object {
        const val PX_PER_M = 100.0
        const val REACH = 2.6 // metres either side of the camera
        const val MAX_RANGE = 3.2
        const val CELL = 20
        const val SQUARE = 0.1f // metres
        const val FEATURES = 1800
        const val NEAR = 3
        const val REVISIT_NANOS = 8_000_000_000L
        const val MAX_REVISITS = 12
        const val MAX_SHIFT = 1.5f
        const val MIN_INLIERS = 12
        const val PASSES = 2
        /** How far off, in metres, a feature may be after the first pass. */
        const val CLOSE = 0.1f
        const val CLOSE_RATIO = 0.85f
        /** Squared distance between SIFT descriptors, whose length is about 512. */
        const val MAX_DISTANCE = 330 * 330
        /** Two sides of a trunk or post are not quite the same point. */
        const val TIE_FLOOR = 0.05f

        fun cell(i: Int, j: Int) = i.toLong() shl 32 or (j.toLong() and 0xFFFFFFFFL)
    }
}
