package org.orthowalk

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Small-area east/north metres around an origin, on the WGS84 ellipsoid. */
class LocalFrame(val lat0: Double, val lon0: Double) {
    private val s = sin(Math.toRadians(lat0))
    private val w = 1 - E2 * s * s
    private val mPerLat = Math.toRadians(1.0) * A * (1 - E2) / (w * sqrt(w))
    private val mPerLon = Math.toRadians(1.0) * A / sqrt(w) * cos(Math.toRadians(lat0))

    fun east(lon: Double) = (lon - lon0) * mPerLon
    fun north(lat: Double) = (lat - lat0) * mPerLat
    fun lon(east: Double) = lon0 + east / mPerLon
    fun lat(north: Double) = lat0 + north / mPerLat

    companion object {
        const val A = 6378137.0
        const val E2 = 0.00669437999014
    }
}

object Mercator {
    private const val R = 6378137.0
    fun x(lon: Double) = R * Math.toRadians(lon)
    fun y(lat: Double) = R * ln(tan(PI / 4 + Math.toRadians(lat) / 2))
    fun lon(x: Double) = Math.toDegrees(x / R)
    fun lat(y: Double) = Math.toDegrees(2 * atan(exp(y / R)) - PI / 2)
}

/**
 * Maps ARCore world (x, z) to geographic coordinates: (e, n) = scale * Rot(yaw) * (x, -z) + (te, tn).
 * The scale stays 1 unless the map is lined up with imagery by hand.
 */
data class Alignment(
    val frame: LocalFrame,
    val yaw: Double,
    val te: Double,
    val tn: Double,
    val fixes: Int,
    val rmsMeters: Double,
    val scale: Double = 1.0,
) {
    private val c = cos(yaw)
    private val s = sin(yaw)

    fun lon(x: Double, z: Double) = frame.lon(scale * (c * x + s * z) + te)
    fun lat(x: Double, z: Double) = frame.lat(scale * (s * x - c * z) + tn)
    fun arX(e: Double, n: Double) = (c * (e - te) + s * (n - tn)) / scale
    fun arZ(e: Double, n: Double) = (s * (e - te) - c * (n - tn)) / scale
}

/**
 * Fits the ARCore track to GPS fixes (rotation + translation, scale fixed at 1). GPS error is
 * strongly correlated over tens of seconds, so on short walks it says little about rotation; the
 * averaged compass heading acts as a prior and GPS takes over as the walk gets longer.
 */
class GeoAligner {
    data class Fix(val x: Double, val z: Double, val lat: Double, val lon: Double, val accuracy: Double, val t: Long = 0)

    private val fixes = ArrayList<Fix>()
    private var sinSum = 0.0
    private var cosSum = 0.0
    private var compassCount = 0

    @get:Synchronized
    val fixCount get() = fixes.size

    @get:Synchronized
    val hasCompass get() = compassCount > 0

    @Synchronized
    fun reset() {
        fixes.clear()
        sinSum = 0.0; cosSum = 0.0; compassCount = 0
    }

    @Synchronized
    fun addFix(fix: Fix) { fixes.add(fix) }

    /** A copy with the walked path corrected for tracking drift. */
    @Synchronized
    fun corrected(track: Track): GeoAligner {
        val out = GeoAligner()
        for (f in fixes) {
            val (x, z) = track.place(f.t, f.x, f.z)
            out.fixes.add(f.copy(x = x, z = z))
        }
        // Turning the AR world by some angle in (x, z) adds that angle to its yaw.
        val c = cos(track.meanTurn); val s = sin(track.meanTurn)
        out.sinSum = sinSum * c + cosSum * s
        out.cosSum = cosSum * c - sinSum * s
        out.compassCount = compassCount
        return out
    }

    /** One estimate of the AR-to-east/north yaw (radians, counter-clockwise, true north). */
    @Synchronized
    fun addCompassYaw(yaw: Double) {
        sinSum += sin(yaw); cosSum += cos(yaw); compassCount++
    }

