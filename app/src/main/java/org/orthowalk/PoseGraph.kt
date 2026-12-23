package org.orthowalk

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** A small horizontal move: turn about (cx, cz), then shift. Heights are left alone. */
data class Move(val dx: Double, val dz: Double, val turn: Double, val cx: Double, val cz: Double) {
    private val c = cos(turn)
    private val s = sin(turn)

    fun x(x: Double, z: Double) = c * (x - cx) - s * (z - cz) + cx + dx
    fun z(x: Double, z: Double) = s * (x - cx) + c * (z - cz) + cz + dz

    private fun turned(v: FloatArray, at: Int = 0) =
        floatArrayOf((c * v[at] - s * v[at + 2]).toFloat(), v[at + 1], (s * v[at] + c * v[at + 2]).toFloat())

    fun apply(shot: Shot): Shot {
        val px = shot.x.toDouble(); val pz = shot.z.toDouble()
        val nx = x(px, pz).toFloat(); val nz = z(px, pz).toFloat()
        val g = shot.ground
        val a = (c * g.a - s * g.b).toFloat(); val b = (s * g.a + c * g.b).toFloat()
        return Shot(
            turned(shot.rotation) + turned(shot.rotation, 3) + turned(shot.rotation, 6), nx, shot.y, nz,
            shot.fx, shot.fy, shot.cx, shot.cy, shot.width, shot.height, shot.texU, shot.texV,
            Plane(a, b, g.y(shot.x, shot.z) - a * nx - b * nz),
        )
    }

