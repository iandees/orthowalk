package org.orthowalk

import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import org.json.JSONObject

/**
 * How the map was moved by hand to match imagery: turned (degrees clockwise) and resized about a
 * centre, then shifted by [dx], [dy]. The shift and the centre are in web-mercator metres.
 */
data class Adjustment(val dx: Double = 0.0, val dy: Double = 0.0, val turn: Double = 0.0, val scale: Double = 1.0) {
    fun move(x: Double, y: Double, cx: Double, cy: Double): Pair<Double, Double> {
        val a = -Math.toRadians(turn)
        val c = scale * cos(a); val s = scale * sin(a)
        return (cx + dx + c * (x - cx) - s * (y - cy)) to (cy + dy + s * (x - cx) + c * (y - cy))
    }

    /** The alignment that puts the mosaic where it was dragged to. */
    fun apply(a: Alignment, cx: Double, cy: Double): Alignment {
        val (x, y) = move(Mercator.x(a.lon(0.0, 0.0)), Mercator.y(a.lat(0.0, 0.0)), cx, cy)
        return a.copy(
            yaw = a.yaw - Math.toRadians(turn), scale = a.scale * scale,
            te = a.frame.east(Mercator.lon(x)), tn = a.frame.north(Mercator.lat(y)),
        )
    }

    /** Moves the points of a pins file in place. */
    fun apply(geoJson: JSONObject, cx: Double, cy: Double): JSONObject {
        val features = geoJson.getJSONArray("features")
        for (i in 0 until features.length()) {
            val point = features.getJSONObject(i).getJSONObject("geometry").getJSONArray("coordinates")
            val (x, y) = move(Mercator.x(point.getDouble(0)), Mercator.y(point.getDouble(1)), cx, cy)
            point.put(0, Mercator.lon(x)).put(1, Mercator.lat(y))
        }
        return geoJson
    }
}

/** A finished capture on disk: where GPS put it, and which tiles were exported. */
class SavedMap(val dir: File, val alignment: Alignment, val tiles: File) {
    val pinsFile get() = File(dir, "orthowalk-${dir.name}-pins.geojson")
    private val adjustmentFile get() = File(dir, "adjustment.json")

    fun write(compass: Boolean) = File(dir, "alignment.json").writeText(
        JSONObject().put("lat0", alignment.frame.lat0).put("lon0", alignment.frame.lon0)
            .put("yaw", alignment.yaw).put("te", alignment.te).put("tn", alignment.tn)
            .put("fixes", alignment.fixes).put("rms_m", alignment.rmsMeters)
            .put("compass", compass).put("tiles_in", if (tiles == dir) "." else tiles.name).toString(2)
    )

    /** Pin names and positions as longitude, latitude. */
    fun pins(): List<Triple<String, Double, Double>> {
        if (!pinsFile.exists()) return emptyList()
        val features = JSONObject(pinsFile.readText()).getJSONArray("features")
        return (0 until features.length()).map { i ->
            val f = features.getJSONObject(i)
            val point = f.getJSONObject("geometry").getJSONArray("coordinates")
            Triple(f.optJSONObject("properties")?.optString("name").orEmpty(), point.getDouble(0), point.getDouble(1))
        }
    }

    fun saveAdjustment(a: Adjustment) = adjustmentFile.writeText(
        JSONObject().put("dx", a.dx).put("dy", a.dy).put("turn", a.turn).put("scale", a.scale).toString(2)
    )

    /** What was saved last time, so that lining up again starts from there. */
    fun adjustment(): Adjustment {
        if (!adjustmentFile.exists()) return Adjustment()
        val j = JSONObject(adjustmentFile.readText())
        return Adjustment(j.getDouble("dx"), j.getDouble("dy"), j.getDouble("turn"), j.getDouble("scale"))
    }

    companion object {
        fun read(dir: File): SavedMap {
            val j = JSONObject(File(dir, "alignment.json").readText())
            val alignment = Alignment(
                LocalFrame(j.getDouble("lat0"), j.getDouble("lon0")), j.getDouble("yaw"), j.getDouble("te"),
                j.getDouble("tn"), j.getInt("fixes"), j.getDouble("rms_m"),
            )
            // Captures from before "tiles_in" was recorded used the redrawn tiles whenever they existed.
            val where = j.optString("tiles_in").ifEmpty { if (File(dir, "refined/tiles").list().isNullOrEmpty()) "." else "refined" }
            return SavedMap(dir, alignment, if (where == ".") dir else File(dir, where))
        }

        /** The newest capture under [files] that has a map. Capture folders are named by their start time. */
        fun latest(files: File?): File? = File(files, "captures").listFiles().orEmpty()
            .filter { File(it, "alignment.json").exists() }.maxByOrNull { it.name }
    }
}
