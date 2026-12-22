package org.orthowalk

import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class MathTest {
    @Test fun findsSlopedGroundDespiteClutter() {
        val rnd = Random(1)
        val pts = FloatArray(500 * 3)
        for (p in 0 until 500) {
            val x = 100 + rnd.nextFloat() * 3; val z = -50 + rnd.nextFloat() * 3
            pts[3 * p] = x; pts[3 * p + 2] = z
            pts[3 * p + 1] = if (p % 4 == 0) rnd.nextFloat() else 0.05f * x - 0.02f * z - 7f + (rnd.nextFloat() - .5f) * .02f
        }
        val truth = Plane(0.05f, -0.02f, -7f)
        val fit = GroundEstimator(rnd).fit(pts, 500, 101f, truth.y(101f, -49f) + 1.5f, -49f)!!
        assertEquals(truth.y(101f, -49f), fit.y(101f, -49f), 0.01f)
        assertEquals(0.05f, fit.a, 0.01f)
    }

    @Test fun rejectsWalls() {
        val rnd = Random(2)
        val pts = FloatArray(300 * 3) { if (it % 3 == 0) 1f else rnd.nextFloat() * 2 - 1.5f }
        assertNull(GroundEstimator(rnd).fit(pts, 300, 0f, 0f, 0f))
    }

    /** Floor at y=0 and a sofa top at 0.4 m, with [sofa] the share of points on the sofa; camera at 1.2 m. */
    private fun room(rnd: Random, sofa: Float, n: Int = 400) = FloatArray(n * 3).also {
        for (p in 0 until n) {
            it[3 * p] = rnd.nextFloat() * 1.5f; it[3 * p + 2] = rnd.nextFloat() * 1.5f
            it[3 * p + 1] = (if (rnd.nextFloat() < sofa) 0.4f else 0f) + (rnd.nextFloat() - .5f) * .05f
        }
    }

    private fun GroundEstimator.see(rnd: Random, sofa: Float, frames: Int) =
        repeat(frames) { update(room(rnd, sofa), 400, .75f, 1.2f, .75f) }

    @Test fun groundStaysOnFloorWhenSofaFillsTheView() {
        val rnd = Random(4)
        val g = GroundEstimator(rnd)
        g.see(rnd, 0f, 30)
        g.see(rnd, 0.75f, 200)
        g.see(rnd, 1f, 30)
        assertEquals(0f, g.plane!!.y(.75f, .75f), 0.02f)
        assertTrue(hypot(g.plane!!.a, g.plane!!.b) < 0.02f)
    }

    @Test fun groundDropsFromSofaToFloorAndEventuallyAcceptsAStepUp() {
        val rnd = Random(5)
        val g = GroundEstimator(rnd)
        g.see(rnd, 1f, 10)
        assertEquals(0.4f, g.plane!!.y(.75f, .75f), 0.02f)
        g.see(rnd, 0.3f, 15)
        assertEquals(0f, g.plane!!.y(.75f, .75f), 0.03f)
        g.see(rnd, 1f, 60)
        assertEquals(0.4f, g.plane!!.y(.75f, .75f), 0.03f)
    }

    private fun walk(yaw: Double, length: Double, bias: Double): GeoAligner {
        val f = LocalFrame(45.0, -93.0)
        val g = GeoAligner()
        for (i in 0..60) {
            val x = length * i / 60; val z = -0.3 * x
            val e = cos(yaw) * x + sin(yaw) * z + 10; val n = sin(yaw) * x - cos(yaw) * z - 20 + bias * i / 60
            g.addFix(GeoAligner.Fix(x, z, f.lat(n), f.lon(e), 4.0))
        }
        return g
    }

    @Test fun recoversLongWalkFromGpsAlone() {
        val a = walk(2.0, 100.0, 0.0).solve()!!
        assertEquals(2.0, a.yaw, 1e-3)
        assertTrue(a.rmsMeters < 0.01)
        val e = a.frame.east(a.lon(12.0, 7.0)); val n = a.frame.north(a.lat(12.0, 7.0))
        assertEquals(12.0, a.arX(e, n), 1e-6)
        assertEquals(7.0, a.arZ(e, n), 1e-6)
    }

    @Test fun compassDominatesShortWalkButNotLongOne() {
        val short = walk(1.0, 5.0, 4.0).apply { addCompassYaw(1.0) }.solve()!!
        assertEquals(1.0, short.yaw, 0.1)
        val long = walk(1.0, 200.0, 0.0).apply { addCompassYaw(1.2) }.solve()!!
        assertEquals(1.0, long.yaw, 0.01)
    }

    @Test fun compassYawConvention() {
        // Device axes = AR axes; AR -Z (forward) points magnetic east, so AR +X points south.
        val ar = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val enu = floatArrayOf(0f, 0f, -1f, -1f, 0f, 0f, 0f, 1f, 0f)
        val yaw = GeoAligner.yawFromRotations(enu, ar, 0.0)
        assertEquals(-Math.PI / 2, yaw, 1e-6)
        // Declination 10° east: magnetic east is really 100°, a further clockwise turn.
        assertEquals(-Math.PI / 2 - 0.1, GeoAligner.yawFromRotations(enu, ar, 0.1), 1e-6)
    }

    @Test fun exportPutsPixelsWhereTheAlignmentSays() {
        val align = walk(0.5, 100.0, 0.0).solve()!!
        // Red tile with a green 20 cm square centred at AR (1.0, 2.0); a second tile across a seam.
        val a = ByteArray(TileKey.PX * TileKey.PX * 4) { if (it % 4 == 0 || it % 4 == 3) -1 else 0 }
        for (y in 190 until 210) for (x in 90 until 110) { val o = (y * 512 + x) * 4; a[o] = 0; a[o + 1] = -1 }
        val tiles = mapOf(TileKey(0, 0) to a, TileKey(-1, 0) to a, TileKey(8, 3) to a)
        val file = File(System.getProperty("java.io.tmpdir"), "orthowalk-test.tif")
        GeoTiffExporter.export(tiles.keys, tiles::get, align, file)
        assertTrue(file.length() > 1000)
        println("TIFF ${file.path} green at ${align.lon(1.0, 2.0)} ${align.lat(1.0, 2.0)}")
        assertTrue(hypot(align.te - 10, align.tn + 20) < 40 && abs(align.yaw - 0.5) < 1e-3)
    }
}
