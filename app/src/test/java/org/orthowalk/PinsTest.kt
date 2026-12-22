package org.orthowalk

import kotlin.math.hypot
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class PinsTest {
    /** Looks from (x, 1.5, z) at a target point, believing it to be [range] metres away. */
    private fun look(x: Float, z: Float, tx: Float, ty: Float, tz: Float, range: Float, sigma: Float): Sighting {
        val d = floatArrayOf(tx - x, ty - 1.5f, tz - z)
        val n = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
        return Sighting(floatArrayOf(x, 1.5f, z), FloatArray(3) { d[it] / n }, range, sigma)
    }

    @Test fun twoAnglesLocateADistantTreeWithoutDepth() {
        // Tree at (3, -15), aimed at different heights on the trunk; range is a useless 5 m guess.
        val pin = Pin(1, PinType.PRESETS[0], look(0f, 0f, 3f, 2f, -15f, 5f, 20f))
        assertTrue(pin.fix.sigma > 3)
        pin.add(look(8f, 0f, 3f, 0.5f, -15f, 5f, 20f))
        assertEquals(3f, pin.fix.x, 0.25f)
        assertEquals(-15f, pin.fix.z, 0.5f)
        assertTrue("sigma ${pin.fix.sigma}", pin.fix.sigma < 0.8f)
        pin.undo()
        assertTrue(pin.fix.sigma > 3)
    }

    @Test fun disagreeingSightingsReportMoreError() {
        val a = look(0f, 0f, 0f, 1f, -4f, 4f, 0.3f)
        val b = look(4f, -4f, 0f, 1f, -4f, 4f, 0.3f)
        val wrong = look(4f, -4f, 0f, 1f, -5.5f, 4f, 0.3f)
        assertTrue(Pin.solve(listOf(a, wrong)).sigma > 2 * Pin.solve(listOf(a, b)).sigma)
    }

    @Test fun mapPlacementOverridesEarlierSightings() {
        val pin = Pin(1, PinType.PRESETS[0], look(0f, 0f, 0f, 0f, -2f, 2.5f, 0.05f))
        pin.add(Pin.onMap(7f, 0f, 9f))
        assertEquals(0f, hypot(pin.fix.x - 7f, pin.fix.z - 9f), 1e-3f)
        assertEquals(1, pin.views)
    }

    @Test fun lookUsesDepthThenGroundThenGuess() {
        // Straight down from 1.5 m.
        val shot = Shot(
            floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f), 1f, 1.5f, 1f, 1000f, 1000f, 500f, 500f, 1000f, 1000f,
            FloatArray(3), FloatArray(3), Plane(0f, 0f, 0f)
        )
        fun depth(mm: Int) = DepthMap(100, 100, ShortArray(10000) { mm.toShort() }, floatArrayOf(10f, 0f, 0f), floatArrayOf(0f, 10f, 0f))
        val box = Pin(1, PinType.PRESETS[0], Pin.look(shot, 700f, 200f, depth(1000), true))
        assertEquals(1.2f, box.fix.x, 0.01f); assertEquals(0.7f, box.fix.z, 0.01f)
        val floor = Pin(1, PinType.PRESETS[0], Pin.look(shot, 700f, 200f, depth(1540), true))
        assertEquals(1.3f, floor.fix.x, 0.01f); assertEquals(0.55f, floor.fix.z, 0.01f)
        assertEquals(1.3f, Pin(1, PinType.PRESETS[0], Pin.look(shot, 700f, 200f, null, true)).fix.x, 0.01f)
        assertTrue(Pin.look(shot, 700f, 200f, null, false).rangeSigma > 10)
    }

    @Test fun geoJsonMatchesTheMosaicAlignment() {
        val a = Alignment(LocalFrame(45.0, -93.0), 0.5, 10.0, -20.0, 5, 1.0)
        val f = Pin.geoJson(listOf(Pin(4, PinType.PRESETS[0], Pin.onMap(7f, 0f, 9f))), a).getJSONArray("features").getJSONObject(0)
        val c = f.getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(a.lon(7.0, 9.0), c.getDouble(0), 1e-9)
        assertEquals(a.lat(7.0, 9.0), c.getDouble(1), 1e-9)
        assertEquals("tree", f.getJSONObject("properties").getString("natural"))
    }
}
