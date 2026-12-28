package org.orthowalk

import kotlin.math.floor
import kotlin.math.hypot

/**
 * Finds thinly covered strips while there is still time to walk along them: places on the map where one
 * photo gives way to another taken so far off that the two hardly overlap, and so are hard to line up.
 *
 * Strips over raised things are left out, as nobody can walk along those.
 *
 * Otherwise only where the photos were taken matters, which keeps it quick. On two test walks this found about
 * 60% of the badly tied seams, and half of what it found was badly tied.
 */
class Gaps {
    /** What there is to show: [points] are the x, z centres of the squares in the strips, [count] the number of strips. */
    class Found(val points: FloatArray, val count: Int)

    private class Chunk {
        val quality = FloatArray(CHUNK * CHUNK)
        val photo = IntArray(CHUNK * CHUNK) { -1 }
        val raised = BooleanArray(CHUNK * CHUNK)
    }

    /** Adds up how far what a photo saw in one square stands above the ground. */
    private class Heights { var sum = 0f; var count = 0 }

    private val chunks = HashMap<Long, Chunk>()
    private val at = ArrayList<FloatArray>()

    @Volatile var found = Found(FloatArray(0), 0)
        private set

    /** Takes note of a saved photo, and of the ground it covers. Not on the GL thread: it takes a few milliseconds. */
    @Synchronized fun add(shot: Shot, mesh: SurfaceMesh) {
        val n = at.size
        at.add(floatArrayOf(shot.x, shot.z))
        val squares = HashMap<Long, Heights>()
        var last = Long.MIN_VALUE; var heights = Heights()
        val v = mesh.vertices
        fun sample(x: Float, y: Float, z: Float) {
            val cell = key(floor(x / CELL).toInt(), floor(z / CELL).toInt())
            if (cell != last) { heights = squares.getOrPut(cell, ::Heights); last = cell }
            heights.sum += y - shot.ground.y(x, z); heights.count++
        }
        for (t in 0 until mesh.indexCount step 3) {
            // One corner and the centre of each triangle are plenty.
            val a = 3 * mesh.indices[t]; val b = 3 * mesh.indices[t + 1]; val c = 3 * mesh.indices[t + 2]
            sample(v[a], v[a + 1], v[a + 2])
            sample((v[a] + v[b] + v[c]) / 3, (v[a + 1] + v[b + 1] + v[c + 1]) / 3, (v[a + 2] + v[b + 2] + v[c + 2]) / 3)
        }
        for ((cell, h) in squares) {
            val i = (cell shr 32).toInt(); val j = cell.toInt()
            val q = shot.quality((i + 0.5f) * CELL, (j + 0.5f) * CELL)
            val c = chunks.getOrPut(key(Math.floorDiv(i, CHUNK), Math.floorDiv(j, CHUNK)), ::Chunk)
            val k = Math.floorMod(i, CHUNK) * CHUNK + Math.floorMod(j, CHUNK)
            if (q > c.quality[k]) { c.quality[k] = q; c.photo[k] = n; c.raised[k] = h.sum / h.count > RAISED }
        }
        found = find()
    }

    /** The photo the map shows in a square, or -1 if there is none or nobody could walk there. */
    private fun photo(i: Int, j: Int): Int {
        val c = chunks[key(Math.floorDiv(i, CHUNK), Math.floorDiv(j, CHUNK))] ?: return -1
        val k = Math.floorMod(i, CHUNK) * CHUNK + Math.floorMod(j, CHUNK)
        return if (c.raised[k]) -1 else c.photo[k]
    }

    private fun apart(a: Int, b: Int) = b >= 0 && b != a && hypot(at[a][0] - at[b][0], at[a][1] - at[b][1]) > FAR

    private fun find(): Found {
        val cells = HashSet<Long>()
        for ((k, chunk) in chunks) for (n in chunk.photo.indices) {
            val a = chunk.photo[n]
            if (a < 0 || chunk.raised[n]) continue
            val i = (k shr 32).toInt() * CHUNK + n / CHUNK; val j = k.toInt() * CHUNK + n % CHUNK
            if (apart(a, photo(i + 1, j)) || apart(a, photo(i, j + 1))) cells.add(key(i, j))
        }
        val points = ArrayList<Float>()
        var count = 0
        while (cells.isNotEmpty()) {
            val strip = arrayListOf(cells.first().also { cells.remove(it) })
            var next = 0
            while (next < strip.size) {
                val i = (strip[next] shr 32).toInt(); val j = strip[next].toInt(); next++
                for (a in i - JOIN..i + JOIN) for (b in j - JOIN..j + JOIN) key(a, b).let { if (cells.remove(it)) strip.add(it) }
            }
            if (strip.size < MIN_CELLS) continue
            count++
            for (c in strip) { points.add(((c shr 32).toInt() + 0.5f) * CELL); points.add((c.toInt() + 0.5f) * CELL) }
        }
        return Found(points.toFloatArray(), count)
    }

    private companion object {
        /** Side of the squares the ground is checked in, in metres. */
        const val CELL = 0.1f
        /** Photos taken this many metres apart share too little ground to count on. */
        const val FAR = 2.3f
        /** What stands this many metres above the ground is furniture or a hedge. Depth can be 10 cm off. */
        const val RAISED = 0.2f
        /** Squares up to this many apart belong to one strip. */
        const val JOIN = 7
        /** Shorter strips than this many squares aren't worth walking to. */
        const val MIN_CELLS = 30
        const val CHUNK = 64

        fun key(i: Int, j: Int) = i.toLong() shl 32 or (j.toLong() and 0xFFFFFFFFL)
    }
}
