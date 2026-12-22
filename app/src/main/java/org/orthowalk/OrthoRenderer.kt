package org.orthowalk

import android.hardware.GeomagneticField
import android.location.Location
import android.media.Image
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.DeadlineExceededException
import com.google.ar.core.exceptions.MetadataNotFoundException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt
import org.json.JSONObject

data class Status(val message: String, val good: Boolean, val squareMeters: Float, val frames: Int)

/** Runs ARCore, feeds the mosaic, and draws the camera view (top) and the live map (bottom). */
class OrthoRenderer(
    private val aligner: GeoAligner,
    private val onStatus: (Status) -> Unit,
) : GLSurfaceView.Renderer {
    @Volatile var session: Session? = null
    @Volatile var recording = false
    @Volatile var mapHalfWidth = 3f

    @Volatile private var store: CaptureStore? = null
    private val mosaic = Mosaic()
    private val ground = GroundEstimator()
    private var cameraTexture = 0
    private lateinit var background: Program
    private lateinit var lines: Program
    private var width = 1
    private var height = 1
    private val mapHeight get() = height * 45 / 100

    private val points = FloatArray(4000 * 3)
    private val lineBuffer = floatBuffer(4096 * 2)
    private val trail = ArrayList<Float>()
    private var frameCount = 0
    private var lastFrameTime = 0L
    private var lastDepth = 0L
    private var previous: Pose? = null
    private var previousTime = 0L
    private var lastMosaic: Pose? = null
    private var lastSaved: Pose? = null
    private var lastStatus = 0L

    private class Track(val t: Long, val x: Float, val z: Float)
    private val track = ArrayDeque<Track>()
    private val enuFromDevice = FloatArray(9)
    private var compassTime = 0L
    private var lastCompassUse = 0L
    @Volatile private var declination: Double? = null

    // --- Inputs from other threads ---

    fun onCompass(rotationRowMajor: FloatArray, timeNanos: Long) = synchronized(enuFromDevice) {
        rotationRowMajor.copyInto(enuFromDevice)
        compassTime = timeNanos
    }

    /** Pairs a GPS fix with where the phone was at that instant. Returns false if it was unusable. */
    fun onLocation(loc: Location): Boolean {
        declination = Math.toRadians(
            GeomagneticField(loc.latitude.toFloat(), loc.longitude.toFloat(), loc.altitude.toFloat(), loc.time)
                .declination.toDouble()
        )
        if (!loc.hasAccuracy() || loc.accuracy > 15f) return false
        val at = synchronized(track) {
            track.minByOrNull { kotlin.math.abs(it.t - loc.elapsedRealtimeNanos) }
        } ?: return false
        if (kotlin.math.abs(at.t - loc.elapsedRealtimeNanos) > 200_000_000L) return false
        aligner.addFix(GeoAligner.Fix(at.x.toDouble(), at.z.toDouble(), loc.latitude, loc.longitude, loc.accuracy.toDouble()))
        store?.log(
            "gps.jsonl",
            JSONObject().put("t_ns", loc.elapsedRealtimeNanos).put("lat", loc.latitude).put("lon", loc.longitude)
                .put("alt", loc.altitude).put("accuracy", loc.accuracy.toDouble())
                .put("ar_x", at.x.toDouble()).put("ar_z", at.z.toDouble())
        )
        return true
    }

    // --- GL thread operations ---

    /** Starts capturing into a fresh store. GL thread. */
    fun begin(newStore: CaptureStore) {
        mosaic.clear()
        trail.clear()
        frameCount = 0
        lastMosaic = null
        lastSaved = null
        store = newStore
    }

    /** Saves everything and detaches the store so nothing writes to it during export. GL thread. */
    fun end() {
        flush()
        store = null
    }

    /** Writes all live tiles to the current store. GL thread. */
    fun flush() { store?.let(mosaic::flush) }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        cameraTexture = id[0]
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        background = Program(BACKGROUND_VERTEX, BACKGROUND)
        lines = Program(LINE_VERTEX, LINE)
        mosaic.createGl()
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { width = w; height = h }

    override fun onDrawFrame(gl: GL10?) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glClearColor(0.09f, 0.11f, 0.13f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        val session = session ?: return
        session.setCameraTextureName(cameraTexture)
        session.setDisplayGeometry(android.view.Surface.ROTATION_0, width, height - mapHeight)
        val frame = try {
            session.update()
        } catch (e: CameraNotAvailableException) {
            return report("Camera is in use by another app", false)
        } catch (e: com.google.ar.core.exceptions.SessionPausedException) {
            return
        }
        if (frame.timestamp == 0L) return
        val camera = frame.camera
        drawBackground(frame)
        if (camera.trackingState != TrackingState.TRACKING) {
            previous = null
            drawMap(null, null)
            return report(trackingMessage(camera), false)
        }
        val pose = camera.pose
        val now = SystemClock.elapsedRealtimeNanos()
        synchronized(track) {
            track.addLast(Track(now, pose.tx(), pose.tz()))
            while (track.size > 200) track.removeFirst()
        }
        updateCompass(frame, now)

        val fresh = frame.timestamp != lastFrameTime
        lastFrameTime = frame.timestamp
        val depth = if (fresh) readDepth(frame) else null
        if (depth != null || lastDepth == 0L) lastDepth = now
        if (fresh) updateGround(frame, camera, depth)
        val plane = ground.plane
        val shot = plane?.let { shot(frame, camera, it) }
        val blur = if (fresh) blurPixels(frame, pose, shot) else 0f
        val store = store
        var message = "Ready"
        var good = true
        if (shot == null) {
            message = "Point at the ground and move slowly"; good = false
        } else if (shot.groundAt(shot.cx, shot.cy)?.let { shot.quality(it[0], it[1]) > 0 } != true) {
            message = "Tilt the phone down more"; good = false
        } else if (recording && store != null) {
            message = "Capturing"
            if (blur > MAX_BLUR) {
                message = "Slow down: image is blurring"; good = false
            } else if (depth != null) {
                if (!capture(frame, pose, shot, depth, store)) { message = "Too dark: is the lens covered?"; good = false }
            } else if (now - lastDepth > DEPTH_TIMEOUT) {
                // Better a flat projection than nothing, but objects will smear.
                message = "No depth here: raised objects will smear"; good = false
                if (fresh) capture(frame, pose, shot, null, store)
            }
        }

        val view = FloatArray(16); val projection = FloatArray(16); val matrix = FloatArray(16)
        camera.getViewMatrix(view, 0)
        camera.getProjectionMatrix(projection, 0, 0.1f, 50f)
        Matrix.multiplyMM(matrix, 0, projection, 0, view, 0)
        if (plane != null) {
            glViewport(0, mapHeight, width, height - mapHeight)
            glEnable(GL_SCISSOR_TEST)
            glScissor(0, mapHeight, width, height - mapHeight)
            mosaic.draw(matrix, plane, tint = true)
            glDisable(GL_SCISSOR_TEST)
        }
        drawMap(camera, shot)
        store?.error?.let { message = "Storage error: $it"; good = false }
        report(message, good)
    }

    /** Returns false if the image was too dark to use, for example with the lens covered. */
    private fun capture(frame: Frame, pose: Pose, shot: Shot, depth: DepthMap?, store: CaptureStore): Boolean {
        val draw = moved(lastMosaic, pose, 0.12f, 6f)
        val save = moved(lastSaved, pose, 0.35f, 15f) && !store.busy
        if (!draw && !save) return true
        try {
            frame.acquireCameraImage().use { image ->
                if (brightness(image) < MIN_BRIGHTNESS) return false
                if (draw) {
                    mosaic.add(shot, SurfaceMesh.build(shot, depth), cameraTexture, store)
                    lastMosaic = pose
                    trail.add(pose.tx()); trail.add(pose.tz())
                }
                if (save) {
                    store.saveFrame(image, shot, pose.rotationQuaternion, frame.timestamp, depth)
                    lastSaved = pose
                    frameCount++
                }
            }
        } catch (_: NotYetAvailableException) {
        } catch (_: DeadlineExceededException) {
        } catch (_: ResourceExhaustedException) {
        }
        return true
    }

    /** Mean luma (0-255) over a sparse grid. */
    private fun brightness(image: Image): Int {
        val y = image.planes[0]
        var sum = 0; var n = 0
        for (row in 0 until image.height step 40) for (col in 0 until image.width step 40) {
            sum += y.buffer.get(row * y.rowStride + col * y.pixelStride).toInt() and 255
            n++
        }
        return sum / n
    }

    private fun moved(from: Pose?, to: Pose, meters: Float, degrees: Float) =
        from == null || distance(from, to) > meters || Math.toDegrees(angle(from, to).toDouble()) > degrees

    private fun distance(a: Pose, b: Pose): Float {
        val dx = a.tx() - b.tx(); val dy = a.ty() - b.ty(); val dz = a.tz() - b.tz()
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun angle(a: Pose, b: Pose): Float {
        val p = a.rotationQuaternion; val q = b.rotationQuaternion
        val dot = kotlin.math.abs(p[0] * q[0] + p[1] * q[1] + p[2] * q[2] + p[3] * q[3])
        return 2 * acos(min(1f, dot))
    }

    /** Motion during the exposure, in camera pixels. */
    private fun blurPixels(frame: Frame, pose: Pose, shot: Shot?): Float {
        val before = previous; val dt = (frame.timestamp - previousTime) / 1e9f
        previous = pose; previousTime = frame.timestamp
        if (before == null || shot == null || dt <= 0 || dt > 0.2f) return 0f
        val exposure = try {
            frame.imageMetadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) / 1e9f
        } catch (_: MetadataNotFoundException) { 0.01f } catch (_: NotYetAvailableException) { 0.01f }
        val rate = angle(before, pose) / dt + distance(before, pose) / dt / shot.heightAboveGround
        return rate * exposure * shot.fx
    }

    private fun shot(frame: Frame, camera: Camera, plane: Plane): Shot {
        val d = camera.imageIntrinsics.imageDimensions
        val w = d[0].toFloat(); val h = d[1].toFloat()
        val out = FloatArray(6)
        frame.transformCoordinates2d(
            Coordinates2d.IMAGE_PIXELS, floatArrayOf(0f, 0f, w, 0f, 0f, h), Coordinates2d.TEXTURE_NORMALIZED, out
        )
        return shotGeometry(
            camera, plane,
            floatArrayOf((out[2] - out[0]) / w, (out[4] - out[0]) / h, out[0]),
            floatArrayOf((out[3] - out[1]) / w, (out[5] - out[1]) / h, out[1]),
        )
    }

    /** Pose and intrinsics both refer to the unrotated sensor image, so display rotation is irrelevant. */
    private fun shotGeometry(
        camera: Camera, plane: Plane = Plane(0f, 0f, 0f), texU: FloatArray = FloatArray(3), texV: FloatArray = FloatArray(3),
    ): Shot {
        val k = camera.imageIntrinsics
        val f = k.focalLength; val c = k.principalPoint; val d = k.imageDimensions
        val pose = camera.pose
        val x = pose.xAxis; val y = pose.yAxis; val z = pose.zAxis
        return Shot(
            floatArrayOf(x[0], x[1], x[2], y[0], y[1], y[2], z[0], z[1], z[2]),
            pose.tx(), pose.ty(), pose.tz(), f[0], f[1], c[0], c[1], d[0].toFloat(), d[1].toFloat(), texU, texV, plane,
        )
    }

    private fun updateGround(frame: Frame, camera: Camera, depth: DepthMap?) {
        val pose = camera.pose
        var n = if (depth != null) depthPoints(depth, camera) else 0
        if (n < 100) {
            frame.acquirePointCloud().use { cloud ->
                val p = cloud.points
                while (p.remaining() >= 4 && n < points.size / 3) {
                    points[3 * n] = p.get(); points[3 * n + 1] = p.get(); points[3 * n + 2] = p.get()
                    if (p.get() > 0.2f) n++
                }
            }
        }
        ground.update(points, n, pose.tx(), pose.ty(), pose.tz())
    }

    private fun readDepth(frame: Frame): DepthMap? {
        val image = try {
            frame.acquireDepthImage16Bits()
        } catch (_: NotYetAvailableException) { return null } catch (_: DeadlineExceededException) { return null
        } catch (_: ResourceExhaustedException) { return null } catch (_: IllegalStateException) { return null }
        image.use {
            val w = it.width; val h = it.height
            val out = FloatArray(6)
            frame.transformCoordinates2d(
                Coordinates2d.TEXTURE_NORMALIZED, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), Coordinates2d.IMAGE_PIXELS, out
            )
            val plane = it.planes[0]
            val buf = plane.buffer.order(ByteOrder.nativeOrder())
            val mm = ShortArray(w * h) { i -> buf.getShort(i / w * plane.rowStride + i % w * plane.pixelStride) }
            return DepthMap(
                w, h, mm,
                floatArrayOf((out[2] - out[0]) / w, (out[4] - out[0]) / h, out[0]),
                floatArrayOf((out[3] - out[1]) / w, (out[5] - out[1]) / h, out[1]),
            )
        }
    }

    /** Fills [points] with a sparse sample of the depth map in world space. */
    private fun depthPoints(depth: DepthMap, camera: Camera): Int {
        val w = depth.width; val h = depth.height
        val shot = shotGeometry(camera)
        val dir = FloatArray(3)
        val step = maxOf(2, w / 40)
        var n = 0
        for (row in h / 10 until h * 9 / 10 step step) for (col in w / 10 until w * 9 / 10 step step) {
            val mm = depth.mm[row * w + col].toInt() and 0xFFFF
            if (mm !in 200..5000 || n >= points.size / 3) continue
            val s = col + 0.5f; val t = row + 0.5f
            shot.ray(
                depth.imageU[0] * s + depth.imageU[1] * t + depth.imageU[2],
                depth.imageV[0] * s + depth.imageV[1] * t + depth.imageV[2], dir
            )
            points[3 * n] = shot.x + dir[0] * mm / 1000f
            points[3 * n + 1] = shot.y + dir[1] * mm / 1000f
            points[3 * n + 2] = shot.z + dir[2] * mm / 1000f
            n++
        }
        return n
    }

    private fun updateCompass(frame: Frame, now: Long) {
        val decl = declination ?: return
        if (now - lastCompassUse < 200_000_000L) return
        val enu = synchronized(enuFromDevice) {
            if (now - compassTime > 100_000_000L) return
            enuFromDevice.copyOf()
        }
        val p = frame.androidSensorPose
        val x = p.xAxis; val y = p.yAxis; val z = p.zAxis
        val ar = floatArrayOf(x[0], y[0], z[0], x[1], y[1], z[1], x[2], y[2], z[2])
        aligner.addCompassYaw(GeoAligner.yawFromRotations(enu, ar, decl))
        lastCompassUse = now
    }

    // --- Drawing ---

    private fun drawBackground(frame: Frame) {
        val uv = FloatArray(8)
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f),
            Coordinates2d.TEXTURE_NORMALIZED, uv
        )
        glViewport(0, mapHeight, width, height - mapHeight)
        glDisable(GL_DEPTH_TEST)
        background.use()
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        glUniform1i(background.u("uCam"), 0)
        glUniform2fv(background.u("uUv"), 4, uv, 0)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    private val mapMatrix = FloatArray(16)

    /** Heading-up map centred on the user. Keeps the last position when tracking is lost. */
    private fun drawMap(camera: Camera?, shot: Shot?) {
        glViewport(0, 0, width, mapHeight)
        if (camera != null) {
            val p = camera.displayOrientedPose
            // "Up" on screen, flattened: works both looking straight down and looking ahead.
            val y = p.yAxis; val z = p.zAxis
            var dx = y[0] - z[0]; var dz = y[2] - z[2]
            val len = hypot(dx, dz)
            if (len < 0.05f) return
            dx /= len; dz /= len
            val hw = mapHalfWidth; val hh = hw * mapHeight / width
            // Sit a little below centre so more of what's ahead is visible.
            val cx = p.tx() + dx * hh * 0.3f; val cz = p.tz() + dz * hh * 0.3f
            mapMatrix.fill(0f)
            mapMatrix[0] = -dz / hw; mapMatrix[8] = dx / hw; mapMatrix[12] = (cx * dz - cz * dx) / hw
            mapMatrix[1] = dx / hh; mapMatrix[9] = dz / hh; mapMatrix[13] = -(cx * dx + cz * dz) / hh
            mapMatrix[15] = 1f
        }
        if (mapMatrix[15] == 0f) return
        glEnable(GL_SCISSOR_TEST)
        glScissor(0, 0, width, mapHeight)
        mosaic.draw(mapMatrix, Plane(0f, 0f, 0f), tint = false)
        val skip = maxOf(0, trail.size - 4096 * 2)
        val path = FloatArray(trail.size - skip) { trail[skip + it] }
        drawLine(path, path.size, GL_LINE_STRIP, 0.3f, 0.75f, 1f)
        if (shot != null) {
            val corners = listOf(0f to 0f, shot.width to 0f, shot.width to shot.height, 0f to shot.height)
                .mapNotNull { (u, v) -> shot.groundAt(u, v) }
            if (corners.size == 4) {
                drawLine(FloatArray(8) { corners[it / 2][it % 2] }, 8, GL_LINE_LOOP, 1f, 0.72f, 0.3f)
            }
        }
        glDisable(GL_SCISSOR_TEST)
    }

    private fun drawLine(xz: FloatArray, n: Int, mode: Int, r: Float, g: Float, b: Float) {
        if (n < 4) return
        lines.use()
        glUniformMatrix4fv(lines.u("uMatrix"), 1, false, mapMatrix, 0)
        glUniform4f(lines.u("uColor"), r, g, b, 1f)
        glLineWidth(4f)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, lineBuffer.load(xz, n))
        glDrawArrays(mode, 0, n / 2)
        glDisableVertexAttribArray(0)
    }

    private fun report(message: String, good: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatus < 200) return
        lastStatus = now
        onStatus(Status(message, good, mosaic.coveredSquareMeters, frameCount))
    }

    private fun trackingMessage(camera: Camera) = when (camera.trackingFailureReason) {
        TrackingFailureReason.INSUFFICIENT_LIGHT -> "Too dark to track"
        TrackingFailureReason.EXCESSIVE_MOTION -> "Moving too fast to track"
        TrackingFailureReason.INSUFFICIENT_FEATURES -> "Not enough texture to track here"
        TrackingFailureReason.CAMERA_UNAVAILABLE -> "Camera unavailable"
        else -> "Starting tracking: move the phone slowly"
    }

    companion object {
        /** Camera pixels are ~1 mm on the ground, so this stays under one mosaic pixel. */
        const val MAX_BLUR = 8f
        const val MIN_BRIGHTNESS = 20
        const val DEPTH_TIMEOUT = 3_000_000_000L

        const val BACKGROUND_VERTEX = """#version 300 es
uniform vec2 uUv[4];
out vec2 vUv;
void main() {
  vUv = uUv[gl_VertexID];
  gl_Position = vec4(vec2(gl_VertexID & 1, gl_VertexID >> 1) * 2.0 - 1.0, 0.0, 1.0);
}"""
        const val BACKGROUND = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uCam;
in vec2 vUv;
out vec4 outColor;
void main() { outColor = texture(uCam, vUv); }"""
        const val LINE_VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
uniform mat4 uMatrix;
void main() { gl_Position = uMatrix * vec4(aPos.x, 0.0, aPos.y, 1.0); }"""
        const val LINE = """#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 outColor;
void main() { outColor = uColor; }"""
    }
}
