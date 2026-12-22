package org.orthowalk

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.random.Random

/** Ground modelled as y = a*x + b*z + c in the ARCore world frame (metres, +Y up). */
data class Plane(val a: Float, val b: Float, val c: Float) {
    fun y(x: Float, z: Float) = a * x + b * z + c
}

/**
 * Tracks the local ground plane from noisy 3D points (ARCore depth). Once found, the plane is
 * followed using only points near it, so a bench or car filling the view doesn't become "ground".
 * It moves to another surface only if that is lower, or if the current one has been out of view.
 */
class GroundEstimator(private val random: Random = Random.Default) {
    var plane: Plane? = null
        private set
    private var lowerSeen = 0
    private var unsupported = 0

    fun reset() {
        plane = null
        lowerSeen = 0
        unsupported = 0
    }

    /** [pts] is packed xyz, [n] points; the camera position bounds plausible ground heights. */
    fun update(pts: FloatArray, n: Int, camX: Float, camY: Float, camZ: Float) {
        if (n < MIN_POINTS) return
        val old = plane
        val candidate = fit(pts, n, camX, camY, camZ)
        if (old == null) {
            plane = candidate
            return
        }
        lowerSeen = if (candidate != null && candidate.y(camX, camZ) < old.y(camX, camZ) - MAX_STEP) lowerSeen + 1 else 0
        val near = (0 until n).filter { abs(pts[3 * it + 1] - old.y(pts[3 * it], pts[3 * it + 2])) < TRACK_BAND }
        unsupported = if (near.size < maxOf(MIN_POINTS, (n * 0.15f).toInt())) unsupported + 1 else 0
        if (lowerSeen >= LOWER_FRAMES || (unsupported >= LOST_FRAMES && candidate != null)) {
            plane = candidate
            lowerSeen = 0
            unsupported = 0
        } else if (unsupported == 0) {
            val fit = leastSquares(pts, near)
            if (hypot(fit.a, fit.b) > MAX_SLOPE) return
            val a = old.a + SMOOTH_SLOPE * (fit.a - old.a)
            val b = old.b + SMOOTH_SLOPE * (fit.b - old.b)
            // Blend heights where the points are, not under the camera, to avoid extrapolating slope noise.
            var mx = 0f; var mz = 0f
            for (p in near) { mx += pts[3 * p] / near.size; mz += pts[3 * p + 2] / near.size }
            val y = old.y(mx, mz) + SMOOTH * (fit.y(mx, mz) - old.y(mx, mz))
            plane = Plane(a, b, y - a * mx - b * mz)
        }
    }

    fun fit(pts: FloatArray, n: Int, camX: Float, camY: Float, camZ: Float): Plane? {
        if (n < MIN_POINTS) return null
        var best = 0
        var ba = 0f; var bb = 0f; var bc = 0f
        repeat(60) {
            val i = random.nextInt(n) * 3
            val j = random.nextInt(n) * 3
            val k = random.nextInt(n) * 3
            val ux = pts[j] - pts[i]; val uy = pts[j + 1] - pts[i + 1]; val uz = pts[j + 2] - pts[i + 2]
            val vx = pts[k] - pts[i]; val vy = pts[k + 1] - pts[i + 1]; val vz = pts[k + 2] - pts[i + 2]
            val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len < 1e-4f || abs(ny) / len < MIN_UP) return@repeat
            val a = -nx / ny; val b = -nz / ny
            val c = pts[i + 1] - a * pts[i] - b * pts[i + 2]
            if (camY - (a * camX + b * camZ + c) !in MIN_HEIGHT..MAX_HEIGHT) return@repeat
            var count = 0
            for (p in 0 until n) {
                if (abs(pts[3 * p + 1] - a * pts[3 * p] - b * pts[3 * p + 2] - c) < INLIER) count++
            }
            if (count > best) { best = count; ba = a; bb = b; bc = c }
        }
        if (best < n * 0.4f || best < MIN_POINTS) return null
        return leastSquares(pts, (0 until n).filter {
            abs(pts[3 * it + 1] - ba * pts[3 * it] - bb * pts[3 * it + 2] - bc) < INLIER
        })
    }

    /** Centred on the mean for conditioning, and pulled gently towards level: gravity is well known. */
    private fun leastSquares(pts: FloatArray, use: List<Int>): Plane {
        var mx = 0.0; var my = 0.0; var mz = 0.0
        for (p in use) { mx += pts[3 * p]; my += pts[3 * p + 1]; mz += pts[3 * p + 2] }
        mx /= use.size; my /= use.size; mz /= use.size
        var xx = LEVEL_PRIOR * use.size; var zz = xx
        var xz = 0.0; var xy = 0.0; var zy = 0.0
        for (p in use) {
            val x = pts[3 * p] - mx; val y = pts[3 * p + 1] - my; val z = pts[3 * p + 2] - mz
            xx += x * x; xz += x * z; zz += z * z; xy += x * y; zy += z * y
        }
        val det = xx * zz - xz * xz
        val a = (xy * zz - zy * xz) / det
        val b = (zy * xx - xy * xz) / det
        return Plane(a.toFloat(), b.toFloat(), (my - a * mx - b * mz).toFloat())
    }

    companion object {
        const val MIN_POINTS = 20
        const val INLIER = 0.04f
        const val MIN_HEIGHT = 0.3f
        const val MAX_HEIGHT = 3f
        const val MAX_STEP = 0.12f
        const val TRACK_BAND = 0.08f
        const val SMOOTH = 0.2f
        const val SMOOTH_SLOPE = 0.05f
        const val LOWER_FRAMES = 8
        const val LOST_FRAMES = 45 // about 1.5 s
        const val LEVEL_PRIOR = 0.01 // m^2; slight against the ~0.1 m^2 spread of a normal view
        const val MAX_SLOPE = 0.27f // 15 degrees
        val MIN_UP = cos(Math.toRadians(15.0)).toFloat()
    }
}
