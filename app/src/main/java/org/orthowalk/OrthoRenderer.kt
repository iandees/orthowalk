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
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt
import org.json.JSONObject

/** [bearings] are clockwise from the top of the map, from the pin towards each viewpoint. */
data class SelectedPin(
    val name: String, val icon: Int, val sigma: Float, val canUndo: Boolean, val bearings: List<Float>,
)

data class Status(
    val message: String, val good: Boolean, val squareMeters: Float, val frames: Int,
    val pins: Int, val selected: SelectedPin?, /** Thinly covered strips, shown on the map. */ val gaps: Int,
)

/** Runs ARCore, feeds the mosaic, and draws the camera view (top) and the live map (bottom). */
class OrthoRenderer(
    private val aligner: GeoAligner,
    /** How hot the phone is, from 0 (fine) to 6 (about to shut down). */
    private val heat: () -> Int,
    private val onStatus: (Status) -> Unit,
) : GLSurfaceView.Renderer {
    @Volatile var session: Session? = null
    @Volatile var recording = false
    @Volatile var mapHalfWidth = 3f

    @Volatile private var store: CaptureStore? = null
    private var log: CaptureLog? = null
    private val mosaic = Mosaic()
    @Volatile private var gaps = Gaps()
    /** Looks for gaps after each photo, so that drawing never waits for it. */
    private val gapFinder = Executors.newSingleThreadExecutor()
    val gapCount get() = gaps.found.count
    private val ground = GroundEstimator()
    private var cameraTexture = 0
    private lateinit var background: Program
    private lateinit var lines: Program
    private lateinit var markers: Program
    private lateinit var strips: Program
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
    @Volatile private var lastYaw: Double? = null
    @Volatile private var declination: Double? = null

    /** What was on screen for one frame, so touches can be interpreted against it. */
    private class Seen(val shot: Shot, val hasGround: Boolean, val depth: DepthMap?, val matrix: FloatArray, val toImage: FloatArray, val t: Long)

    private var seen: Seen? = null
    private var touched: Seen? = null
    private var recentDepth: DepthMap? = null
    private var recentDepthTime = 0L
    private val pins = ArrayList<Pin>()
    private var nextPin = 1
    private var selected: Pin? = null
    private var dragInMap = false
    private var dragStart: FloatArray? = null
    private var dragAt: FloatArray? = null
    private val dot = floatBuffer(2)
    /** Called on the GL thread when a drag was too far off to be a refinement. */
    @Volatile var onPinMoved: () -> Unit = {}
    @Volatile var pinType = PinType.PRESETS[0]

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
        aligner.addFix(GeoAligner.Fix(at.x.toDouble(), at.z.toDouble(), loc.latitude, loc.longitude, loc.accuracy.toDouble(), loc.elapsedRealtimeNanos))
        store?.log(
            "gps.jsonl",
            JSONObject().put("t_ns", loc.elapsedRealtimeNanos).put("lat", loc.latitude).put("lon", loc.longitude)
                .put("alt", loc.altitude).put("accuracy", loc.accuracy.toDouble())
                .put("ar_x", at.x.toDouble()).put("ar_z", at.z.toDouble())
                .put("compass_yaw", lastYaw) // left out while there is none
        )
        return true
    }

    // --- GL thread operations ---

    /** Starts capturing into a fresh store. GL thread. */
    fun begin(newStore: CaptureStore) {
        mosaic.clear()
        trail.clear()
        gaps = Gaps()
        aligner.reset() // Earlier fixes may belong to another capture, or to an AR world that has since moved.
        lastYaw = null
        frameCount = 0
        lastMosaic = null
        lastSaved = null
        pins.clear()
        selected = null
        cancelDrag()
        nextPin = 1
        log = CaptureLog(heat) { newStore.log("events.jsonl", it) }
        store = newStore
    }

    /** Saves everything and detaches the store so nothing writes to it during export. GL thread. */
    fun end(): List<Pin> {
        flush()
        mosaic.clear() // Its tiles are on disk now, and lining up the photos needs the GPU memory.
        trail.clear()
        gaps = Gaps()
        log?.summarize()
        log = null
        store = null
        selected = null
        cancelDrag()
        return pins.toList()
    }

    // --- Pins. All on the GL thread, in surface pixels from the top left. ---

    private fun inMap(y: Float) = y >= height - mapHeight

    /** Remembers the frame under the finger; by the time a tap ends the camera has moved on. */
    fun touchDown() { touched = seen }

    fun tap(x: Float, y: Float, slop: Float) {
        val store = store ?: return
        val map = inMap(y)
        val view = touched ?: seen
        val hit = pins.mapNotNull { pin -> screen(pin, map, view)?.let { pin to hypot(it[0] - x, it[1] - y) } }
            .filter { it.second < slop }.minByOrNull { it.second }?.first
        if (hit != null) {
            selected = if (hit === selected) null else hit
        } else {
            val s = sighting(x, y, map, view) ?: return
            selected = Pin(nextPin++, pinType, s).also(pins::add)
            store.savePins(pins)
        }
        lastStatus = 0
    }

    /** Moves the selected pin by the finger's travel, so the finger needn't cover the target. */
    fun drag(startX: Float, startY: Float, dx: Float, dy: Float) {
        val pin = selected ?: return
        if (store == null) return
        val start = dragStart ?: run {
            dragInMap = inMap(startY)
            (screen(pin, dragInMap, seen)?.takeIf { it[0] in 0f..width.toFloat() && inMap(it[1]) == dragInMap }
                ?: floatArrayOf(startX, startY)).also { dragStart = it }
        }
        val top = if (dragInMap) (height - mapHeight).toFloat() else 0f
        val bottom = if (dragInMap) height.toFloat() else (height - mapHeight).toFloat()
        dragAt = floatArrayOf((start[0] + dx).coerceIn(0f, width.toFloat()), (start[1] + dy).coerceIn(top, bottom))
    }

    fun drop() {
        val at = dragAt
        val pin = selected
        if (at != null && pin != null) {
            sighting(at[0], at[1], dragInMap, seen)?.let {
                if (pin.add(it)) onPinMoved()
                store?.savePins(pins)
            }
        }
        cancelDrag()
        lastStatus = 0
    }

    fun cancelDrag() { dragStart = null; dragAt = null }

    fun deselect() { selected = null; cancelDrag(); lastStatus = 0 }

    /** Applies [change] to the selected pin and saves. */
    fun editSelected(change: (Pin) -> Unit) {
        selected?.let(change)
        store?.savePins(pins)
        lastStatus = 0
    }

    fun deleteSelected() {
        pins.remove(selected)
        store?.savePins(pins)
        deselect()
    }

    private fun sighting(x: Float, y: Float, map: Boolean, view: Seen?): Sighting? {
        if (map) {
            if (mapMatrix[15] == 0f) return null
            // The map matrix is a rotation and scale, so invert its 2x2 part directly.
            val nx = x / width * 2 - 1 - mapMatrix[12]
            val ny = 1 - (y - (height - mapHeight)) / mapHeight * 2 - mapMatrix[13]
            val det = mapMatrix[0] * mapMatrix[9] - mapMatrix[8] * mapMatrix[1]
            val wx = (nx * mapMatrix[9] - ny * mapMatrix[8]) / det
            val wz = (ny * mapMatrix[0] - nx * mapMatrix[1]) / det
            return Pin.onMap(wx, ground.plane?.y(wx, wz) ?: 0f, wz)
        }
        val v = view ?: return null
        val t = v.toImage
        return Pin.look(v.shot, t[0] + x * t[1] + y * t[2], t[3] + x * t[4] + y * t[5], v.depth, v.hasGround, v.t)
    }

    /** Where a pin appears in the camera or map panel, or null if it is behind the camera. */
    private fun screen(pin: Pin, map: Boolean, view: Seen?): FloatArray? {
        val m = if (map) mapMatrix else view?.matrix ?: return null
        val x = pin.fix.x; val y = pin.y; val z = pin.fix.z
        val w = m[3] * x + m[7] * y + m[11] * z + m[15]
        if (w < 0.05f) return null
        val nx = (m[0] * x + m[4] * y + m[8] * z + m[12]) / w
        val ny = (m[1] * x + m[5] * y + m[9] * z + m[13]) / w
        val h = if (map) mapHeight else height - mapHeight
        val top = if (map) height - mapHeight else 0
        return floatArrayOf((nx + 1) / 2 * width, top + (1 - ny) / 2 * h)
    }

    private fun drawPins(map: Boolean) {
        if (pins.isEmpty()) return
        val h = if (map) mapHeight else height - mapHeight
        val top = if (map) height - mapHeight else 0
        glViewport(0, if (map) 0 else mapHeight, width, h)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        markers.use()
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        for (pin in pins) {
            val active = pin === selected
            val at = dragAt.takeIf { active && dragInMap == map } ?: screen(pin, map, seen) ?: continue
            if (at[0] !in 0f..width.toFloat() || at[1] < top || at[1] > top + h) continue
            dot.load(floatArrayOf(at[0] / width * 2 - 1, 1 - (at[1] - top) / h * 2))
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, dot)
            glUniform1f(markers.u("uSize"), width * if (active) 0.09f else 0.045f)
            glUniform1i(markers.u("uActive"), if (active) 1 else 0)
            glDrawArrays(GL_POINTS, 0, 1)
        }
        glDisableVertexAttribArray(0)
        glDisable(GL_BLEND)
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
        markers = Program(MARKER_VERTEX, MARKER)
        strips = Program(STRIP_VERTEX, STRIP)
        mosaic.createGl()
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { width = w; height = h }

    override fun onDrawFrame(gl: GL10?) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glClearColor(0.835f, 0.847f, 0.835f, 1f)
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
            seen = null
            drawMap(null, null)
            drawPins(map = true)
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
        if (depth != null) { recentDepth = depth; recentDepthTime = now }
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
                message = "Slow down, photos are blurring"; good = false
            } else if (depth != null) {
                if (!capture(frame, pose, shot, depth, store)) { message = "Too dark. Check the lens isn't covered"; good = false }
            } else if (now - lastDepth > DEPTH_TIMEOUT) {
                // Better a flat projection than nothing, but objects will smear.
                message = "No depth here, raised objects will smear"; good = false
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
        val corners = FloatArray(6)
        val panel = (height - mapHeight).toFloat()
        frame.transformCoordinates2d(
            Coordinates2d.VIEW, floatArrayOf(0f, 0f, width.toFloat(), 0f, 0f, panel), Coordinates2d.IMAGE_PIXELS, corners
        )
        seen = Seen(
            shot ?: shotGeometry(camera), shot != null, recentDepth.takeIf { now - recentDepthTime < 200_000_000L }, matrix,
            floatArrayOf(
                corners[0], (corners[2] - corners[0]) / width, (corners[4] - corners[0]) / panel,
                corners[1], (corners[3] - corners[1]) / width, (corners[5] - corners[1]) / panel,
            ), frame.timestamp
        )
        drawPins(map = false)
        drawMap(camera, shot)
        drawPins(map = true)
        store?.error?.let { message = "Storage error: $it"; good = false }
        report(message, good, depth != null, fresh)
    }

    /** Returns false if the image was too dark to use, for example with the lens covered. */
    private fun capture(frame: Frame, pose: Pose, shot: Shot, depth: DepthMap?, store: CaptureStore): Boolean {
        val draw = moved(lastMosaic, pose, 0.12f, 6f)
        val due = moved(lastSaved, pose, 0.35f, 15f)
        val save = due && !store.busy
        if (due && !save) log?.busy()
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
                    val current = gaps
                    gapFinder.execute { current.add(shot, SurfaceMesh.build(shot, depth)) }
                }
            }
        } catch (_: NotYetAvailableException) { log?.noImage()
        } catch (_: DeadlineExceededException) { log?.noImage()
        } catch (_: ResourceExhaustedException) { log?.noImage()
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
        val yaw = GeoAligner.yawFromRotations(enu, ar, decl)
        aligner.addCompassYaw(yaw)
        lastYaw = yaw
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
        drawGaps()
        val skip = maxOf(0, trail.size - 4096 * 2)
        val path = FloatArray(trail.size - skip) { trail[skip + it] }
        drawLine(path, path.size, GL_LINE_STRIP, 0.04f, 0.38f, 0.72f)
        if (shot != null) {
            val corners = listOf(0f to 0f, shot.width to 0f, shot.width to shot.height, 0f to shot.height)
                .mapNotNull { (u, v) -> shot.groundAt(u, v) }
            if (corners.size == 4) {
                drawLine(FloatArray(8) { corners[it / 2][it % 2] }, 8, GL_LINE_LOOP, 0.04f, 0.38f, 0.72f)
            }
        }
        glDisable(GL_SCISSOR_TEST)
    }

    /** Paints the strips to walk along as a yellow band with a dark edge. */
    private fun drawGaps() {
        val points = gaps.found.points
        if (points.isEmpty()) return
        val wide = maxOf(0.2f * width / (2 * mapHalfWidth), width * 0.012f)
        strips.use()
        glUniformMatrix4fv(strips.u("uMatrix"), 1, false, mapMatrix, 0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        for (edge in listOf(true, false)) {
            glUniform1f(strips.u("uSize"), if (edge) wide + width * 0.008f else wide)
            if (edge) glUniform4f(strips.u("uColor"), 0.17f, 0.19f, 0.2f, 1f) else glUniform4f(strips.u("uColor"), 1f, 0.8f, 0.02f, 1f)
            for (from in points.indices step lineBuffer.capacity()) {
                val part = points.copyOfRange(from, min(points.size, from + lineBuffer.capacity()))
                glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, lineBuffer.load(part))
                glDrawArrays(GL_POINTS, 0, part.size / 2)
            }
        }
        glDisableVertexAttribArray(0)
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

    private fun describe(pin: Pin): SelectedPin {
        // Undo the map's separate x and y scales so angles come out true.
        val sx = hypot(mapMatrix[0], mapMatrix[8]); val sy = hypot(mapMatrix[1], mapMatrix[9])
        val bearings = if (sx == 0f) emptyList() else pin.viewpoints.map { (x, z) ->
            atan2((mapMatrix[0] * x + mapMatrix[8] * z) / sx, (mapMatrix[1] * x + mapMatrix[9] * z) / sy)
        }
        return SelectedPin("${pin.type.label} ${pin.id}", iconFor(pin.type), pin.fix.sigma, pin.canUndo, bearings)
    }

    /** Called once for every frame drawn. */
    private fun report(message: String, good: Boolean, depth: Boolean = false, fresh: Boolean = true) {
        log?.frame(SystemClock.elapsedRealtimeNanos(), if (!recording) "Paused" else if (fresh) message else null, depth)
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatus < 200) return
        lastStatus = now
        onStatus(Status(
            message, good, mosaic.coveredSquareMeters, frameCount, pins.size,
            selected?.let(::describe), gapCount,
        ))
    }

    private fun trackingMessage(camera: Camera) = when (camera.trackingFailureReason) {
        TrackingFailureReason.INSUFFICIENT_LIGHT -> "Too dark. Find more light"
        TrackingFailureReason.EXCESSIVE_MOTION -> "Slow down to keep tracking"
        TrackingFailureReason.INSUFFICIENT_FEATURES -> "Surface too plain. Point at something with texture"
        TrackingFailureReason.CAMERA_UNAVAILABLE -> "Camera unavailable"
        else -> "Move the phone slowly to start tracking"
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
        /** A dot with a dark rim, or an open crosshair that leaves the target visible when selected. */
        const val MARKER_VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
uniform float uSize;
void main() { gl_Position = vec4(aPos, 0.0, 1.0); gl_PointSize = uSize; }"""
        const val MARKER = """#version 300 es
precision mediump float;
uniform int uActive;
out vec4 outColor;
void main() {
  vec2 p = gl_PointCoord * 2.0 - 1.0;
  float r = length(p);
  if (r > 1.0) discard;
  if (uActive == 1) {
    // Pink lines edged in white, so they show on any surface.
    float off = min(abs(r - 0.82), r > 0.18 && r < 0.82 ? min(abs(p.x), abs(p.y)) : 1.0);
    if (off > 0.12) discard;
    outColor = off < 0.06 ? vec4(0.79, 0.06, 0.37, 1.0) : vec4(1.0);
  } else {
    outColor = r > 0.7 ? vec4(1.0) : vec4(0.79, 0.06, 0.37, 1.0);
  }
}"""
        const val STRIP_VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
uniform mat4 uMatrix;
uniform float uSize;
void main() { gl_Position = uMatrix * vec4(aPos.x, 0.0, aPos.y, 1.0); gl_PointSize = uSize; }"""
        const val STRIP = """#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 outColor;
void main() {
  if (length(gl_PointCoord - 0.5) > 0.5) discard;
  outColor = uColor;
}"""
        const val LINE = """#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 outColor;
void main() { outColor = uColor; }"""
    }
}
