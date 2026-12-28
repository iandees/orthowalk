package org.orthowalk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CaptureLogTest {
    private val lines = ArrayList<JSONObject>()
    private val log = CaptureLog({ 2 }, lines::add)
    private val states get() = lines.filter { it.has("state") }.map { it.getString("state") }
    private val stats get() = lines.filter { it.has("fps") }
    private var now = 1_000_000_000L

    private fun run(frames: Int, state: String, millis: Long = 40) = repeat(frames) {
        now += millis * 1_000_000
        log.frame(now, state, depth = it % 2 == 0)
    }

    @Test fun writesEachChangeOnce() {
        run(20, "Capturing"); run(5, "Too dark"); run(20, "Capturing"); run(3, "Paused")
        assertEquals(listOf("Capturing", "Too dark", "Capturing", "Paused"), states)
        assertEquals(1_040_000_000L, lines[0].getLong("t_ns"))
    }

    @Test fun repeatedFramesDoNotChangeTheState() {
        repeat(20) { run(1, "Too dark"); now += 10_000_000; log.frame(now, null, depth = false) }
        assertEquals(listOf("Too dark"), states)
    }

    @Test fun summarizesEveryFiveSeconds() {
        run(100, "Capturing") // 4 s
        assertEquals(0, stats.size)
        log.busy(); log.noImage(); log.noImage()
        run(1, "Capturing", millis = 600)
        run(20, "Capturing")
        assertEquals(1, stats.size)
        val s = stats[0]
        assertEquals(600, s.getLong("slowest_ms"))
        assertEquals(1, s.getInt("skipped_busy")); assertEquals(2, s.getInt("skipped_no_image"))
        assertEquals(2, s.getInt("thermal"))
        assertEquals(22.0, s.getDouble("fps"), 2.0)
        assertEquals(11.0, s.getDouble("depth_fps"), 2.0)
        run(130, "Capturing")
        assertEquals(2, stats.size)
        assertEquals(0, stats[1].getInt("skipped_busy")); assertEquals(40, stats[1].getLong("slowest_ms"))
    }

    @Test fun writesTheRemainderAtTheEnd() {
        log.summarize()
        assertEquals(0, lines.size)
        run(10, "Capturing"); log.summarize()
        assertEquals(1, stats.size)
    }
}
