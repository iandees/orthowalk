package org.orthowalk

import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.sqrt

/** A camera image and everything needed to project ground points into it. */
class Shot(
    val rotation: FloatArray, // row-major world-to-camera (OpenGL camera axes: -Z forward)
    val x: Float, val y: Float, val z: Float,
    val fx: Float, val fy: Float, val cx: Float, val cy: Float,
    val width: Float, val height: Float,
    val texU: FloatArray, val texV: FloatArray, // affine image pixel -> camera texture coordinate
    val ground: Plane,
) {
    val heightAboveGround get() = y - ground.y(x, z)

    /** 0 when the ground point isn't usefully visible, else (height / distance)^3 in (0, 1]. */
    fun quality(px: Float, pz: Float): Float {
        val dx = px - x; val dy = ground.y(px, pz) - y; val dz = pz - z
        val depth = -(rotation[6] * dx + rotation[7] * dy + rotation[8] * dz)
        if (depth < 0.1f) return 0f
        val u = cx + fx * (rotation[0] * dx + rotation[1] * dy + rotation[2] * dz) / depth
        val v = cy - fy * (rotation[3] * dx + rotation[4] * dy + rotation[5] * dz) / depth
        if (u < 0 || v < 0 || u > width || v > height) return 0f
        val c = heightAboveGround / sqrt(dx * dx + dy * dy + dz * dz)
        return if (c < MIN_COS) 0f else c * c * c
    }

    /** World direction through an image pixel, scaled so its length along the camera axis is 1. */
    fun ray(u: Float, v: Float, out: FloatArray) {
        val a = (u - cx) / fx; val b = -(v - cy) / fy
        for (k in 0..2) out[k] = rotation[k] * a + rotation[3 + k] * b - rotation[6 + k]
    }

    /** Depth at which a [ray] meets the ground, or null if it is near or above the horizon. */
    fun groundDepth(dir: FloatArray): Float? {
        val down = ground.a * dir[0] + ground.b * dir[2] - dir[1]
        return if (down < 0.05f) null else heightAboveGround / down
    }

    /** Where the ray through an image pixel meets the ground plane, as (x, z). */
    fun groundAt(u: Float, v: Float): FloatArray? {
        val dir = FloatArray(3).also { ray(u, v, it) }
        val t = groundDepth(dir) ?: return null
        return floatArrayOf(x + t * dir[0], z + t * dir[2])
    }

    companion object { const val MIN_COS = 0.42f } // up to ~65 degrees off vertical
}

/**
 * The mosaic: ground tiles held as GPU textures. Alpha stores view quality, and a depth buffer
 * holding (1 - quality) makes the GPU keep the best-ever view of every pixel. Draws from the
 * live camera, or from ordinary textures if [photos] is set. GL thread only.
 */
class Mosaic(private val photos: Boolean = false) {
    private class Tile(val texture: Int, val depth: Int, val fbo: Int) { var dirty = false }

    private val tiles = LinkedHashMap<TileKey, Tile>()
    private val cells = HashSet<Long>()
    private lateinit var capture: Program
    private lateinit var restore: Program
    private lateinit var view: Program
    private var vertexBuffer = floatBuffer(0)
    private var indexBuffer = intBuffer(0)
    private val pixels = ByteBuffer.allocateDirect(BYTES).order(ByteOrder.nativeOrder())

    val coveredSquareMeters get() = cells.size * CELL * CELL

    fun createGl() {
        tiles.clear() // Names from a lost context are already gone.
        capture = Program(CAPTURE_VERTEX, if (photos) CAPTURE_PHOTO else CAPTURE)
        restore = Program(QUAD, RESTORE)
        view = Program(VIEW_VERTEX, VIEW)
    }

