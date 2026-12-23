package org.orthowalk

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/** What a pin marks. [tags] are OSM tags; shape points such as corners have none. */
data class PinType(val label: String, val tags: Map<String, String> = emptyMap()) {
    companion object {
        val OTHER = PinType("Other")
        val PRESETS = listOf(
            PinType("Tree", mapOf("natural" to "tree")),
            PinType("Building corner"),
            PinType("Path point"),
            PinType("Bench", mapOf("amenity" to "bench")),
            PinType("Street lamp", mapOf("highway" to "street_lamp")),
            PinType("Fire hydrant", mapOf("emergency" to "fire_hydrant")),
        )
    }
}

/**
 * One look at a pin: a ray from the camera and how far along it the target seemed to be. A placement
 * on the map is a sighting from straight above, and overrides everything before it.
 */
class Sighting(
    val origin: FloatArray, val direction: FloatArray, // unit vector, AR world
    val range: Float, val rangeSigma: Float,
    val onMap: Boolean = false,
    /** When it was made, in elapsed nanoseconds. */
    val t: Long = 0,
    /** Set if this put the pin somewhere else, so earlier sightings no longer count. */
    val restart: Boolean = false,
) {
    val x get() = origin[0] + range * direction[0]
    val y get() = origin[1] + range * direction[1]
    val z get() = origin[2] + range * direction[2]

    /** Roughly how well this one sighting places its target on the ground, in metres. */
    val spread get() = if (onMap) rangeSigma else
        max(rangeSigma * hypot(direction[0], direction[2]), Pin.ANGLE_SIGMA * range + Pin.MIN_SIGMA)

    fun restarted(restart: Boolean) = Sighting(origin, direction, range, rangeSigma, onMap, t, restart)
}

/** Position in the AR world's horizontal plane, with a one-sigma radius relative to the mosaic. */
data class PinFix(val x: Float, val z: Float, val sigma: Float)

class Pin(val id: Int, var type: PinType, first: Sighting) {
    private val sightings = arrayListOf(first)
    var fix = solve(sightings)
        private set
    val y get() = sightings.last().y
    val views get() = active(sightings).size
    /** Horizontal (x, z) offsets from the pin to each place it was sighted from. */
    val viewpoints get() = active(sightings).filter { !it.onMap }.map { floatArrayOf(it.origin[0] - fix.x, it.origin[2] - fix.z) }
    val canUndo get() = sightings.size > 1

    /** Returns true if the sighting is so far off that it moves the pin instead of refining it. */
    fun add(s: Sighting): Boolean {
        val before = fix
        val alone = solve(listOf(s))
        val moved = !s.onMap && hypot(alone.x - before.x, alone.z - before.z) > MIN_JUMP && misfit(active(sightings) + s) > MAX_MISFIT
        sightings.add(if (moved) Sighting(s.origin, s.direction, s.range, s.rangeSigma, s.onMap, s.t, restart = true) else s)
        fix = solve(sightings)
        return moved
    }

    /**
     * A copy with every sighting changed by [change], which is expected to take out drift. Which
     * sightings belong together is judged again, so ones that only drift kept apart are combined.
     */
    fun map(change: (Sighting) -> Sighting): Pin {
        val changed = sightings.map { change(it).restarted(false) }
        val from = lastMisaim()
        return Pin(id, type, changed[from]).also { copy ->
            for (s in changed.drop(from + 1)) copy.add(s)
        }
    }

    /**
     * Sightings of the same thing made a while apart. Wherever they disagree, tracking has drifted
     * in between, unless the disagreement is so big that they must be of different things.
     */
    fun ties(): List<Pair<Sighting, Sighting>> {
        val usable = sightings.drop(lastMisaim()).filter { it.t > 0 && it.spread <= MAX_TIE_SPREAD }
        return usable.zipWithNext().filter { (a, b) -> hypot(a.x - b.x, a.z - b.z) <= MAX_TIE_GAP }
    }

    /** Where to start: a pin moved again right away was badly aimed, not adrift. */
    private fun lastMisaim() = (1 until sightings.size)
        .lastOrNull { sightings[it].restart && sightings[it].t - sightings[it - 1].t < MISAIM_NANOS } ?: 0

