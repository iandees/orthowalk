package org.orthowalk

import org.json.JSONObject

/**
 * Notes how a capture is going, so that holes in it can be explained later: a line whenever what the
 * app is doing changes, such as losing track or being paused, and one every few seconds on how well
 * the phone keeps up. Not thread safe.
 */
class CaptureLog(private val heat: () -> Int, private val write: (JSONObject) -> Unit) {
    private var state: String? = null
    private var since = 0L
    private var last = 0L
    private var frames = 0
    private var withDepth = 0
    private var slowest = 0L
    private var busy = 0
    private var noImage = 0

    /**
     * Called for every frame drawn, at [now] in nanoseconds. The [state] is null if the camera had
     * nothing new since the last one, which happens because the screen is faster.
     */
    fun frame(now: Long, state: String?, depth: Boolean) {
        if (state != null && state != this.state) {
            write(JSONObject().put("t_ns", now).put("state", state))
            this.state = state
        }
        if (last == 0L) { last = now; since = now; return }
        frames++
        if (depth) withDepth++
        slowest = maxOf(slowest, now - last)
        last = now
        if (now - since >= EVERY) summarize()
    }

    /** A photo was due, but earlier ones were still being saved. */
    fun busy() { busy++ }

    /** A photo was due, but the camera had no image to give. */
    fun noImage() { noImage++ }

    /** Writes down what has been counted since the last time. */
    fun summarize() {
        if (frames == 0) return
        val seconds = (last - since) / 1e9
        write(
            JSONObject().put("t_ns", last).put("fps", Math.round(10 * frames / seconds) / 10.0)
                .put("slowest_ms", slowest / 1_000_000).put("depth_fps", Math.round(10 * withDepth / seconds) / 10.0)
                .put("skipped_busy", busy).put("skipped_no_image", noImage).put("thermal", heat())
        )
        since = last; frames = 0; withDepth = 0; slowest = 0; busy = 0; noImage = 0
    }

    private companion object { const val EVERY = 5_000_000_000L }
}
