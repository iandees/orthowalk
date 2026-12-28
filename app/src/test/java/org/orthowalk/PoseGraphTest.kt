package org.orthowalk

import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class PoseGraphTest {
    /** Walks 40 m out and back over 200 photos while tracking slowly drifts, with some wrong matches. */
    @Test fun undoesDriftOnAnOutAndBackWalk() {
        val n = 200
        val random = Random(3)
        val trueX = DoubleArray(n) { if (it < 100) it * 0.4 else (199 - it) * 0.4 }
        fun drift(i: Int) = Move(0.004 * i, 0.3 * sin(i / 60.0), 0.0002 * i, trueX[i], 0.0)
        val links = ArrayList<PoseGraph.Link>()
        fun link(i: Int, j: Int, wrong: Double = 0.0) {
            val a = DoubleArray(30); val b = DoubleArray(30)
            for (k in 0 until 30 step 2) {
                val x = (trueX[i] + trueX[j]) / 2 + random.nextDouble(-1.0, 1.0); val z = random.nextDouble(-1.0, 1.0)
                val p = drift(i); val q = drift(j)
                a[k] = p.x(x, z) + random.nextDouble(-.02, .02); a[k + 1] = p.z(x, z) + random.nextDouble(-.02, .02)
                b[k] = q.x(x, z) + random.nextDouble(-.02, .02) + wrong; b[k + 1] = q.z(x, z) + random.nextDouble(-.02, .02)
            }
            links.add(PoseGraph.Link(i, j, a, b))
        }
        for (i in 0 until 99) { link(i, 199 - i); link(i, i + 1) }
        for (i in 0 until 90 step 15) link(i, 190 - i, wrong = 1.0)
        val steps = DoubleArray(n - 1) { hypot(trueX[it + 1] - trueX[it], 0.0) }
        val cx = DoubleArray(n) { trueX[it] + drift(it).dx }; val cz = DoubleArray(n) { drift(it).dz }
        val moves = PoseGraph.solve(cx, cz, steps, links)
        fun gap(i: Int, fixed: Boolean): Double {
            val j = 199 - i; val x = trueX[i]
            val p = drift(i); val q = drift(j)
            var ax = p.x(x, 0.5); var az = p.z(x, 0.5); var bx = q.x(x, 0.5); var bz = q.z(x, 0.5)
            if (fixed) {
                moves[i].let { m -> val t = m.x(ax, az); az = m.z(ax, az); ax = t }
                moves[j].let { m -> val t = m.x(bx, bz); bz = m.z(bx, bz); bx = t }
            }
            return hypot(ax - bx, az - bz)
        }
        assertTrue((0 until 95).maxOf { gap(it, false) } > 0.5)
        val worst = (0 until 95).maxOf { gap(it, true) }
        assertTrue("worst $worst", worst < 0.05)
        assertEquals(0.0, hypot(moves[0].dx, moves[0].dz), 1e-3)
    }

    @Test fun movingAShotMovesWhatItSees() {
        val shot = Shot(
            floatArrayOf(1f, 0f, 0f, 0f, 0.6f, -0.8f, 0f, 0.8f, 0.6f), 2f, 1.5f, 1f, 1000f, 1000f, 500f, 500f, 1000f, 1000f,
            FloatArray(3), FloatArray(3), Plane(0.05f, -0.03f, 0.1f)
        )
        val move = Move(0.3, -0.2, 0.1, 2.5, 0.0)
        val before = shot.groundAt(620f, 400f)!!; val after = move.apply(shot).groundAt(620f, 400f)!!
        assertEquals(move.x(before[0].toDouble(), before[1].toDouble()), after[0].toDouble(), 1e-4)
        assertEquals(move.z(before[0].toDouble(), before[1].toDouble()), after[1].toDouble(), 1e-4)
    }

    @Test fun aFewOverconfidentFixesDoNotDragTheMap() {
        val truth = Alignment(LocalFrame(45.0, -93.0), 0.4, 0.0, 0.0, 1, 0.0)
        val aligner = GeoAligner()
        for (i in 0 until 600) {
            val x = 20 * sin(i / 50.0); val z = 20 * sin(i / 70.0)
            val bad = i % 60 == 0 // 10 fixes, 4 m off, claiming half a metre
            val e = truth.frame.east(truth.lon(x, z)) + if (bad) 4.0 else 0.0
            aligner.addFix(GeoAligner.Fix(x, z, truth.lat(x, z), truth.frame.lon(e), if (bad) 0.5 else 5.0, i * 1000L))
        }
        val a = aligner.solve()!!
        val off = truth.frame.east(a.lon(0.0, 0.0)) - truth.frame.east(truth.lon(0.0, 0.0))
        assertTrue("off by $off m", kotlin.math.abs(off) < 0.25)
    }

    @Test fun turningTheTrackTurnsTheAlignmentToMatch() {
        fun fixes(a: GeoAligner, move: Move?) {
            for (i in 0..20) {
                val x = i * 2.0; val z = if (i > 10) 15.0 else 0.0
                // Fixes are where the corrected walk really is: 0.4 rad from the true AR axes.
                val rx = move?.x(x, z) ?: x; val rz = move?.z(x, z) ?: z
                val truth = Alignment(LocalFrame(45.0, -93.0), 0.4, 5.0, 6.0, 1, 0.0)
                a.addFix(GeoAligner.Fix(x, z, truth.lat(rx, rz), truth.lon(rx, rz), 1.0, i * 1000L))
            }
        }
        val move = Move(1.0, 2.0, 0.2, 3.0, 4.0)
        val aligner = GeoAligner().also { fixes(it, move) }
        // Before correction the AR axes looked turned the other way, and so did the compass result.
        assertEquals(0.4 - 0.2, aligner.solve()!!.yaw, 1e-6)
        aligner.addCompassYaw(0.4 - 0.2)
        val corrected = aligner.corrected(Track(longArrayOf(0, 20000), listOf(move, move))).solve()!!
        assertEquals(0.4, corrected.yaw, 1e-6)
        assertEquals(5.0, corrected.te - corrected.frame.let { LocalFrame(45.0, -93.0).east(it.lon0) } * -1, 0.01)
    }

    @Test fun aMarkedPointPullsADriftedWalkTogether() {
        // Out and back along a line. The return is recorded 50 cm to the side, and no photos match.
        val n = 100
        val cx = DoubleArray(n) { 0.2 * if (it < 50) it else 99 - it }
        val cz = DoubleArray(n) { if (it < 50) 0.0 else 0.5 }
        val steps = DoubleArray(n - 1) { 0.2 }
        val tie = PoseGraph.Link(0, 99, doubleArrayOf(0.0, 1.0), doubleArrayOf(0.0, 1.5), sigma = 0.12)
        val moves = PoseGraph.solve(cx, cz, steps, listOf(tie))
        val apart = moves[99].z(0.0, 1.5) - moves[0].z(0.0, 1.0)
        assertTrue("still $apart apart", kotlin.math.abs(apart) < 0.25)
    }

    private fun tippedShot() = Shot(
        floatArrayOf(1f, 0f, 0f, 0f, 0.6f, -0.8f, 0f, 0.8f, 0.6f), 2f, 1.5f, 1f, 1000f, 1000f, 500f, 500f, 1000f, 1000f,
        FloatArray(3), FloatArray(3), Plane(0.05f, -0.03f, 0.1f)
    )

    @Test fun tippingAShotMovesWhatItSees() {
        val shot = tippedShot()
        val move = Move(0.3, -0.2, 0.1, 2.5, 0.0, 0.02, -0.015, 0.05)
        for ((u, v) in listOf(500f to 500f, 620f to 400f, 100f to 900f)) {
            val before = shot.groundAt(u, v)!!; val after = move.apply(shot).groundAt(u, v)!!
            val want = move.ground(View(shot), before[0].toDouble(), before[1].toDouble())
            assertEquals(want[0], after[0].toDouble(), 1e-4)
            assertEquals(want[1], after[1].toDouble(), 1e-4)
        }
    }

    @Test fun aPinOnTheGroundStaysOnWhatItMarked() {
        val shot = tippedShot()
        val move = Move(0.3, -0.2, 0.1, 2.5, 0.0, 0.02, -0.015, 0.05)
        val at = shot.groundAt(620f, 400f)!!
        val d = floatArrayOf(at[0] - shot.x, shot.ground.y(at[0], at[1]) - shot.y, at[1] - shot.z)
        val range = kotlin.math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
        val look = Sighting(floatArrayOf(shot.x, shot.y, shot.z), FloatArray(3) { d[it] / range }, range, 0.05f)
        val moved = move.apply(look, View(shot))
        val want = move.apply(shot).groundAt(620f, 400f)!!
        assertEquals(want[0], moved.x, 1e-3f)
        assertEquals(want[1], moved.z, 1e-3f)
    }

    /** Photos with a wrong idea of level and height, which no amount of sliding and turning can line up. */
    @Test fun undoesTiltAndHeightErrors() {
        val n = 40
        val random = Random(4)
        val views = List(n) { View(0.35 * (it % 20), 1.4, if (it < 20) 0.0 else 0.8, 0.0, 0.0, 0.0) }
        // What each photo gets wrong: applying this to a true ground point gives where the photo puts it.
        val wrong = List(n) {
            Move(0.0, 0.0, 0.0, views[it].x, views[it].z,
                random.nextDouble(-.02, .02), random.nextDouble(-.02, .02), random.nextDouble(-.04, .04))
        }
        fun seen(i: Int, x: Double, z: Double) = wrong[i].ground(views[i], x, z)
        val links = ArrayList<PoseGraph.Link>()
        for (i in 0 until n) for (j in i + 1 until n) {
            if (hypot(views[i].x - views[j].x, views[i].z - views[j].z) > 1.2) continue
            val a = DoubleArray(40); val b = DoubleArray(40)
            for (k in 0 until 40 step 2) {
                val x = (views[i].x + views[j].x) / 2 + random.nextDouble(-1.0, 1.0); val z = random.nextDouble(-0.8, 1.6)
                seen(i, x, z).copyInto(a, k); seen(j, x, z).copyInto(b, k)
            }
            links.add(PoseGraph.Link(i, j, a, b))
        }
        val cx = DoubleArray(n) { views[it].x }; val cz = DoubleArray(n) { views[it].z }
        val steps = DoubleArray(n - 1) { hypot(cx[it + 1] - cx[it], cz[it + 1] - cz[it]) }
        fun worst(moves: List<Move>, tilts: Boolean) = links.maxOf { l ->
            fun at(i: Int, p: DoubleArray, k: Int) =
                if (tilts) moves[i].ground(views[i], p[k], p[k + 1]) else doubleArrayOf(moves[i].x(p[k], p[k + 1]), moves[i].z(p[k], p[k + 1]))
            l.a.indices.step(2).maxOf { k -> val p = at(l.i, l.a, k); val q = at(l.j, l.b, k); hypot(p[0] - q[0], p[1] - q[1]) }
        }
        val flat = worst(PoseGraph.solve(cx, cz, steps, links), false)
        val tipped = worst(PoseGraph.solve(cx, cz, steps, links, views), true)
        assertTrue("sliding only: $flat", flat > 0.05)
        // Not zero: the solver prefers small corrections, so that false matches cannot tip photos over.
        assertTrue("with tilt: $tipped", tipped < 0.02)
    }
}
