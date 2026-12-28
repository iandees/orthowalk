package org.orthowalk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RefinerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Photographs a speckled floor from straight above, twice, with the second pass 30 cm adrift. */
    @Test fun linesUpASecondPass() {
        val dir = File(context.cacheDir, "refiner-test").apply { deleteRecursively(); File(this, "frames").mkdirs() }
        val floor = Bitmap.createBitmap(1400, 600, Bitmap.Config.ARGB_8888) // 0.5 cm per pixel: 7 x 3 m
        val canvas = Canvas(floor).apply { drawColor(Color.GRAY) }
        val random = Random(5); val paint = Paint()
        repeat(6000) {
            paint.color = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
            canvas.drawCircle(random.nextFloat() * 1400, random.nextFloat() * 600, 1.5f + random.nextFloat() * 6, paint)
        }
        val lines = ArrayList<String>()
        for (i in 0 until 20) {
            val x = if (i < 10) 1.5f + i * 0.4f else 1.5f + (19 - i) * 0.4f
            val adrift = if (i < 10) 0f else 0.3f
            // 1.5 m up with f = 1500 px: 1 mm per pixel, so the photo spans 1.92 x 1.08 m.
            val photo = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
            Canvas(photo).apply {
                scale(5f, 5f); translate(-(x - 0.96f) * 200, -(1.5f - 0.54f) * 200)
                drawBitmap(floor, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            File(dir, "frames/$i.jpg").outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            lines += JSONObject().put("file", "frames/$i.jpg").put("t_ns", i * 2_000_000_000L)
                .put("position", JSONArray(listOf(x + adrift, 1.5, 1.5)))
                .put("quaternion_xyzw", JSONArray(listOf(-0.70710677, 0, 0, 0.70710677)))
                .put("fx", 1500).put("fy", 1500).put("cx", 960).put("cy", 540)
                .put("ground_abc", JSONArray(listOf(0, 0, 0))).toString()
        }
        File(dir, "frames.jsonl").writeText(lines.joinToString("\n"))
        val refiner = Refiner(SavedFrame.readAll(dir)).apply { solve {} }
        assertTrue("only ${refiner.matches} matches", refiner.matches >= 8)
        for (i in 0 until 9) {
            val x = 1.5 + i * 0.4
            val a = refiner.track.moves[i]; val b = refiner.track.moves[19 - i]
            assertEquals("photo $i", 0.0, hypot(a.x(x, 1.5) - b.x(x + 0.3, 1.5), a.z(x, 1.5) - b.z(x + 0.3, 1.5)), 0.02)
        }
        val store = CaptureStore(File(dir, "refined"))
        refiner.render(store) {}
        // The floor's colours must land where they belong, in the first pass's coordinates.
        var close = 0; var seen = 0
        for (k in 0 until 400) {
            val px = 100 + random.nextInt(280); val pz = 110 + random.nextInt(80) // mosaic cm
            val tile = store.loadTile(TileKey(0, 0))!!
            val o = (pz * 512 + px) * 4
            if (tile[o + 3].toInt() == 0) continue
            seen++
            val want = floor.getPixel(px * 2 + 1, pz * 2 + 1)
            if (abs(Color.green(want) - (tile[o + 1].toInt() and 255)) < 60) close++
        }
        store.close()
        assertTrue("$close of $seen", seen > 350 && close > 0.75 * seen)
    }

    /**
     * Redoes an existing capture, given as `-e capture <folder name>`. Leaves the capture alone and
     * writes to files/refine-test. Old captures don't record when pins were sighted, so that is guessed.
     */
    @Test fun redoCapture() {
        val name = InstrumentationRegistry.getArguments().getString("capture")
        assumeTrue(name != null)
        val dir = File(context.getExternalFilesDir(null), "captures/$name")
        val out = File(context.getExternalFilesDir(null), "refine-test").apply { deleteRecursively(); mkdirs() }
        val frames = SavedFrame.readAll(dir)
        val t0 = SystemClock.elapsedRealtime()
        val refiner = Refiner(frames).apply { solve {} }
        val t1 = SystemClock.elapsedRealtime()
        val store = CaptureStore(out)
        refiner.render(store) {}
        store.close() // Until then some tiles are not on disk to be listed.
        assertNull(store.error)
        val t2 = SystemClock.elapsedRealtime()
        Log.i("OrthoWalk", "redo: ${frames.size} photos, ${refiner.matches} revisits matched, solve ${t1 - t0} ms, render ${t2 - t1} ms")
        File(out, "moves.json").writeText(JSONArray(refiner.track.moves.map { JSONArray(listOf(it.dx, it.dz, it.turn, it.cx, it.cz, it.tiltX, it.tiltZ, it.lift)) }).toString())
        val aligner = GeoAligner()
        File(dir, "gps.jsonl").forEachLine {
            val j = JSONObject(it)
            aligner.addFix(GeoAligner.Fix(j.getDouble("ar_x"), j.getDouble("ar_z"), j.getDouble("lat"), j.getDouble("lon"), j.getDouble("accuracy"), j.getLong("t_ns")))
        }
        val before = aligner.solve()!!
        val after = aligner.corrected(refiner.track).solve()!!
        Log.i("OrthoWalk", "redo: GPS-only yaw ${Math.toDegrees(before.yaw)} rms ${before.rmsMeters} -> ${Math.toDegrees(after.yaw)} rms ${after.rmsMeters}")
        GeoTiffExporter.export(store.tileKeys(), store::loadTile, after, File(out, "redo.tif"))
        Log.i("OrthoWalk", "redo: export ${SystemClock.elapsedRealtime() - t2} ms")
    }

    /** Plays back the photos of `-e capture <folder name>` as if walking, and writes the strips left at the end. */
    @Test fun findsGapsInCapture() {
        val name = InstrumentationRegistry.getArguments().getString("capture")
        assumeTrue(name != null)
        val base = context.getExternalFilesDir(null)
        val gaps = Gaps()
        val counts = ArrayList<Int>(); val times = ArrayList<Long>()
        for (f in SavedFrame.readAll(File(base, "captures/$name"))) {
            val mesh = SurfaceMesh.build(f.shot, f.readDepth())
            val t = SystemClock.elapsedRealtimeNanos()
            gaps.add(f.shot, mesh)
            times.add((SystemClock.elapsedRealtimeNanos() - t) / 1000)
            counts.add(gaps.found.count)
        }
        Log.i("OrthoWalk", "gaps: ${counts.last()} at the end, ${gaps.found.points.size / 2} squares; median ${times.sorted()[times.size / 2]} us, last 20 average ${times.takeLast(20).average().toInt()} us, worst ${times.max()} us")
        Log.i("OrthoWalk", "gaps: slowest photos ${times.withIndex().sortedByDescending { it.value }.take(5).map { "${it.index}: ${it.value / 1000} ms" }}")
        Log.i("OrthoWalk", "gaps: every 40 photos ${counts.filterIndexed { i, _ -> i % 40 == 39 }}")
        File(base, "gaps-$name.json").writeText(JSONArray(gaps.found.points.map { it.toDouble() }).toString())
    }
}
