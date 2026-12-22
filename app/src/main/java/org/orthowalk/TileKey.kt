package org.orthowalk

import kotlin.math.floor

/** A square of ground in the AR world: x in [i, i+1) * METERS, z in [j, j+1) * METERS. */
data class TileKey(val i: Int, val j: Int) {
    companion object {
        const val PX = 512
        const val METERS = 5.12f // 1 cm per pixel
        fun index(v: Double) = floor(v / METERS).toInt()
        fun index(v: Float) = floor(v / METERS).toInt()
    }
}