    fun add(shot: Shot, mesh: SurfaceMesh, cameraTexture: Int, store: CaptureStore) {
        val touched = LinkedHashSet<TileKey>()
        var last = Long.MIN_VALUE
        mesh.forEachSample { x, z ->
            val cell = floor(x / CELL).toLong() shl 32 or (floor(z / CELL).toLong() and 0xFFFFFFFFL)
            if (cell != last) {
                cells.add(cell)
                last = cell
            }
            val i = TileKey.index(x); val j = TileKey.index(z)
            if (touched.none { it.i == i && it.j == j }) touched.add(TileKey(i, j))
        }
        if (touched.isEmpty()) return
        val targets = touched.map { it to (tiles[it] ?: load(it, store)) }

        glDisable(GL_BLEND)
        glEnable(GL_DEPTH_TEST)
        glDepthFunc(GL_LESS)
        glDepthMask(true)
        glViewport(0, 0, TileKey.PX, TileKey.PX)
        capture.use()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(if (photos) GL_TEXTURE_2D else GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        glUniform1i(capture.u("uCam"), 0)
        glUniformMatrix3fv(capture.u("uRot"), 1, true, shot.rotation, 0)
        glUniform3f(capture.u("uPos"), shot.x, shot.y, shot.z)
        glUniform3f(capture.u("uPlane"), shot.ground.a, shot.ground.b, shot.ground.c)
        glUniform4f(capture.u("uK"), shot.fx, shot.fy, shot.cx, shot.cy)
        glUniform2f(capture.u("uSize"), shot.width, shot.height)
        glUniform3fv(capture.u("uTexU"), 1, shot.texU, 0)
        glUniform3fv(capture.u("uTexV"), 1, shot.texV, 0)
        glUniform1f(capture.u("uMinCos"), Shot.MIN_COS)
        if (vertexBuffer.capacity() < mesh.vertices.size) vertexBuffer = floatBuffer(mesh.vertices.size)
        if (indexBuffer.capacity() < mesh.indexCount) indexBuffer = intBuffer(mesh.indices.size)
        vertexBuffer.load(mesh.vertices)
        indexBuffer.clear()
        indexBuffer.put(mesh.indices, 0, mesh.indexCount).flip()
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, vertexBuffer)
        for ((key, tile) in targets) {
            glBindFramebuffer(GL_FRAMEBUFFER, tile.fbo)
            glUniform3f(capture.u("uTile"), key.i * TileKey.METERS, key.j * TileKey.METERS, TileKey.METERS)
            glDrawElements(GL_TRIANGLES, mesh.indexCount, GL_UNSIGNED_INT, indexBuffer)
            tile.dirty = true
        }
        glDisableVertexAttribArray(0)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glDisable(GL_DEPTH_TEST)
        for ((_, tile) in targets) {
            glBindTexture(GL_TEXTURE_2D, tile.texture)
            glGenerateMipmap(GL_TEXTURE_2D)
        }
        evict(shot, touched, store)
    }

