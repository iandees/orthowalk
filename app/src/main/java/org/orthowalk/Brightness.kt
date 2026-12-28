package org.orthowalk

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Evens out exposure. The camera picks a new one for every photo, so the same ground comes out
 * brighter in one than the next. Finds a gain for each photo that makes overlapping ones agree.
 */
object Brightness {
    /** What one photo saw: [cells] of ground in ascending order, and the log of red, green and blue in each. */
    class Sample(val cells: LongArray, val log: FloatArray)

    private class Pair(val i: Int, val j: Int, val difference: DoubleArray, val weight: Double)

    private const val MIN_SHARED = 30
    /** Overlaps that vary more than this don't show the same thing, such as when something moved. */
    private const val MAX_SPREAD = 0.15
    /** Differences well beyond this (in log units) count for less. */
    private const val TYPICAL = 0.08
    /** Pull towards leaving a photo alone, relative to a full overlap. */
    private const val PRIOR = 0.05
    /** Most of the difference is exposure; white balance barely moves, and glare can look like it. */
    private const val MAX_TINT = 0.05

    /** Red, green and blue multipliers for each photo. */
    fun solve(samples: List<Sample>): List<FloatArray> {
        val n = samples.size
        if (n == 0) return emptyList()
        val pairs = ArrayList<Pair>()
        for (i in 0 until n) for (j in i + 1 until n) compare(i, j, samples[i], samples[j])?.let(pairs::add)
        val gains = Array(3) { channel -> solve(n, pairs, channel) }
        val mean = DoubleArray(n) { (gains[0][it] + gains[1][it] + gains[2][it]) / 3 }
        return List(n) { i -> FloatArray(3) { exp(mean[i] + (gains[it][i] - mean[i]).coerceIn(-MAX_TINT, MAX_TINT)).toFloat() } }
    }

    fun log(value: Float) = ln(value.coerceAtLeast(1f))

    private fun compare(i: Int, j: Int, a: Sample, b: Sample): Pair? {
        if (a.cells.isEmpty() || b.cells.isEmpty() || a.cells.last() < b.cells.first() || b.cells.last() < a.cells.first()) return null
        val shared = ArrayList<FloatArray>()
        var p = 0; var q = 0
        while (p < a.cells.size && q < b.cells.size) {
            val x = a.cells[p]; val y = b.cells[q]
            if (x == y) shared.add(FloatArray(3) { a.log[3 * p + it] - b.log[3 * q + it] })
            if (x <= y) p++
            if (y <= x) q++
        }
        if (shared.size < MIN_SHARED) return null
        val middle = DoubleArray(3) { c -> median(FloatArray(shared.size) { shared[it][c] }) }
        val spread = (0..2).sumOf { c -> median(FloatArray(shared.size) { abs(shared[it][c] - middle[c]).toFloat() }) } / 3
        if (spread > MAX_SPREAD) return null
        return Pair(i, j, middle, minOf(shared.size, 200) / 200.0)
    }

    private fun median(v: FloatArray): Double { v.sort(); return v[v.size / 2].toDouble() }

    private fun solve(n: Int, pairs: List<Pair>, channel: Int): DoubleArray {
        val gain = DoubleArray(n)
        repeat(8) {
            val weights = DoubleArray(pairs.size) {
                val p = pairs[it]
                val r = (p.difference[channel] + gain[p.i] - gain[p.j]) / TYPICAL
                p.weight / sqrt(1 + r * r)
            }
            val diagonal = DoubleArray(n) { PRIOR }
            val r = DoubleArray(n)
            for ((e, p) in pairs.withIndex()) {
                diagonal[p.i] += weights[e]; diagonal[p.j] += weights[e]
                r[p.i] -= weights[e] * p.difference[channel]; r[p.j] += weights[e] * p.difference[channel]
            }
            // Conjugate gradients from zero, scaled by the diagonal.
            gain.fill(0.0)
            val z = DoubleArray(n) { r[it] / diagonal[it] }
            val d = z.copyOf(); val ad = DoubleArray(n)
            var rz = (0 until n).sumOf { r[it] * z[it] }
            val target = rz * 1e-12
            for (iteration in 0 until 2 * n + 20) {
                if (rz <= target || rz == 0.0) break
                for (i in 0 until n) ad[i] = diagonal[i] * d[i]
                for ((e, p) in pairs.withIndex()) { ad[p.i] -= weights[e] * d[p.j]; ad[p.j] -= weights[e] * d[p.i] }
                val alpha = rz / (0 until n).sumOf { d[it] * ad[it] }
                for (i in 0 until n) { gain[i] += alpha * d[i]; r[i] -= alpha * ad[i]; z[i] = r[i] / diagonal[i] }
                val next = (0 until n).sumOf { r[it] * z[it] }
                for (i in 0 until n) d[i] = z[i] + next / rz * d[i]
                rz = next
            }
        }
        val mean = gain.average()
        return DoubleArray(n) { gain[it] - mean }
    }
}
