package org.orthowalk

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class BrightnessTest {
    private val random = Random(2)
    private val ground = Array(600) { FloatArray(3) { ln(random.nextDouble(60.0, 180.0)).toFloat() } }

    /** A photo of ground cells [from] to [from] + 100, with the given exposure. */
    private fun photo(from: Int, exposure: Double, moved: IntRange = IntRange.EMPTY) = Brightness.Sample(
        LongArray(100) { (from + it).toLong() },
        FloatArray(300) { k ->
            val cell = from + k / 3
            if (cell in moved) ln(random.nextDouble(20.0, 240.0)).toFloat()
            else ground[cell][k % 3] + exposure.toFloat() + random.nextDouble(-.02, .02).toFloat()
        }
    )

    @Test fun evensOutExposure() {
        val exposure = List(50) { random.nextDouble(-.25, .25) }
        // One photo in the middle has something moving across a third of it.
        val gains = Brightness.solve(List(50) { photo(it * 10, exposure[it], if (it == 25) 250..283 else IntRange.EMPTY) })
        val left = List(50) { exposure[it] + ln(gains[it][1]) }
        for (i in 1 until 50) assertTrue("photo $i: ${left[i] - left[i - 1]}", abs(left[i] - left[i - 1]) < 0.03)
        assertTrue(gains.all { g -> abs(g[0] / g[2] - 1) < 0.03 })
    }

    @Test fun leavesUnrelatedPhotosAlone() {
        val gains = Brightness.solve(listOf(photo(0, 0.2), photo(300, -0.2)))
        for (g in gains) for (c in g) assertEquals(1f, c, 1e-4f)
        assertTrue(Brightness.solve(emptyList()).isEmpty())
    }

    @Test fun limitsTint() {
        val a = photo(0, 0.0)
        val blue = Brightness.Sample(a.cells, FloatArray(300) { a.log[it] + if (it % 3 == 2) 0.6f else 0f })
        val gains = Brightness.solve(listOf(a, blue))
        for (g in gains) assertTrue(g.max() / g.min() < exp(0.101f))
    }
}