    fun apply(s: Sighting): Sighting {
        val ox = s.origin[0].toDouble(); val oz = s.origin[2].toDouble()
        return Sighting(
            floatArrayOf(x(ox, oz).toFloat(), s.origin[1], z(ox, oz).toFloat()), turned(s.direction),
            s.range, s.rangeSigma, s.onMap, s.t, s.restart,
        )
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

    private const val MATCH_SIGMA = 0.03
    /** Matches still this far apart (metres) once solved are false, such as one paving slab taken for the next. */
    private const val FALSE_MATCH = 0.2
    /** The same for marked points: still this far apart, they were probably different things. */
    private const val FALSE_TIE = 0.4

    /** [steps] are the distances walked between consecutive photos. */
    fun solve(cx: DoubleArray, cz: DoubleArray, steps: DoubleArray, links: List<Link>): List<Move> {
        val n = cx.size
        val v = DoubleArray(3 * n)
        if (n < 2 || links.isEmpty()) return List(n) { Move(0.0, 0.0, 0.0, cx[it], cz[it]) }
        val shift = DoubleArray(n - 1) { 1 / (0.01 + 0.02 * steps[it]) }
        val turn = DoubleArray(n - 1) { 1 / (0.004 + 0.004 * steps[it]) }
        val diagonal = DoubleArray(9 * n)
        val offI = IntArray(links.size + n - 1) { if (it < links.size) links[it].i else it - links.size }
        val offJ = IntArray(links.size + n - 1) { if (it < links.size) links[it].j else it - links.size + 1 }
        val off = DoubleArray(9 * offI.size)
        val rhs = DoubleArray(3 * n)
        val ja = DoubleArray(3); val jb = DoubleArray(3)

        /** Adds one scalar residual that depends on photos i and j to the normal equations. */
        fun add(e: Int, residual: Double, trusted: Boolean = false) {
            // Damping keeps false matches from dragging the map. What the user marked is taken at its word.
            val w = if (trusted) 1.0 else 1 / sqrt(1 + residual * residual)
            val i = offI[e]; val j = offJ[e]
            for (p in 0..2) {
                rhs[3 * i + p] -= w * ja[p] * residual; rhs[3 * j + p] -= w * jb[p] * residual
                for (q in 0..2) {
                    diagonal[9 * i + 3 * p + q] += w * ja[p] * ja[q]
                    diagonal[9 * j + 3 * p + q] += w * jb[p] * jb[q]
                    off[9 * e + 3 * p + q] += w * ja[p] * jb[q]
                }
            }
        }
        val dropped = BooleanArray(links.size)
        var checked = false
        for (round in 0 until 60) {
            diagonal.fill(0.0); off.fill(0.0); rhs.fill(0.0)
            for ((e, l) in links.withIndex()) {
                if (dropped[e]) continue
                val weight = 1 / (l.sigma ?: (MATCH_SIGMA * sqrt(l.a.size / 2 / 6.0)))
                val ci = cos(v[3 * l.i + 2]); val si = sin(v[3 * l.i + 2])
                val cj = cos(v[3 * l.j + 2]); val sj = sin(v[3 * l.j + 2])
                for (k in l.a.indices step 2) {
                    val ax = l.a[k] - cx[l.i]; val az = l.a[k + 1] - cz[l.i]
                    val bx = l.b[k] - cx[l.j]; val bz = l.b[k + 1] - cz[l.j]
                    val rx = ci * ax - si * az + cx[l.i] + v[3 * l.i] - (cj * bx - sj * bz + cx[l.j] + v[3 * l.j])
                    val rz = si * ax + ci * az + cz[l.i] + v[3 * l.i + 1] - (sj * bx + cj * bz + cz[l.j] + v[3 * l.j + 1])
                    ja[0] = weight; ja[1] = 0.0; ja[2] = weight * (-si * ax - ci * az)
                    jb[0] = -weight; jb[1] = 0.0; jb[2] = -weight * (-sj * bx - cj * bz)
                    add(e, weight * rx, l.sigma != null)
                    ja[0] = 0.0; ja[1] = weight; ja[2] = weight * (ci * ax - si * az)
                    jb[0] = 0.0; jb[1] = -weight; jb[2] = -weight * (cj * bx - sj * bz)
                    add(e, weight * rz, l.sigma != null)
                }
            }
            for (i in 0 until n - 1) for (k in 0..2) {
                val weight = if (k < 2) shift[i] else turn[i]
                ja.fill(0.0); jb.fill(0.0)
                ja[k] = -weight; jb[k] = weight
                add(links.size + i, weight * (v[3 * i + 3 + k] - v[3 * i + k]))
            }
            for (k in 0..2) { // The first photo stays put.
                diagonal[4 * k] += 1e6
                rhs[k] -= 1e6 * v[k]
            }
            val step = conjugateGradient(n, diagonal, offI, offJ, off, rhs)
            var largest = 0.0
            for (k in v.indices) { v[k] += step[k]; largest = maxOf(largest, abs(step[k])) }
            if (largest < 1e-4 || !checked && round == 30) {
                if (checked) break
                checked = true
                for ((e, l) in links.withIndex()) dropped[e] = error(l, v, cx, cz) > if (l.sigma == null) FALSE_MATCH else FALSE_TIE
                if (dropped.none { it }) break
            }
        }
        check(v.all { it.isFinite() }) { "Lining up the photos did not converge" }
        return List(n) { Move(v[3 * it], v[3 * it + 1], v[3 * it + 2], cx[it], cz[it]) }
    }

    /** Mean distance between where the two photos now put the same points. */
    private fun error(l: Link, v: DoubleArray, cx: DoubleArray, cz: DoubleArray): Double {
        val p = Move(v[3 * l.i], v[3 * l.i + 1], v[3 * l.i + 2], cx[l.i], cz[l.i])
        val q = Move(v[3 * l.j], v[3 * l.j + 1], v[3 * l.j + 2], cx[l.j], cz[l.j])
        var sum = 0.0
        for (k in l.a.indices step 2) {
            sum += hypot(
                p.x(l.a[k], l.a[k + 1]) - q.x(l.b[k], l.b[k + 1]), p.z(l.a[k], l.a[k + 1]) - q.z(l.b[k], l.b[k + 1])
            )
        }
        return sum / (l.a.size / 2)
    }

    private fun conjugateGradient(
        n: Int, diagonal: DoubleArray, offI: IntArray, offJ: IntArray, off: DoubleArray, rhs: DoubleArray,
    ): DoubleArray {
        val inverse = DoubleArray(9 * n)
        for (i in 0 until n) invert(diagonal, inverse, 9 * i)
        fun precondition(r: DoubleArray, out: DoubleArray) {
            for (i in 0 until n) for (p in 0..2) {
                out[3 * i + p] = inverse[9 * i + 3 * p] * r[3 * i] + inverse[9 * i + 3 * p + 1] * r[3 * i + 1] +
                    inverse[9 * i + 3 * p + 2] * r[3 * i + 2]
            }
        }
        val x = DoubleArray(3 * n); val r = rhs.copyOf(); val z = DoubleArray(3 * n); val ap = DoubleArray(3 * n)
        precondition(r, z)
        val d = z.copyOf()
        var rz = dot(r, z)
        val target = rz * 1e-16
        for (iteration in 0 until 6 * n + 50) {
            if (rz <= target || rz == 0.0) break
            for (i in 0 until n) for (p in 0..2) {
                ap[3 * i + p] = diagonal[9 * i + 3 * p] * d[3 * i] + diagonal[9 * i + 3 * p + 1] * d[3 * i + 1] +
                    diagonal[9 * i + 3 * p + 2] * d[3 * i + 2]
            }
            for (e in offI.indices) {
                val i = 3 * offI[e]; val j = 3 * offJ[e]
                for (p in 0..2) for (q in 0..2) {
                    val m = off[9 * e + 3 * p + q]
                    ap[i + p] += m * d[j + q]
                    ap[j + q] += m * d[i + p]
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

    private fun invert(m: DoubleArray, out: DoubleArray, o: Int) {
        val a = m[o]; val b = m[o + 1]; val c = m[o + 2]; val d = m[o + 4]; val e = m[o + 5]; val f = m[o + 8]
        val p = d * f - e * e; val q = c * e - b * f; val r = b * e - c * d
        val det = a * p + b * q + c * r
        out[o] = p / det; out[o + 1] = q / det; out[o + 2] = r / det
        out[o + 3] = q / det; out[o + 4] = (a * f - c * c) / det; out[o + 5] = (b * c - a * e) / det
        out[o + 6] = r / det; out[o + 7] = out[o + 5]; out[o + 8] = (a * d - b * b) / det
    }
}
