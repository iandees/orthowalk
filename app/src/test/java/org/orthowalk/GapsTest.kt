package org.orthowalk

import org.junit.Assert.*
import org.junit.Test

class GapsTest {
    private val gaps = Gaps()

    /** Looking straight down from 1.5 m, seeing 1.92 m along x and 3 m along z of flat ground. */
    private fun shot(x: Float, z: Float) = Shot(
        floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f), x, 1.5f, z, 1000f, 1000f, 960f, 1500f, 1920f, 3000f,
        FloatArray(3), FloatArray(3), Plane(0f, 0f, 0f)
    )

    private fun photo(x: Float, z: Float) = shot(x, z).let { gaps.add(it, SurfaceMesh.build(it, null)) }

    /** A straight pass 8 m long. */
    private fun pass(z: Float) { for (i in 0..20) photo(i * 0.4f, z) }

    @Test fun onePassHasNoGaps() {
        pass(0f)
        assertEquals(0, gaps.found.count)
        assertEquals(0, gaps.found.points.size)
    }

    @Test fun passesSideBySideHaveNoGaps() {
        pass(0f); pass(1.5f)
        assertEquals(0, gaps.found.count)
    }

    @Test fun marksTheStripBetweenPassesTooFarApart() {
        pass(0f); pass(2.6f)
        assertEquals(1, gaps.found.count)
        val p = gaps.found.points
        for (k in p.indices step 2) assertEquals("at ${p[k]}, ${p[k + 1]}", 1.3f, p[k + 1], 0.25f)
        assertTrue("${p.size / 2} squares", p.size / 2 in 70..200)
    }

    @Test fun walkingAlongTheStripClearsIt() {
        pass(0f); pass(2.6f); pass(1.3f)
        assertEquals(0, gaps.found.count)
    }

    @Test fun walkingPartOfTheStripClearsThatPart() {
        pass(0f); pass(2.6f)
        for (i in 0..10) photo(i * 0.4f, 1.3f)
        val p = gaps.found.points
        assertEquals(1, gaps.found.count)
        assertTrue("from ${p.filterIndexed { k, _ -> k % 2 == 0 }.min()}", p.filterIndexed { k, _ -> k % 2 == 0 }.min() > 4f)
    }

    @Test fun skipsStripsOverRaisedThings() {
        // The same two passes on either side of a hedge 40 cm high, from z = 1 m to 1.6 m.
        for (z in listOf(0f, 2.6f)) for (n in 0..20) {
            val shot = shot(n * 0.4f, z)
            val mesh = SurfaceMesh.build(shot, null)
            for (k in mesh.vertices.indices step 3) if (mesh.vertices[k + 2] in 1f..1.6f) mesh.vertices[k + 1] = 0.4f
            gaps.add(shot, mesh)
        }
        assertEquals(0, gaps.found.count)
    }

    @Test fun passesThatDoNotMeetAreNotAGap() {
        pass(0f); pass(6f)
        assertEquals(0, gaps.found.count)
    }
}