    fun undo() {
        if (!canUndo) return
        sightings.removeAt(sightings.lastIndex)
        fix = solve(sightings)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("type", type.label).put("tags", JSONObject(type.tags))
        .put("x", fix.x.toDouble()).put("z", fix.z.toDouble()).put("sigma_m", fix.sigma.toDouble())
        .put("sightings", JSONArray(sightings.map { s ->
            JSONObject().put("origin", JSONArray(s.origin.map { it.toDouble() }))
                .put("direction", JSONArray(s.direction.map { it.toDouble() }))
                .put("range", s.range.toDouble()).put("range_sigma", s.rangeSigma.toDouble()).put("on_map", s.onMap)
                .put("t_ns", s.t).put("restart", s.restart)
        }))

    companion object {
        /** Finger placement plus tracking error, in radians, and a floor in metres. */
        const val ANGLE_SIGMA = 0.012f
        const val MIN_SIGMA = 0.03f
        /** Vaguer sightings than this say nothing about drift. */
        private const val MAX_TIE_SPREAD = 0.4f
        /** Drift is rarely more than this many metres. */
        private const val MAX_TIE_GAP = 1f
        /** A pin moved within this long of the last sighting was aimed wrong. */
        const val MISAIM_NANOS = 20_000_000_000L
        /** A drag this far (metres) that also fits this badly was aimed at something else. */
        private const val MIN_JUMP = 0.4f
        private const val MAX_MISFIT = 9.0

        private fun active(all: List<Sighting>) = all.subList(max(0, all.indexOfLast { it.onMap || it.restart }), all.size)

        /**
         * Weighted least squares over each sighting's horizontal position and uncertainty. Height is
         * ignored on purpose: a trunk or corner is a vertical line, so different sightings may aim at
         * different heights on it and still cross in the same place.
         */
        fun solve(all: List<Sighting>): PinFix = fit(all).first

        /** How badly the sightings disagree: about 1 if they fit their stated errors. */
        private fun misfit(all: List<Sighting>) = fit(all).second

        private fun fit(all: List<Sighting>): Pair<PinFix, Double> {
            val use = active(all)
            var x = use[0].origin[0] + use[0].range * use[0].direction[0]
            var z = use[0].origin[2] + use[0].range * use[0].direction[2]
            var sigma = 0f
            var disagreement = 1.0
            repeat(4) { // Aiming error depends on the distance to the answer.
                var a = 0.0; var b = 0.0; var c = 0.0; var p = 0.0; var q = 0.0
                val info = use.map { s ->
                    val d = s.direction
                    val flat = hypot(d[0], d[2])
                    val away = if (flat > 0.3f) hypot(x - s.origin[0], z - s.origin[2]) / flat else s.range
                    val across = if (s.onMap) s.rangeSigma else ANGLE_SIGMA * away + MIN_SIGMA
                    val v = (across * across).toDouble(); val r = (s.rangeSigma * s.rangeSigma).toDouble() - v
                    val xx = v + r * d[0] * d[0]; val xz = r * d[0] * d[2]; val zz = v + r * d[2] * d[2]
                    val det = xx * zz - xz * xz
                    val w = doubleArrayOf(
                        zz / det, -xz / det, xx / det,
                        s.origin[0] + s.range.toDouble() * d[0], s.origin[2] + s.range.toDouble() * d[2],
                    )
                    a += w[0]; b += w[1]; c += w[2]
                    p += w[0] * w[3] + w[1] * w[4]; q += w[1] * w[3] + w[2] * w[4]
                    w
                }
                val det = a * c - b * b
                val nx = (c * p - b * q) / det; val nz = (a * q - b * p) / det
                val misfit = info.sumOf { w ->
                    val dx = w[3] - nx; val dz = w[4] - nz
                    w[0] * dx * dx + 2 * w[1] * dx * dz + w[2] * dz * dz
                }
                // Largest axis of the error ellipse, widened if the sightings disagree.
                val half = (a + c) / 2
                val spread = 1 / (half - sqrt((a - c) * (a - c) / 4 + b * b))
                if (use.size > 1) disagreement = misfit / (2 * use.size - 2)
                sigma = sqrt(spread * max(1.0, disagreement)).toFloat()
                x = nx.toFloat(); z = nz.toFloat()
            }
            return PinFix(x, z, sigma) to disagreement
        }

        fun onMap(x: Float, y: Float, z: Float, t: Long = 0) =
            Sighting(floatArrayOf(x, y + 1f, z), floatArrayOf(0f, -1f, 0f), 1f, 0.08f, onMap = true, t = t)

        /**
         * A sighting through an image pixel. Uses depth where there is any, the ground plane if the ray
         * lands on it, and otherwise a guess that only a second angle can settle.
         */
        fun look(shot: Shot, u: Float, v: Float, depth: DepthMap?, hasGround: Boolean, t: Long = 0): Sighting {
            val dir = FloatArray(3).also { shot.ray(u, v, it) }
            val length = sqrt(dir[0] * dir[0] + dir[1] * dir[1] + dir[2] * dir[2])
            val measured = depth?.at(u, v)?.takeIf { it in 0.2f..12f }
            val ground = if (hasGround) shot.groundDepth(dir)?.takeIf { it * length < 12f } else null
            val (d, sigma) = when {
                ground != null && (measured == null || kotlin.math.abs(ground - measured) < max(0.08f, 0.1f * measured)) ->
                    ground to (if (measured == null) 0.15f * ground else 0.03f + 0.01f * ground * ground)
                measured != null -> measured to 0.03f + 0.015f * measured * measured
                else -> 5f to 20f
            }
            return Sighting(
                floatArrayOf(shot.x, shot.y, shot.z), FloatArray(3) { dir[it] / length }, d * length, sigma * length, t = t
            )
        }

        fun geoJson(pins: List<Pin>, a: Alignment): JSONObject = JSONObject()
            .put("type", "FeatureCollection")
            .put("features", JSONArray(pins.map { pin ->
                val x = pin.fix.x.toDouble(); val z = pin.fix.z.toDouble()
                val properties = JSONObject(pin.type.tags)
                    .put("name", "${pin.type.label} ${pin.id}")
                    .put("orthowalk:type", pin.type.label)
                    .put("orthowalk:sightings", pin.views)
                    .put("orthowalk:error_m", Math.round(pin.fix.sigma * 100) / 100.0)
                JSONObject().put("type", "Feature").put("properties", properties).put(
                    "geometry",
                    JSONObject().put("type", "Point").put("coordinates", JSONArray(listOf(a.lon(x, z), a.lat(x, z))))
                )
            }))
    }
}