    @Synchronized
    fun solve(): Alignment? {
        if (fixes.isEmpty()) return null
        val frame = LocalFrame(fixes[0].lat, fixes[0].lon)
        var sw = 0.0; var mx = 0.0; var my = 0.0; var me = 0.0; var mn = 0.0
        fun weight(f: Fix) = f.accuracy.coerceAtLeast(BEST_ACCURACY).let { GPS_INDEPENDENCE / (it * it) }
        for (f in fixes) {
            val w = weight(f)
            sw += w; mx += w * f.x; my -= w * f.z
            me += w * frame.east(f.lon); mn += w * frame.north(f.lat)
        }
        mx /= sw; my /= sw; me /= sw; mn /= sw
        // Residual cost as a function of yaw is const - 2 * (p*cos + q*sin).
        var p = 0.0; var q = 0.0; var spread = 0.0
        for (f in fixes) {
            val w = weight(f)
            val x = f.x - mx; val y = -f.z - my
            val e = frame.east(f.lon) - me; val n = frame.north(f.lat) - mn
            p += w * (x * e + y * n); q += w * (x * n - y * e)
            spread = maxOf(spread, hypot(x, y))
        }
        val yaw = when {
            compassCount > 0 -> {
                val prior = atan2(sinSum, cosSum)
                minimize { t ->
                    val d = wrap(t - prior)
                    -2 * (p * cos(t) + q * sin(t)) + d * d / (COMPASS_SIGMA * COMPASS_SIGMA)
                }
            }
            spread > 5 -> atan2(q, p)
            else -> return null // No way to know which way is north.
        }
        val c = cos(yaw); val s = sin(yaw)
        val te = me - (c * mx - s * my)
        val tn = mn - (s * mx + c * my)
        var sq = 0.0
        for (f in fixes) {
            val de = c * f.x + s * f.z + te - frame.east(f.lon)
            val dn = s * f.x - c * f.z + tn - frame.north(f.lat)
            sq += de * de + dn * dn
        }
        return Alignment(frame, yaw, te, tn, fixes.size, sqrt(sq / fixes.size))
    }

    /** Coarse scan then local refinement; the cost can have two minima, so no plain descent. */
    private fun minimize(cost: (Double) -> Double): Double {
        var best = 0.0
        var step = Math.toRadians(2.0)
        var bestCost = Double.MAX_VALUE
        for (i in 0 until 180) cost(i * step).let { if (it < bestCost) { bestCost = it; best = i * step } }
        while (step > 1e-6) {
            step /= 2
            for (t in doubleArrayOf(best - step, best + step)) {
                val v = cost(t)
                if (v < bestCost) { bestCost = v; best = t }
            }
        }
        return wrap(best)
    }

    companion object {
        /** Treat ten 1 Hz fixes as about one independent measurement. */
        const val GPS_INDEPENDENCE = 0.1
        /** Phones sometimes claim 0.5 m for a few fixes; believing that lets them outvote all the others. */
        const val BEST_ACCURACY = 3.0
        val COMPASS_SIGMA = Math.toRadians(10.0)

        fun wrap(a: Double): Double {
            var r = a % (2 * PI)
            if (r > PI) r -= 2 * PI
            if (r < -PI) r += 2 * PI
            return if (abs(r) == PI) PI else r
        }

        /**
         * Yaw from two row-major 3x3 rotations of the same instant: device-to-ENU (Android rotation
         * vector, magnetic north) and device-to-AR-world, plus declination in radians (east positive).
         */
        fun yawFromRotations(enuFromDevice: FloatArray, arFromDevice: FloatArray, declination: Double): Double {
            fun r(i: Int, j: Int): Double {
                var v = 0.0
                for (k in 0..2) v += enuFromDevice[3 * i + k].toDouble() * arFromDevice[3 * j + k]
                return v
            }
            return wrap(atan2(r(1, 0) + r(0, 2), r(0, 0) - r(1, 2)) - declination)
        }
    }
}
