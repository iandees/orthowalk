package org.orthowalk

import android.graphics.Bitmap
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Draws the finished map from saved photos. Every pixel takes its fine detail from the photo with the
 * best view of it, as in [Mosaic], but its broad colour from all of them, so there is no visible edge
 * where one photo gives way to another. Photos that disagree with the best one, because something moved
 * or stands above the ground, are left out of that spot's average.
 */
class Blender(private val photos: List<Photo>) {
    class Photo(
        val shot: Shot, /** Red, green and blue multipliers. */ val gain: FloatArray,
        val mesh: () -> SurfaceMesh,
        /** The image, shrunk by at least the given power of two if that is quicker. */
        val image: (Int) -> Bitmap?,
    )

    /** [color] is the best view, with quality in alpha; [broad] is that same photo's blurred colour. */
    private class Tile(val color: Int, val broad: Int, val depth: Int, val sum: Int, val best: Int, val average: Int)

    private var vertexBuffer = floatBuffer(0)
    private var indexBuffer = intBuffer(0)
    private lateinit var best: Program
    private lateinit var average: Program
    private lateinit var join: Program

    /** Needs a GL context. Leaves the tiles in [store]. */
    fun draw(store: CaptureStore, progress: (Int) -> Unit) {
        best = Program(Mosaic.CAPTURE_VERTEX, BEST)
        average = Program(Mosaic.CAPTURE_VERTEX, AVERAGE)
        join = Program(Mosaic.QUAD, JOIN)
        val texture = IntArray(1)
        glGenTextures(1, texture, 0)
        val expected = HashSet<Long>(); val drawn = HashSet<Long>()
        val batches = photos.flatMapTo(LinkedHashSet()) { near(it.shot) }.sortedWith(compareBy({ it.i }, { it.j })).chunked(BATCH)
        for ((b, batch) in batches.withIndex()) {
            val wanted = batch.toSet()
            val tiles = LinkedHashMap<TileKey, Tile>()
            val seen = photos.filter { p -> near(p.shot).any { it in wanted } }
            for (pass in 0..1) ahead(seen, { prepare(it, wanted, pass == 0) }) { i, photo, ready ->
                progress(100 * (seen.size * pass + i) / (2 * seen.size) / batches.size + 100 * b / batches.size)
                val bitmap = ready.bitmap ?: return@ahead
                load(texture[0], bitmap)
                val blur = BLUR_PIXELS * bitmap.width / photo.shot.width
                bitmap.recycle()
                draw(photo, ready.mesh, ready.touched.map { it to tiles.getOrPut(it, ::create) }, if (pass == 0) best else average, pass == 0, blur)
                // Queue up too many photos and the driver silently drops some of them (seen on a Pixel 10 Pro).
                glFinish()
                expected.addAll(ready.clear)
            }
            for ((key, tile) in tiles) {
                val pixels = finish(tile)
                store.saveTile(key, pixels)
                for (row in 0 until TileKey.PX step SQUARE) for (col in 0 until TileKey.PX step SQUARE) {
                    // Any pixel will do: at the edge of the map a square is only partly covered.
                    val any = (0 until SQUARE * SQUARE).any { pixels[((row + it / SQUARE) * TileKey.PX + col + it % SQUARE) * 4 + 3].toInt() != 0 }
                    val middle = SQUARE / 2f
                    if (any) drawn.add(square((key.i + (col + middle) / TileKey.PX) * TileKey.METERS, (key.j + (row + middle) / TileKey.PX) * TileKey.METERS))
                }
                glDeleteTextures(4, intArrayOf(tile.color, tile.broad, tile.depth, tile.sum), 0)
                glDeleteFramebuffers(2, intArrayOf(tile.best, tile.average), 0)
            }
        }
        glDeleteTextures(1, texture, 0)
        val error = glGetError()
        check(error == GL_NO_ERROR) { "GL error $error" }
        // A map with holes in it looks finished, so make sure what the photos saw really was drawn.
        val missing = expected.count { it !in drawn }
        Log.i("OrthoWalk", "$missing of ${expected.size} squares were not drawn")
        check(missing <= MAX_MISSING * expected.size) { "$missing of ${expected.size} squares were not drawn" }
        progress(100)
    }

