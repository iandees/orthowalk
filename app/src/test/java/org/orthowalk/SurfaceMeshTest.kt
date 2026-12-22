package org.orthowalk

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

/** Ray-casts a 40 cm cube on flat ground, seen from 1.5 m up with the camera tilted 35° forward. */
class SurfaceMeshTest {
    private val tilt = Math.toRadians(35.0)
    private val c = cos(tilt).toFloat()
    private val s = sin(tilt).toFloat()

    // Rows are the camera axes: right, image-up, backward. Forward is -Z and down.
    private val shot = Shot(
        floatArrayOf(1f, 0f, 0f, 0f, s, -c, 0f, c, s), 0f, 1.5f, 0f,
        1400f, 1400f, 960f, 540f, 1920f, 1080f, FloatArray(3), FloatArray(3), Plane(0f, 0f, 0f)
    )
    private val x = -0.2f..0.2f
    private val z = -1.3f..-0.9f

    private fun scene(box: Boolean, noise: Float): DepthMap {
        val rnd = Random(3)
        val dir = FloatArray(3)
        val mm = ShortArray(160 * 90) { i ->
            shot.ray((i % 160 + .5f) * 12, (i / 160 + .5f) * 12, dir)
            var d = 1.5f / -dir[1]
            if (box) {
                val top = 1.1f / -dir[1]
                if (top * dir[0] in x && top * dir[2] in z) d = top
                val front = z.endInclusive / dir[2]
                if (front > 0 && front * dir[0] in x && 1.5f + front * dir[1] in 0f..0.4f) d = minOf(d, front)
            }
            (d * (1 + (rnd.nextFloat() - .5f) * 2 * noise) * 1000).toInt().toShort()
        }
        return DepthMap(160, 90, mm, floatArrayOf(12f, 0f, 0f), floatArrayOf(0f, 12f, 0f))
    }

    private fun covered(mesh: SurfaceMesh, px: Float, pz: Float): Float? {
        val v = mesh.vertices
        for (t in 0 until mesh.indexCount step 3) {
            val (a, b, d) = (0..2).map { mesh.indices[t + it] * 3 }
            fun side(p: Int, q: Int) = (v[q] - v[p]) * (pz - v[p + 2]) - (v[q + 2] - v[p + 2]) * (px - v[p])
            val e = floatArrayOf(side(a, b), side(b, d), side(d, a))
            if (e.all { it >= 0 } || e.all { it <= 0 }) return v[a + 1]
        }
        return null
    }

    @Test fun noisyFlatGroundSnapsToThePlane() {
        val mesh = SurfaceMesh.build(shot, scene(box = false, noise = 0.02f))
        assertTrue(mesh.indexCount > 160 * 90 * 4)
        for (i in 0 until mesh.indexCount) assertEquals(0f, mesh.vertices[3 * mesh.indices[i] + 1], 1e-3f)
    }

    @Test fun boxTopIsInPlaceAndItsShadowIsEmpty() {
        val mesh = SurfaceMesh.build(shot, scene(box = true, noise = 0.003f))
        assertEquals(0.4f, covered(mesh, 0f, -1.1f)!!, 0.02f)
        assertEquals(0.4f, covered(mesh, 0.15f, -1.2f)!!, 0.02f)
        // Flat projection would smear the top back to about z = -1.3 * 1.5 / 1.1 = -1.77.
        assertNull(covered(mesh, 0f, -1.55f))
        assertEquals(0f, covered(mesh, 0.5f, -1.1f)!!, 1e-3f)
        assertEquals(0f, covered(mesh, 0f, -0.7f)!!, 1e-3f)
        assertTrue(abs(shot.groundAt(960f, 540f)!![1] + 1.05f) < 0.01f)
    }
}
