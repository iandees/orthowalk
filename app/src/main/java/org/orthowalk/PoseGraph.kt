package org.orthowalk

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Where a photo was taken from, and the ground it saw. */
class View(val x: Double, val y: Double, val z: Double, val a: Double, val b: Double, val c: Double) {
    constructor(s: Shot) : this(
        s.x.toDouble(), s.y.toDouble(), s.z.toDouble(), s.ground.a.toDouble(), s.ground.b.toDouble(), s.ground.c.toDouble()
    )
}

/**
 * A small correction to a photo: tip the camera about its own position ([tiltX] and [tiltZ], radians
 * about the world axes) and raise it by [lift], then turn everything about (cx, cz) and shift it.
 */
data class Move(
    val dx: Double, val dz: Double, val turn: Double, val cx: Double, val cz: Double,
    val tiltX: Double = 0.0, val tiltZ: Double = 0.0, val lift: Double = 0.0,
) {
    private val c = cos(turn)
    private val s = sin(turn)
    private val tilt = Tilt(tiltX, tiltZ)

    /** The horizontal part alone. */
    fun x(x: Double, z: Double) = c * (x - cx) - s * (z - cz) + cx + dx
    fun z(x: Double, z: Double) = s * (x - cx) + c * (z - cz) + cz + dz

    /** Where a ground point the photo had put at (px, pz) belongs, as x, z. */
    fun ground(view: View, px: Double, pz: Double): DoubleArray {
        val out = DoubleArray(2)
        if (!tilt.ground(view, lift, px, pz, out)) { out[0] = px; out[1] = pz }
        return doubleArrayOf(x(out[0], out[1]), z(out[0], out[1]))
    }

    private fun turned(v: FloatArray, at: Int = 0): FloatArray {
        val t = tilt.apply(v[at].toDouble(), v[at + 1].toDouble(), v[at + 2].toDouble())
        return floatArrayOf((c * t[0] - s * t[2]).toFloat(), t[1].toFloat(), (s * t[0] + c * t[2]).toFloat())
    }

    fun apply(shot: Shot): Shot {
        val px = shot.x.toDouble(); val pz = shot.z.toDouble()
        val nx = x(px, pz).toFloat(); val nz = z(px, pz).toFloat()
        val g = shot.ground
        val a = (c * g.a - s * g.b).toFloat(); val b = (s * g.a + c * g.b).toFloat()
        return Shot(
            turned(shot.rotation) + turned(shot.rotation, 3) + turned(shot.rotation, 6), nx, shot.y + lift.toFloat(), nz,
            shot.fx, shot.fy, shot.cx, shot.cy, shot.width, shot.height, shot.texU, shot.texV,
            Plane(a, b, g.y(shot.x, shot.z) - a * nx - b * nz),
        )
    }

    /** Moves what was sighted in the photo taken from [view] along with it. */
    fun apply(s: Sighting, view: View): Sighting {
        val ox = s.origin[0].toDouble(); val oz = s.origin[2].toDouble()
        if (s.onMap) {
            val at = ground(view, ox, oz)
            return Sighting(
                floatArrayOf(at[0].toFloat(), s.origin[1], at[1].toFloat()), s.direction, s.range, s.rangeSigma, true, s.t, s.restart
            )
        }
        // Something on the ground must stay on it, so its range changes along with the angle.
        val tipped = tilt.apply(s.direction[0].toDouble(), s.direction[1].toDouble(), s.direction[2].toDouble())
        val before = view.a * s.direction[0] + view.b * s.direction[2] - s.direction[1]
        val after = view.a * tipped[0] + view.b * tipped[2] - tipped[1]
        val height = view.y - (view.a * view.x + view.b * view.z + view.c)
        val above = s.y - (view.a * s.x + view.b * s.z + view.c)
        val stretch = if (abs(above) < ON_GROUND && before > 0.05 && after > 0.05) (height + lift) / height * before / after else 1.0
        return Sighting(
            floatArrayOf(x(ox, oz).toFloat(), s.origin[1] + lift.toFloat(), z(ox, oz).toFloat()), turned(s.direction),
            (s.range * stretch).toFloat(), s.rangeSigma, false, s.t, s.restart,
        )
    }

    private companion object { const val ON_GROUND = 0.15 }
}

/** A rotation about a horizontal axis: ([wx], 0, [wz]) in radians. */
class Tilt(wx: Double, wz: Double) {
    private val m: DoubleArray

