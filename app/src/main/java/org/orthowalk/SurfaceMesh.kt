package org.orthowalk

import kotlin.math.abs
import kotlin.math.sqrt

/** Depth along the camera axis in millimetres (0 = unknown), with depth pixel -> image pixel mapping. */
class DepthMap(
    val width: Int, val height: Int, val mm: ShortArray,
    val imageU: FloatArray, val imageV: FloatArray, // affine: dot((col, row, 1), imageU)
) {
    /** Median depth in metres around an image pixel, or null if unknown there. */
    fun at(u: Float, v: Float): Float? {
        val det = imageU[0] * imageV[1] - imageU[1] * imageV[0]
        val du = u - imageU[2]; val dv = v - imageV[2]
        val col = ((du * imageV[1] - dv * imageU[1]) / det).toInt()
        val row = ((dv * imageU[0] - du * imageV[0]) / det).toInt()
        val near = ArrayList<Int>(9)
        for (r in row - 1..row + 1) for (c in col - 1..col + 1) {
            if (r in 0 until height && c in 0 until width) (mm[r * width + c].toInt() and 0xFFFF).let { if (it > 0) near.add(it) }
        }
        if (near.isEmpty()) return null
        near.sort()
        return near[near.size / 2] / 1000f
    }
}

/**
 * The surface seen by one shot, as world-space triangles ready to be drawn from directly above.
 * Raised objects sit where they really are, and ground hidden behind them is simply absent.
 */
class SurfaceMesh(val vertices: FloatArray, val indices: IntArray, val indexCount: Int) {
    /** Calls [visit] with (x, z) for every vertex and centre of every triangle. */
    inline fun forEachSample(visit: (Float, Float) -> Unit) {
        for (t in 0 until indexCount step 3) {
            var sx = 0f; var sz = 0f
            for (k in 0..2) {
                val x = vertices[3 * indices[t + k]]; val z = vertices[3 * indices[t + k] + 2]
                visit(x, z)
                sx += x; sz += z
            }
            visit(sx / 3, sz / 3)
        }
    }

    companion object {
        private const val FLAT_COLS = 160
        private const val FLAT_ROWS = 120
        /** Neighbouring samples further apart than this are different surfaces. */
        private const val MAX_DEPTH_RATIO = 1.06f
        /** Faces steeper than ~70 degrees are object sides or smoothed depth edges, not ortho content. */
        private const val MIN_UP = 0.35f

        /**
         * With no [depth], assumes everything lies on the ground plane. [original] is the shot as it was
         * before any correction: the ground was fitted to depth from there, so that is where to judge
         * what stands above it.
         */
        fun build(shot: Shot, depth: DepthMap?, original: Shot = shot): SurfaceMesh {
            val cols = depth?.width ?: FLAT_COLS
            val rows = depth?.height ?: FLAT_ROWS
            val vertices = FloatArray(cols * rows * 3)
            val range = FloatArray(cols * rows) // 0 = unusable
            val dir = FloatArray(3); val was = FloatArray(3)
            for (row in 0 until rows) for (col in 0 until cols) {
                val i = row * cols + col
                val s = col + 0.5f; val t = row + 0.5f
                val u: Float; val v: Float
                if (depth != null) {
                    u = depth.imageU[0] * s + depth.imageU[1] * t + depth.imageU[2]
                    v = depth.imageV[0] * s + depth.imageV[1] * t + depth.imageV[2]
                } else {
                    u = s / cols * shot.width; v = t / rows * shot.height
                }
                shot.ray(u, v, dir)
                if (-dir[1] / sqrt(dir[0] * dir[0] + dir[1] * dir[1] + dir[2] * dir[2]) < Shot.MIN_COS) continue
                val onGround = shot.groundDepth(dir) ?: continue
                var d = onGround
                if (depth != null) {
                    val measured = (depth.mm[i].toInt() and 0xFFFF) / 1000f
                    if (measured < 0.15f) continue
                    original.ray(u, v, was)
                    val expected = original.groundDepth(was) ?: continue
                    val height = abs(
                        original.y + measured * was[1] - original.ground.y(original.x + measured * was[0], original.z + measured * was[2])
                    )
                    // Snap to the plane within depth noise, easing off so surfaces don't tear. On a Pixel 10 Pro
                    // the typical floor error was 2 cm up to 2 m away, but 4 cm at 2-2.5 m and 8 cm at 3 m.
                    val noise = maxOf(0.06f, 0.02f * measured * measured)
                    d += ((height - noise) / noise).coerceIn(0f, 1f) * (measured - expected)
                }
                range[i] = d
                vertices[3 * i] = shot.x + d * dir[0]
                vertices[3 * i + 1] = shot.y + d * dir[1]
                vertices[3 * i + 2] = shot.z + d * dir[2]
            }

            val indices = IntArray((cols - 1) * (rows - 1) * 6)
            var n = 0
            fun triangle(a: Int, b: Int, c: Int) {
                val near = minOf(range[a], range[b], range[c])
                if (near == 0f || maxOf(range[a], range[b], range[c]) > near * MAX_DEPTH_RATIO) return
                if (!facesUp(vertices, a, b, c, shot)) return
                indices[n++] = a; indices[n++] = b; indices[n++] = c
            }
            for (row in 0 until rows - 1) for (col in 0 until cols - 1) {
                val i = row * cols + col
                triangle(i, i + 1, i + cols)
                triangle(i + 1, i + cols + 1, i + cols)
            }
            return SurfaceMesh(vertices, indices, n)
        }

        private fun facesUp(p: FloatArray, a: Int, b: Int, c: Int, shot: Shot): Boolean {
            val ax = p[3 * a]; val ay = p[3 * a + 1]; val az = p[3 * a + 2]
            val ux = p[3 * b] - ax; val uy = p[3 * b + 1] - ay; val uz = p[3 * b + 2] - az
            val vx = p[3 * c] - ax; val vy = p[3 * c + 1] - ay; val vz = p[3 * c + 2] - az
            val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
            val towardsCamera = nx * (shot.x - ax) + ny * (shot.y - ay) + nz * (shot.z - az)
            val up = if (towardsCamera < 0) -ny else ny
            return up > MIN_UP * sqrt(nx * nx + ny * ny + nz * nz)
        }
    }
}