    /** Draws all resident tiles on the ground; [tint] shows quality (orange to green) instead of pixels. */
    fun draw(matrix: FloatArray, ground: Plane, tint: Boolean) {
        if (tiles.isEmpty()) return
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        view.use()
        glUniformMatrix4fv(view.u("uMatrix"), 1, false, matrix, 0)
        glUniform3f(view.u("uPlane"), ground.a, ground.b, ground.c)
        glUniform1i(view.u("uTint"), if (tint) 1 else 0)
        glUniform1i(view.u("uTex"), 0)
        glActiveTexture(GL_TEXTURE0)
        for ((key, tile) in tiles) {
            glBindTexture(GL_TEXTURE_2D, tile.texture)
            glUniform3f(view.u("uTile"), key.i * TileKey.METERS, key.j * TileKey.METERS, TileKey.METERS)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
        glDisable(GL_BLEND)
    }

    /** Hands every changed tile to the store. */
    fun flush(store: CaptureStore) {
        for ((key, tile) in tiles) save(key, tile, store)
    }

    fun clear() {
        tiles.values.forEach(::delete)
        tiles.clear()
        cells.clear()
    }

    private fun save(key: TileKey, tile: Tile, store: CaptureStore) {
        if (!tile.dirty) return
        glBindFramebuffer(GL_FRAMEBUFFER, tile.fbo)
        pixels.clear()
        glReadPixels(0, 0, TileKey.PX, TileKey.PX, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        store.saveTile(key, ByteArray(BYTES).also { pixels.rewind(); pixels.get(it) })
        tile.dirty = false
    }

    private fun evict(shot: Shot, keep: Set<TileKey>, store: CaptureStore) {
        if (tiles.size <= MAX_TILES) return
        fun distance(k: TileKey): Float {
            val dx = (k.i + .5f) * TileKey.METERS - shot.x; val dz = (k.j + .5f) * TileKey.METERS - shot.z
            return dx * dx + dz * dz
        }
        for (key in tiles.keys.filter { it !in keep }.sortedByDescending(::distance).take(tiles.size - MAX_TILES)) {
            val tile = tiles.remove(key)!!
            save(key, tile, store)
            delete(tile)
        }
    }

    private fun delete(t: Tile) {
        glDeleteTextures(2, intArrayOf(t.texture, t.depth), 0)
        glDeleteFramebuffers(1, intArrayOf(t.fbo), 0)
    }

    private fun load(key: TileKey, store: CaptureStore): Tile {
        val tex = IntArray(2)
        val fbo = IntArray(1)
        glGenTextures(2, tex, 0)
        glGenFramebuffers(1, fbo, 0)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, tex[0])
        glTexStorage2D(GL_TEXTURE_2D, 7, GL_RGBA8, TileKey.PX, TileKey.PX)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glBindTexture(GL_TEXTURE_2D, tex[1])
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_DEPTH_COMPONENT16, TileKey.PX, TileKey.PX)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[0], 0)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, tex[1], 0)
        val status = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        check(status == GL_FRAMEBUFFER_COMPLETE) { "Tile framebuffer incomplete: $status" }
        glDepthMask(true)
        glClearColor(0f, 0f, 0f, 0f)
        glClearDepthf(1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        store.loadTile(key)?.let { upload(it) }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        return Tile(tex[0], tex[1], fbo[0]).also { tiles[key] = it }
    }

    /** Draws saved pixels into the bound tile framebuffer, rebuilding depth from alpha. */
    private fun upload(data: ByteArray) {
        val tmp = IntArray(1)
        glGenTextures(1, tmp, 0)
        glBindTexture(GL_TEXTURE_2D, tmp[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        pixels.clear(); pixels.put(data); pixels.flip()
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, TileKey.PX, TileKey.PX, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        glDisable(GL_BLEND)
        glEnable(GL_DEPTH_TEST)
        glDepthFunc(GL_LESS)
        glViewport(0, 0, TileKey.PX, TileKey.PX)
        restore.use()
        glUniform1i(restore.u("uTex"), 0)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisable(GL_DEPTH_TEST)
        glDeleteTextures(1, tmp, 0)
    }

    companion object {
        const val BYTES = TileKey.PX * TileKey.PX * 4
        const val MAX_TILES = 128 // about 200 MB of GPU memory
        const val CELL = 0.1f

        const val QUAD = """#version 300 es
out vec2 vUv;
void main() {
  vUv = vec2(gl_VertexID & 1, gl_VertexID >> 1);
  gl_Position = vec4(vUv * 2.0 - 1.0, 0.0, 1.0);
}"""

        // Looks straight down on the mesh. vPos is relative to the camera to keep float precision.
        const val CAPTURE_VERTEX = """#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
uniform vec3 uTile, uPos, uPlane;
out vec3 vPos;
out float vHeight;
void main() {
  vPos = aPos - uPos;
  vHeight = aPos.y - (uPlane.x * aPos.x + uPlane.y * aPos.z + uPlane.z);
  gl_Position = vec4((aPos.xz - uTile.xy) / uTile.z * 2.0 - 1.0, 0.0, 1.0);
}"""

        // The camera sees ~1 mm of ground per pixel, so average 4x4 samples per 1 cm mosaic pixel.
        // Raised surfaces get a quality bonus: from above, a bench seat hides the ground under it.
        const val CAPTURE = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCam;
uniform mat3 uRot;
uniform vec3 uTexU, uTexV;
uniform vec4 uK;
uniform vec2 uSize;
uniform float uMinCos;
in vec3 vPos;
in float vHeight;
out vec4 outColor;
vec2 project(vec3 d, out float depth) {
  vec3 c = uRot * d;
  depth = -c.z;
  return vec2(uK.z + uK.x * c.x / depth, uK.w - uK.y * c.y / depth);
}
void main() {
  vec3 across = dFdx(vPos), along = dFdy(vPos);
  float depth;
  vec2 p = project(vPos, depth);
  if (depth < 0.1) discard;
  vec2 edge = min(p, uSize - p) / uSize;
  float border = min(edge.x, edge.y);
  float c = -vPos.y / length(vPos);
  if (border < 0.01 || c < uMinCos) discard;
  float bonus = 1.0 + 0.7 * smoothstep(0.06, 0.15, vHeight);
  float q = clamp(c * c * c * (0.6 + 0.4 * smoothstep(0.0, 0.15, border)) * bonus, 0.02, 1.0);
  gl_FragDepth = 1.0 - q;
  vec3 sum = vec3(0.0);
  for (int i = 0; i < 16; i++) {
    vec2 o = (vec2(i & 3, i >> 2) - 1.5) / 4.0;
    float unused;
    vec3 s = vec3(project(vPos + o.x * across + o.y * along, unused), 1.0);
    sum += texture(uCam, vec2(dot(uTexU, s), dot(uTexV, s))).rgb;
  }
  outColor = vec4(sum / 16.0, q);
}"""

        val CAPTURE_PHOTO = CAPTURE.replace("#extension GL_OES_EGL_image_external_essl3 : require\n", "")
            .replace("samplerExternalOES", "sampler2D")

        const val RESTORE = """#version 300 es
precision highp float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 outColor;
void main() {
  outColor = texture(uTex, vUv);
  if (outColor.a == 0.0) discard;
  gl_FragDepth = 1.0 - outColor.a;
}"""

        const val VIEW_VERTEX = """#version 300 es
uniform mat4 uMatrix;
uniform vec3 uPlane, uTile;
out vec2 vUv;
void main() {
  vUv = vec2(gl_VertexID & 1, gl_VertexID >> 1);
  vec2 g = uTile.xy + vUv * uTile.z;
  gl_Position = uMatrix * vec4(g.x, uPlane.x * g.x + uPlane.y * g.y + uPlane.z, g.y, 1.0);
}"""

        const val VIEW = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
uniform int uTint;
in vec2 vUv;
out vec4 outColor;
void main() {
  vec4 t = texture(uTex, vUv);
  if (t.a < 0.01) discard;
  outColor = uTint == 1
    ? vec4(mix(vec3(1.0, 0.55, 0.1), vec3(0.2, 0.9, 0.45), smoothstep(0.1, 0.5, t.a)), 0.35)
    : vec4(t.rgb, 1.0);
}"""
    }
}