    init {
        val angle = hypot(wx, wz)
        m = if (angle < 1e-12) doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0) else {
            val x = wx / angle; val z = wz / angle; val c = cos(angle); val s = sin(angle); val k = 1 - c
            doubleArrayOf(c + x * x * k, -z * s, x * z * k, z * s, c, -x * s, x * z * k, x * s, c + z * z * k)
        }
    }

    fun apply(x: Double, y: Double, z: Double) = doubleArrayOf(
        m[0] * x + m[1] * y + m[2] * z, m[3] * x + m[4] * y + m[5] * z, m[6] * x + m[7] * y + m[8] * z
    )

    /**
     * Where the ray to ground point (px, pz) meets the ground once the camera is tipped and raised.
     * Returns false if it no longer does.
     */
    fun ground(v: View, lift: Double, px: Double, pz: Double, out: DoubleArray): Boolean {
        val x = px - v.x; val y = v.a * px + v.b * pz + v.c - v.y; val z = pz - v.z
        val dx = m[0] * x + m[1] * y + m[2] * z
        val dy = m[3] * x + m[4] * y + m[5] * z
        val dz = m[6] * x + m[7] * y + m[8] * z
        val down = v.a * dx + v.b * dz - dy
        if (down < 0.05) return false
        val t = (v.y + lift - (v.a * v.x + v.b * v.z + v.c)) / down
        out[0] = v.x + t * dx; out[1] = v.z + t * dz
        return true
    }
}

/** The solved move of each photo, by time. */
class Track(private val times: LongArray, val moves: List<Move>) {
    /** Mean turn, for correcting headings that were averaged over the whole walk. */
    val meanTurn get() = if (moves.isEmpty()) 0.0 else moves.sumOf { it.turn } / moves.size

    fun at(t: Long): Move = moves[times.indices.minBy { abs(times[it] - t) }]

    /** Moves a place the phone was at time [t], blending between the photos before and after. */
    fun place(t: Long, x: Double, z: Double): Pair<Double, Double> {
        val after = times.indexOfFirst { it >= t }
        if (after <= 0) return (if (after == 0) moves.first() else moves.last()).let { it.x(x, z) to it.z(x, z) }
        val a = moves[after - 1]; val b = moves[after]
        val f = (t - times[after - 1]).toDouble() / (times[after] - times[after - 1]).coerceAtLeast(1)
        return a.x(x, z) * (1 - f) + b.x(x, z) * f to a.z(x, z) * (1 - f) + b.z(x, z) * f
    }
}

/**
 * Finds the move of each photo that best lines up matched ground points, while trusting ARCore from
 * one photo to the next. Robust Gauss-Newton; the sparse system is solved by conjugate gradients.
 */
object PoseGraph {
    /** The same ground points as located by photo [i] and by photo [j], as x, z pairs. */
    class Link(
        val i: Int, val j: Int, val a: DoubleArray, val b: DoubleArray,
        /** Set for points the user marked, which are far fewer and rougher than image matches. */
        val sigma: Double? = null,
    )

    /** Unknowns per photo: shift x, shift z, turn, tilt x, tilt z, lift. */
    private const val N = 6
    private const val NN = N * N
    private const val MATCH_SIGMA = 0.03
    /** How far off ARCore's idea of level, and its height above the ground, tend to be. */
    private const val TILT_SIGMA = 0.012
    private const val LIFT_SIGMA = 0.03
    /** Matches still this far apart (metres) once solved are false, such as one paving slab taken for the next. */
    private const val FALSE_MATCH = 0.2
    /** The same for marked points: still this far apart, they were probably different things. */
    private const val FALSE_TIE = 0.4

