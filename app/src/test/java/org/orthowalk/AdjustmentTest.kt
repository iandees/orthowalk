package org.orthowalk

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdjustmentTest {
    @get:Rule val temp = TemporaryFolder()

    private val base = Alignment(LocalFrame(45.0, -93.0), 0.3, 2.0, -5.0, 100, 2.0)
    private val moved = Adjustment(dx = 8.0, dy = 14.0, turn = 7.0, scale = 1.05)
    private val cx = Mercator.x(-93.0) + 10
    private val cy = Mercator.y(45.0) - 6

    @Test fun adjustedAlignmentPutsPointsWhereTheyWereDragged() {
        val adjusted = moved.apply(base, cx, cy)
        for ((x, z) in listOf(0.0 to 0.0, 25.0 to 0.0, -10.0 to 18.0)) {
            val (ex, ey) = moved.move(Mercator.x(base.lon(x, z)), Mercator.y(base.lat(x, z)), cx, cy)
            // Within a few centimetres: mercator stretches north and east very slightly differently.
            assertEquals(ex, Mercator.x(adjusted.lon(x, z)), 0.15)
            assertEquals(ey, Mercator.y(adjusted.lat(x, z)), 0.15)
        }
    }

    @Test fun scaledAlignmentInverts() {
        val a = moved.apply(base, cx, cy)
        val e = a.frame.east(a.lon(12.0, -7.0)); val n = a.frame.north(a.lat(12.0, -7.0))
        assertEquals(12.0, a.arX(e, n), 1e-6)
        assertEquals(-7.0, a.arZ(e, n), 1e-6)
    }

    @Test fun turnIsClockwise() {
        val (x, y) = Adjustment(turn = 90.0).move(0.0, 10.0, 0.0, 0.0)
        assertEquals(10.0, x, 1e-9)
        assertEquals(0.0, y, 1e-9)
    }

    @Test fun movesPins() {
        val json = JSONObject("""{"features":[{"geometry":{"coordinates":[-93.0,45.0]}}]}""")
        val point = Adjustment(dx = 10.0).apply(json, cx, cy)
            .getJSONArray("features").getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(Mercator.x(-93.0) + 10, Mercator.x(point.getDouble(0)), 1e-6)
        assertEquals(45.0, point.getDouble(1), 1e-9)
    }

    @Test fun savedMapReadsBack() {
        val dir = temp.newFolder("captures", "20260101-000000")
        SavedMap(dir, base, File(dir, "refined")).write(compass = true)
        val read = SavedMap.read(dir)
        assertEquals(base.yaw, read.alignment.yaw, 0.0)
        assertEquals(File(dir, "refined"), read.tiles)
        assertEquals(Adjustment(), read.adjustment())
        read.saveAdjustment(moved)
        assertEquals(moved, read.adjustment())
        assertEquals(dir, SavedMap.latest(temp.root))
    }

    @Test fun olderCapturesUseRedrawnTilesIfPresent() {
        val dir = temp.newFolder("old")
        File(dir, "alignment.json").writeText("""{"lat0":45,"lon0":-93,"yaw":0,"te":0,"tn":0,"fixes":1,"rms_m":0}""")
        assertEquals(dir, SavedMap.read(dir).tiles)
        File(dir, "refined/tiles").mkdirs()
        File(dir, "refined/tiles/0_0.rgba.gz").writeText("x")
        assertEquals(File(dir, "refined"), SavedMap.read(dir).tiles)
    }
}