    /** What drawing a photo needs. No [bitmap] means there is nothing to draw. [clear] are the squares it saw well. */
    private class Ready(val mesh: SurfaceMesh, val touched: List<TileKey>, val bitmap: Bitmap?, val clear: Set<Long>)

    private fun prepare(photo: Photo, wanted: Set<TileKey>, first: Boolean): Ready {
        val mesh = photo.mesh()
        val touched = touched(mesh).filter { it in wanted }
        // The second pass only needs blurred colour, so a small image will do.
        val bitmap = if (touched.isEmpty()) null else photo.image(if (first) 1 else SMALL)
        return Ready(mesh, touched, bitmap, if (first && bitmap != null) clear(photo.shot, mesh) else emptySet())
    }

    /** Prepares photos on other threads, a few ahead of the one being drawn on this one. */
    private fun ahead(photos: List<Photo>, prepare: (Photo) -> Ready, draw: (Int, Photo, Ready) -> Unit) {
        val pool = Executors.newFixedThreadPool((Runtime.getRuntime().availableProcessors() - 2).coerceIn(1, AHEAD))
        try {
            val waiting = ArrayDeque<Future<Ready>>()
            var next = 0
            for ((i, photo) in photos.withIndex()) {
                while (next < photos.size && next <= i + AHEAD) photos[next++].let { p -> waiting.add(pool.submit(Callable { prepare(p) })) }
                draw(i, photo, waiting.removeFirst().get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun clear(shot: Shot, mesh: SurfaceMesh): Set<Long> {
        val out = HashSet<Long>()
        var last = Long.MIN_VALUE // Most samples fall in the same square as the one before.
        mesh.forEachSample { x, z ->
            val at = square(x, z)
            if (at != last && (at in out || shot.quality(x, z) > CLEARLY_SEEN)) {
                out.add(at)
                last = at
            }
        }
        return out
    }

    /** Which [SQUARE] of the mosaic a place falls in. */
    private fun square(x: Float, z: Float): Long {
        val size = SQUARE * TileKey.METERS / TileKey.PX
        return Math.floor(x / size.toDouble()).toLong() shl 32 or (Math.floor(z / size.toDouble()).toLong() and 0xFFFFFFFFL)
    }

    /** Every tile the photo could reach. */
    private fun near(s: Shot): List<TileKey> {
        val out = ArrayList<TileKey>()
        for (i in TileKey.index(s.x - REACH)..TileKey.index(s.x + REACH)) {
            for (j in TileKey.index(s.z - REACH)..TileKey.index(s.z + REACH)) out.add(TileKey(i, j))
        }
        return out
    }

    private fun touched(mesh: SurfaceMesh): Set<TileKey> {
        val out = LinkedHashSet<TileKey>()
        var last: TileKey? = null
        mesh.forEachSample { x, z ->
            val i = TileKey.index(x); val j = TileKey.index(z)
            if (last?.i != i || last?.j != j) last = TileKey(i, j).also { out.add(it) }
        }
        return out
    }

    private fun load(texture: Int, bitmap: Bitmap) {
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        glGenerateMipmap(GL_TEXTURE_2D)
    }

    private fun draw(photo: Photo, mesh: SurfaceMesh, targets: List<Pair<TileKey, Tile>>, program: Program, first: Boolean, blur: Float) {
        val shot = photo.shot
        program.use()
        glUniform1i(program.u("uPhoto"), 0)
        glUniform1i(program.u("uBroad"), 1)
        glUniform3f(program.u("uGain"), photo.gain[0], photo.gain[1], photo.gain[2])
        glUniform1f(program.u("uLod"), (Math.log(blur.toDouble()) / Math.log(2.0)).toFloat())
        glUniformMatrix3fv(program.u("uRot"), 1, true, shot.rotation, 0)
        glUniform3f(program.u("uPos"), shot.x, shot.y, shot.z)
        glUniform3f(program.u("uPlane"), shot.ground.a, shot.ground.b, shot.ground.c)
        glUniform4f(program.u("uK"), shot.fx, shot.fy, shot.cx, shot.cy)
        glUniform2f(program.u("uSize"), shot.width, shot.height)
        glUniform1f(program.u("uMinCos"), Shot.MIN_COS)
        if (vertexBuffer.capacity() < mesh.vertices.size) vertexBuffer = floatBuffer(mesh.vertices.size)
        if (indexBuffer.capacity() < mesh.indexCount) indexBuffer = intBuffer(mesh.indices.size)
        vertexBuffer.load(mesh.vertices)
        indexBuffer.clear()
        indexBuffer.put(mesh.indices, 0, mesh.indexCount).flip()
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, vertexBuffer)
        val size = if (first) TileKey.PX else BROAD_PX
        glViewport(0, 0, size, size)
        if (first) {
            glDisable(GL_BLEND)
            glEnable(GL_DEPTH_TEST)
            glDepthFunc(GL_LESS)
            glDepthMask(true)
        } else {
            glDisable(GL_DEPTH_TEST)
            glEnable(GL_BLEND)
            glBlendFunc(GL_ONE, GL_ONE)
        }
        for ((key, tile) in targets) {
            glBindFramebuffer(GL_FRAMEBUFFER, if (first) tile.best else tile.average)
            if (!first) {
                glActiveTexture(GL_TEXTURE1)
                glBindTexture(GL_TEXTURE_2D, tile.broad)
            }
            glUniform3f(program.u("uTile"), key.i * TileKey.METERS, key.j * TileKey.METERS, TileKey.METERS)
            glDrawElements(GL_TRIANGLES, mesh.indexCount, GL_UNSIGNED_INT, indexBuffer)
        }
        glDisableVertexAttribArray(0)
        glDisable(GL_DEPTH_TEST)
        glDisable(GL_BLEND)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
    }

    /** Swaps the best photo's broad colour for the average one, and reads the tile back. */
    private fun finish(tile: Tile): ByteArray {
        val out = texture(GL_RGBA8, TileKey.PX, GL_NEAREST)
        val fbo = framebuffer(out)
        glViewport(0, 0, TileKey.PX, TileKey.PX)
        join.use()
        for ((unit, t) in listOf("uColor" to tile.color, "uBroad" to tile.broad, "uSum" to tile.sum).withIndex()) {
            glActiveTexture(GL_TEXTURE0 + unit)
            glBindTexture(GL_TEXTURE_2D, t.second)
            glUniform1i(join.u(t.first), unit)
        }
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        val pixels = ByteBuffer.allocateDirect(Mosaic.BYTES).order(ByteOrder.nativeOrder())
        glReadPixels(0, 0, TileKey.PX, TileKey.PX, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        glDeleteTextures(1, intArrayOf(out), 0)
        return ByteArray(Mosaic.BYTES).also { pixels.rewind(); pixels.get(it) }
    }

    private fun create(): Tile {
        val color = texture(GL_RGBA8, TileKey.PX, GL_NEAREST)
        val broad = texture(GL_RGBA8, TileKey.PX, GL_NEAREST)
        val depth = texture(GL_DEPTH_COMPONENT16, TileKey.PX, GL_NEAREST)
        val sum = texture(GL_RGBA16F, BROAD_PX, GL_LINEAR)
        return Tile(color, broad, depth, sum, framebuffer(color, broad, depth = depth), framebuffer(sum))
    }

    private fun texture(format: Int, size: Int, filter: Int): Int {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glActiveTexture(GL_TEXTURE1) // Leaves the photo bound.
        glBindTexture(GL_TEXTURE_2D, id[0])
        glTexStorage2D(GL_TEXTURE_2D, 1, format, size, size)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return id[0]
    }

    /** Leaves the new framebuffer bound and cleared. */
    private fun framebuffer(vararg colors: Int, depth: Int? = null): Int {
        val id = IntArray(1)
        glGenFramebuffers(1, id, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, id[0])
        val attachments = IntArray(colors.size) { GL_COLOR_ATTACHMENT0 + it }
        for ((i, c) in colors.withIndex()) glFramebufferTexture2D(GL_FRAMEBUFFER, attachments[i], GL_TEXTURE_2D, c, 0)
        if (depth != null) glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0)
        glDrawBuffers(colors.size, attachments, 0)
        val status = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        check(status == GL_FRAMEBUFFER_COMPLETE) { "Framebuffer incomplete: $status" }
        glDepthMask(true)
        glClearColor(0f, 0f, 0f, 0f)
        glClearDepthf(1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        return id[0]
    }

    companion object {
        /** Tiles drawn at once, at about 2.7 MB of GPU memory each. */
        private const val BATCH = 72
        /** No photo is used further than this from the camera, in metres. */
        private const val REACH = 4f
        private const val SMALL = 4
        /** Photos held ready to draw, at about 8 MB each. */
        private const val AHEAD = 5
        /** For checking the result: squares this many pixels wide, that some photo saw at least this well. */
        private const val SQUARE = 16
        private const val CLEARLY_SEEN = 0.15f
        private const val MAX_MISSING = 0.03
        /** Broad colour is stored at 4 cm per pixel. */
        private const val BROAD_PX = 128
        /** Spacing of blur samples in the full photo, which is roughly 1 mm of ground per pixel. */
        private const val BLUR_PIXELS = 64f

        private const val COMMON = """#version 300 es
precision highp float;
uniform sampler2D uPhoto, uBroad;
uniform mat3 uRot;
uniform vec4 uK;
uniform vec2 uSize;
uniform vec3 uGain;
uniform float uMinCos, uLod;
in vec3 vPos;
in float vHeight;
vec2 project(vec3 d, out float depth) {
  vec3 c = uRot * d;
  depth = -c.z;
  return vec2(uK.z + uK.x * c.x / depth, uK.w - uK.y * c.y / depth);
}
vec3 broad(vec2 p) {
  vec4 sum = vec4(0.0);
  for (int i = -2; i <= 2; i++) for (int j = -2; j <= 2; j++) {
    vec2 at = p + vec2(i, j) * 64.0;
    if (at.x < 0.0 || at.y < 0.0 || at.x > uSize.x || at.y > uSize.y) continue;
    sum += exp(-float(i * i + j * j) / 5.0) * vec4(textureLod(uPhoto, at / uSize, uLod).rgb, 1.0);
  }
  return sum.rgb / sum.a * uGain;
}
"""

        // As in Mosaic: averages 4x4 samples per pixel, and depth keeps the best view.
        private const val BEST = COMMON + """
layout(location = 0) out vec4 outColor;
layout(location = 1) out vec4 outBroad;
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
    sum += textureLod(uPhoto, project(vPos + o.x * across + o.y * along, unused) / uSize, 0.0).rgb;
  }
  outColor = vec4(sum / 16.0 * uGain, q);
  outBroad = vec4(broad(p), 1.0);
}"""

        // Weights fade to nothing at the edges of a photo, so none of them shows where it ends.
        private const val AVERAGE = COMMON + """
out vec4 outSum;
void main() {
  float depth;
  vec2 p = project(vPos, depth);
  if (depth < 0.1) discard;
  vec2 edge = min(p, uSize - p) / uSize;
  float c = -vPos.y / length(vPos);
  vec4 best = texelFetch(uBroad, ivec2(gl_FragCoord.xy * 4.0), 0);
  if (min(edge.x, edge.y) < 0.01 || c < uMinCos || best.a == 0.0) discard;
  float w = c * c * c * smoothstep(0.01, 0.25, min(edge.x, edge.y)) * smoothstep(uMinCos, uMinCos + 0.15, c);
  vec3 mine = broad(p);
  vec3 off = log(max(mine, 0.02) / max(best.rgb, 0.02));
  w *= exp(-dot(off, off) / 0.09);
  outSum = vec4(mine, 1.0) * w;
}"""

        private const val JOIN = """#version 300 es
precision highp float;
uniform sampler2D uColor, uBroad, uSum;
in vec2 vUv;
out vec4 outColor;
void main() {
  vec4 color = texture(uColor, vUv);
  if (color.a == 0.0) { outColor = vec4(0.0); return; }
  vec3 own = texture(uBroad, vUv).rgb;
  vec4 sum = texture(uSum, vUv);
  vec3 shared = sum.a > 0.001 ? sum.rgb / sum.a : own;
  // Where few photos agree there is little to average, so ease back to the best one.
  outColor = vec4(clamp(color.rgb + (shared - own) * smoothstep(0.001, 0.02, sum.a), 0.0, 1.0), color.a);
}"""
    }
}