    /**
     * [steps] are the distances walked between consecutive photos. Tilt and lift are only solved for
     * if [views] says where each photo was taken from.
     */
    fun solve(cx: DoubleArray, cz: DoubleArray, steps: DoubleArray, links: List<Link>, views: List<View>? = null): List<Move> {
        val n = cx.size
        val v = DoubleArray(N * n)
        if (n < 2 || links.isEmpty()) return List(n) { Move(0.0, 0.0, 0.0, cx[it], cz[it]) }
        val shift = DoubleArray(n - 1) { 1 / (0.01 + 0.02 * steps[it]) }
        val turn = DoubleArray(n - 1) { 1 / (0.004 + 0.004 * steps[it]) }
        val diagonal = DoubleArray(NN * n)
        val offI = IntArray(links.size + n - 1) { if (it < links.size) links[it].i else it - links.size }
        val offJ = IntArray(links.size + n - 1) { if (it < links.size) links[it].j else it - links.size + 1 }
        val off = DoubleArray(NN * offI.size)
        val rhs = DoubleArray(N * n)
        val ja = DoubleArray(N); val jb = DoubleArray(N)

        /** Adds one scalar residual that depends on photos i and j to the normal equations. */
        fun add(e: Int, residual: Double, trusted: Boolean = false) {
            // Damping keeps false matches from dragging the map. What the user marked is taken at its word.
            val w = if (trusted) 1.0 else 1 / sqrt(1 + residual * residual)
            val i = offI[e]; val j = offJ[e]
            for (p in 0 until N) {
                val wa = w * ja[p]; val wb = w * jb[p]
                rhs[N * i + p] -= wa * residual; rhs[N * j + p] -= wb * residual
                for (q in 0 until N) {
                    diagonal[NN * i + N * p + q] += wa * ja[q]
                    diagonal[NN * j + N * p + q] += wb * jb[q]
                    off[NN * e + N * p + q] += wa * jb[q]
                }
            }
        }

        /** Where photo [i] now puts a ground point, and how that changes with each unknown. */
        class Spot {
            var x = 0.0; var z = 0.0
            private val at = DoubleArray(2); private val near = DoubleArray(2)
            val jx = DoubleArray(N); val jz = DoubleArray(N)

            fun set(i: Int, tilts: Array<Tilt>, px: Double, pz: Double, marked: Boolean) {
                val o = N * i
                val c = cos(v[o + 2]); val s = sin(v[o + 2])
                jx.fill(0.0); jz.fill(0.0)
                val seen = views != null && tilts[4 * i].ground(views[i], v[o + 5], px, pz, at)
                if (!seen) { at[0] = px; at[1] = pz }
                val u = at[0] - cx[i]; val w = at[1] - cz[i]
                x = c * u - s * w + cx[i] + v[o]
                z = s * u + c * w + cz[i] + v[o + 1]
                jx[0] = 1.0; jz[1] = 1.0
                jx[2] = -s * u - c * w; jz[2] = c * u - s * w
                // A few marked points must not tip a photo over: they say where the walk drifted.
                if (!seen || marked) return
                for (k in 3 until N) {
                    val lift = v[o + 5] + if (k == 5) STEP else 0.0
                    if (!tilts[4 * i + if (k == 5) 0 else k - 2].ground(views!![i], lift, px, pz, near)) continue
                    val du = (near[0] - at[0]) / STEP; val dw = (near[1] - at[1]) / STEP
                    jx[k] = c * du - s * dw; jz[k] = s * du + c * dw
                }
            }
        }
        val from = Spot(); val to = Spot()
        val dropped = BooleanArray(links.size)
        var checked = false
        for (round in 0 until 60) {
            diagonal.fill(0.0); off.fill(0.0); rhs.fill(0.0)
            // For each photo: its tilt, and that tilt nudged about either axis.
            val tilts = Array(4 * n) {
                val o = N * (it / 4)
                Tilt(v[o + 3] + if (it % 4 == 1) STEP else 0.0, v[o + 4] + if (it % 4 == 2) STEP else 0.0)
            }
            for ((e, l) in links.withIndex()) {
                if (dropped[e]) continue
                val marked = l.sigma != null
                val weight = 1 / (l.sigma ?: (MATCH_SIGMA * sqrt(l.a.size / 2 / 6.0)))
                for (k in l.a.indices step 2) {
                    from.set(l.i, tilts, l.a[k], l.a[k + 1], marked)
                    to.set(l.j, tilts, l.b[k], l.b[k + 1], marked)
                    for (p in 0 until N) { ja[p] = weight * from.jx[p]; jb[p] = -weight * to.jx[p] }
                    add(e, weight * (from.x - to.x), marked)
                    for (p in 0 until N) { ja[p] = weight * from.jz[p]; jb[p] = -weight * to.jz[p] }
                    add(e, weight * (from.z - to.z), marked)
                }
            }
            for (i in 0 until n - 1) for (k in 0..2) {
                val weight = if (k < 2) shift[i] else turn[i]
                ja.fill(0.0); jb.fill(0.0)
                ja[k] = -weight; jb[k] = weight
                add(links.size + i, weight * (v[N * (i + 1) + k] - v[N * i + k]))
            }
            for (i in 0 until n) for (k in 3 until N) {
                val sigma = if (k < 5) TILT_SIGMA else LIFT_SIGMA
                diagonal[NN * i + (N + 1) * k] += 1 / (sigma * sigma)
                rhs[N * i + k] -= v[N * i + k] / (sigma * sigma)
            }
            for (k in 0..2) { // The first photo stays put.
                diagonal[(N + 1) * k] += 1e6
                rhs[k] -= 1e6 * v[k]
            }
            val step = conjugateGradient(n, diagonal, offI, offJ, off, rhs)
            var largest = 0.0
            for (k in v.indices) { v[k] += step[k]; largest = maxOf(largest, abs(step[k])) }
            if (largest < 1e-4 || !checked && round == 30) {
                if (checked) break
                checked = true
                val moves = moves(v, cx, cz)
                for ((e, l) in links.withIndex()) dropped[e] = error(l, moves, views) > if (l.sigma == null) FALSE_MATCH else FALSE_TIE
                if (dropped.none { it }) break
            }
        }
        check(v.all { it.isFinite() }) { "Lining up the photos did not converge" }
        return moves(v, cx, cz)
    }

    private const val STEP = 1e-5

    private fun moves(v: DoubleArray, cx: DoubleArray, cz: DoubleArray) = List(cx.size) {
        val o = N * it
        Move(v[o], v[o + 1], v[o + 2], cx[it], cz[it], v[o + 3], v[o + 4], v[o + 5])
    }

    /** Mean distance between where the two photos now put the same points. */
    private fun error(l: Link, moves: List<Move>, views: List<View>?): Double {
        fun place(i: Int, x: Double, z: Double) = moves[i].let { m ->
            if (views != null) m.ground(views[i], x, z) else doubleArrayOf(m.x(x, z), m.z(x, z))
        }
        var sum = 0.0
        for (k in l.a.indices step 2) {
            val p = place(l.i, l.a[k], l.a[k + 1]); val q = place(l.j, l.b[k], l.b[k + 1])
            sum += hypot(p[0] - q[0], p[1] - q[1])
        }
        return sum / (l.a.size / 2)
    }

    private fun conjugateGradient(
        n: Int, diagonal: DoubleArray, offI: IntArray, offJ: IntArray, off: DoubleArray, rhs: DoubleArray,
    ): DoubleArray {
        val inverse = DoubleArray(NN * n)
        for (i in 0 until n) invert(diagonal, inverse, NN * i)
        /** out += block * d, or its transpose. */
        fun multiply(m: DoubleArray, o: Int, d: DoubleArray, i: Int, out: DoubleArray, to: Int) {
            for (p in 0 until N) {
                var sum = 0.0
                for (q in 0 until N) sum += m[o + N * p + q] * d[i + q]
                out[to + p] += sum
            }
        }
        fun precondition(r: DoubleArray, out: DoubleArray) {
            out.fill(0.0)
            for (i in 0 until n) multiply(inverse, NN * i, r, N * i, out, N * i)
        }
        val x = DoubleArray(N * n); val r = rhs.copyOf(); val z = DoubleArray(N * n); val ap = DoubleArray(N * n)
        precondition(r, z)
        val d = z.copyOf()
        var rz = dot(r, z)
        val target = rz * 1e-16
        for (iteration in 0 until 2 * N * n + 50) {
            if (rz <= target || rz == 0.0) break
            ap.fill(0.0)
            for (i in 0 until n) multiply(diagonal, NN * i, d, N * i, ap, N * i)
            for (e in offI.indices) {
                val i = N * offI[e]; val j = N * offJ[e]
                multiply(off, NN * e, d, j, ap, i)
                for (p in 0 until N) {
                    val dp = d[i + p]
                    for (q in 0 until N) ap[j + q] += off[NN * e + N * p + q] * dp
                }
            }
            val alpha = rz / dot(d, ap)
            for (k in x.indices) { x[k] += alpha * d[k]; r[k] -= alpha * ap[k] }
            precondition(r, z)
            val next = dot(r, z)
            val beta = next / rz
            for (k in d.indices) d[k] = z[k] + beta * d[k]
            rz = next
        }
        return x
    }

    private fun dot(a: DoubleArray, b: DoubleArray): Double {
        var s = 0.0
        for (k in a.indices) s += a[k] * b[k]
        return s
    }

    /** Inverts one symmetric positive definite block by Gauss-Jordan elimination. */
    private fun invert(m: DoubleArray, out: DoubleArray, o: Int) {
        val a = m.copyOfRange(o, o + NN)
        for (p in 0 until N) out[o + (N + 1) * p] = 1.0
        for (p in 0 until N) {
            val scale = 1 / a[(N + 1) * p]
            for (q in 0 until N) { a[N * p + q] *= scale; out[o + N * p + q] *= scale }
            for (r in 0 until N) if (r != p) {
                val f = a[N * r + p]
                for (q in 0 until N) { a[N * r + q] -= f * a[N * p + q]; out[o + N * r + q] -= f * out[o + N * p + q] }
            }
        }
    }
}
