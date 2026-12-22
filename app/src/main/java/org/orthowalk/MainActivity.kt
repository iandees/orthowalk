package org.orthowalk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.hypot
import org.json.JSONObject

class MainActivity : Activity(), SensorEventListener, LocationListener {
    private val aligner = GeoAligner()
    private val renderer = OrthoRenderer(aligner) { s -> runOnUiThread { showStatus(s) } }
    private lateinit var surface: GLSurfaceView
    private lateinit var status: TextView
    private lateinit var stats: TextView
    private lateinit var recordButton: Button
    private lateinit var finishButton: Button
    private lateinit var pinInfo: TextView
    private lateinit var typeButton: Button
    private lateinit var undoButton: Button
    private lateinit var deleteButton: Button
    private lateinit var doneButton: Button
    private var pinSelected = false
    private var downX = 0f
    private var downY = 0f
    private var gesture = Gesture.NONE
    private var session: Session? = null
    private var store: CaptureStore? = null
    private var installRequested = false
    private var askedPermissions = false
    private var exporting = false
    private var lastFix: Location? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        surface = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(3)
            setRenderer(renderer)
        }
        val zoom = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                renderer.mapHalfWidth = (renderer.mapHalfWidth / d.scaleFactor).coerceIn(1f, 60f)
                return true
            }
        })
        surface.setOnTouchListener { v, e ->
            zoom.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            onPinTouch(e)
            true
        }

        status = label(18f)
        stats = label(14f)
        recordButton = Button(this).apply { setOnClickListener { toggleRecording() } }
        finishButton = Button(this).apply { text = "Finish & export"; setOnClickListener { finishCapture() } }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(32, 16, 32, 16)
            addView(status); addView(stats)
        }
        pinInfo = label(14f)
        typeButton = Button(this).apply { setOnClickListener { chooseType() } }
        undoButton = pinButton("Undo") { renderer.editSelected { it.undo() } }
        deleteButton = pinButton("Delete") { renderer.deleteSelected() }
        doneButton = pinButton("Done") { renderer.deselect() }
        val pinRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(typeButton); addView(undoButton); addView(deleteButton); addView(doneButton)
        }
        val captureRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(recordButton); addView(finishButton)
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            pinInfo.setBackgroundColor(0x99000000.toInt())
            pinInfo.setPadding(24, 8, 24, 8)
            addView(pinInfo, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(pinRow); addView(captureRow)
        }
        val overlay = FrameLayout(this).apply {
            addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                insets
            }
        }
        setContentView(FrameLayout(this).apply { addView(surface); addView(overlay) })
        updateButtons()
    }

    private fun label(size: Float) = TextView(this).apply { textSize = size; setTextColor(Color.WHITE) }

    override fun onResume() {
        super.onResume()
        val needed = arrayOf(
            Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (!granted(Manifest.permission.CAMERA) || !granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            if (!askedPermissions) {
                askedPermissions = true
                requestPermissions(needed, 1)
            }
            if (!granted(Manifest.permission.CAMERA)) {
                status.text = "Camera permission is needed. Grant it in system settings."
                return
            }
        }
        try {
            val s = session ?: createSession() ?: return
            s.resume()
            renderer.session = s
        } catch (e: UnavailableException) {
            status.text = "ARCore unavailable: ${e.javaClass.simpleName}"
            return
        } catch (e: CameraNotAvailableException) {
            status.text = "Camera is in use by another app"
            return
        }
        surface.onResume()
        val sensors = getSystemService(SensorManager::class.java)
        sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            // Raw GNSS only: no fused/Wi-Fi positioning, so the result is clean for OSM use.
            getSystemService(LocationManager::class.java).requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
        }
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun createSession(): Session? {
        if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            installRequested = true
            return null
        }
        val s = Session(this)
        fun CameraConfig.score() = textureSize.width.toLong() * textureSize.height * 100_000_000L +
            imageSize.width.toLong() * imageSize.height
        s.getSupportedCameraConfigs(CameraConfigFilter(s)).maxByOrNull { it.score() }?.let {
            s.cameraConfig = it
            Log.i("OrthoWalk", "Camera: texture ${it.textureSize}, image ${it.imageSize}")
        }
        s.configure(Config(s).apply {
            focusMode = Config.FocusMode.AUTO
            planeFindingMode = Config.PlaneFindingMode.DISABLED
            lightEstimationMode = Config.LightEstimationMode.DISABLED
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            if (s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) depthMode = Config.DepthMode.AUTOMATIC
        })
        session = s
        return s
    }

    override fun onPause() {
        super.onPause()
        renderer.recording = false
        updateButtons()
        getSystemService(SensorManager::class.java).unregisterListener(this)
        getSystemService(LocationManager::class.java).removeUpdates(this)
        if (renderer.session != null) {
            // Save tiles in case the process or GL context doesn't survive the background.
            onGl { renderer.flush() }
            surface.onPause()
            renderer.session = null
            session?.pause()
        }
    }

    override fun onDestroy() {
        session?.close()
        super.onDestroy()
    }

    private fun onGl(work: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        surface.queueEvent { try { work() } finally { done.countDown() } }
        return done.await(5, TimeUnit.SECONDS)
    }

    // --- Pins ---

    private enum class Gesture { NONE, PRESS, DRAG }

    private fun pinButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { surface.queueEvent(action) }
    }

    /** One finger taps or drags pins; a second finger turns the gesture into a map zoom. */
    private fun onPinTouch(e: MotionEvent) {
        val x = e.x; val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x; downY = y
                gesture = Gesture.PRESS
                surface.queueEvent { renderer.touchDown() }
            }
            MotionEvent.ACTION_MOVE -> {
                if (gesture == Gesture.PRESS && hypot(x - downX, y - downY) > ViewConfiguration.get(this).scaledTouchSlop) {
                    gesture = Gesture.DRAG
                }
                val sx = downX; val sy = downY
                if (gesture == Gesture.DRAG) surface.queueEvent { renderer.drag(sx, sy, x - sx, y - sy) }
            }
            MotionEvent.ACTION_UP -> {
                val slop = 28 * resources.displayMetrics.density
                if (gesture == Gesture.PRESS) {
                    if (store == null) Toast.makeText(this, "Start a capture to drop pins", Toast.LENGTH_SHORT).show()
                    else if (!exporting) surface.queueEvent { renderer.tap(x, y, slop) }
                } else if (gesture == Gesture.DRAG) surface.queueEvent { renderer.drop() }
                gesture = Gesture.NONE
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                gesture = Gesture.NONE
                surface.queueEvent { renderer.cancelDrag() }
            }
        }
    }

    /** Sets the type for new pins, and for the selected pin if there is one. */
    private fun chooseType() {
        val names = PinType.PRESETS.map { it.label } + "Other…"
        AlertDialog.Builder(this).setTitle("Pin type").setItems(names.toTypedArray()) { _, i ->
            if (i < PinType.PRESETS.size) {
                applyType(PinType.PRESETS[i])
            } else {
                val input = EditText(this)
                AlertDialog.Builder(this).setTitle("What is it?").setView(input)
                    .setPositiveButton("OK") { _, _ ->
                        input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { applyType(PinType(it)) }
                    }.setNegativeButton("Cancel", null).show()
            }
        }.show()
    }

    private fun applyType(type: PinType) {
        renderer.pinType = type
        if (pinSelected) surface.queueEvent { renderer.editSelected { it.type = type } }
        typeButton.text = "Pin: ${type.label}"
    }

    private fun showPin(s: Status) {
        val pin = s.selected
        pinSelected = pin != null
        val visible = if (pin != null) View.VISIBLE else View.GONE
        for (v in listOf(pinInfo, undoButton, deleteButton, doneButton)) v.visibility = visible
        undoButton.isEnabled = pin?.canUndo == true
        if (pin == null) return
        val error = if (pin.sigma > 3) "position unknown" else "±%.2f m".format(pin.sigma)
        val hint = if (pin.sigma > 0.3f) "\nMove sideways, then drag it back onto the target" else ""
        pinInfo.text = "${pin.name} · $error · ${pin.views} view${if (pin.views == 1) "" else "s"}$hint"
    }

    // --- Capture control ---

    private fun toggleRecording() {
        if (store == null) {
            val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val s = CaptureStore(File(getExternalFilesDir(null), "captures/$name"))
            store = s
            surface.queueEvent { renderer.begin(s) }
        }
        renderer.recording = !renderer.recording
        updateButtons()
    }

    private fun updateButtons() {
        recordButton.text = if (renderer.recording) "Pause" else if (store != null) "Resume" else "Start capture"
        recordButton.isEnabled = !exporting
        finishButton.isEnabled = store != null && !exporting
        typeButton.isEnabled = !exporting
        typeButton.text = "Pin: ${renderer.pinType.label}"
    }

    private fun finishCapture() {
        val s = store ?: return
        renderer.recording = false
        exporting = true
        updateButtons()
        val alignment = aligner.solve()
        surface.queueEvent {
            val pins = renderer.end()
            thread { export(s, alignment, pins) }
        }
    }

    private fun export(s: CaptureStore, alignment: Alignment?, pins: List<Pin>) {
        val message = try {
            s.close()
            s.error?.let { error("Some data could not be written: $it") }
            if (alignment == null) {
                "No usable GPS fix, so the mosaic can't be placed on the map. The raw capture is saved in\n${s.dir}"
            } else {
                File(s.dir, "alignment.json").writeText(
                    JSONObject().put("lat0", alignment.frame.lat0).put("lon0", alignment.frame.lon0)
                        .put("yaw", alignment.yaw).put("te", alignment.te).put("tn", alignment.tn)
                        .put("fixes", alignment.fixes).put("rms_m", alignment.rmsMeters)
                        .put("compass", aligner.hasCompass).toString(2)
                )
                // Pins first: they are hand-made and must survive a failed mosaic export.
                if (pins.isNotEmpty()) {
                    val file = File(s.dir, "orthowalk-${s.dir.name}-pins.geojson")
                    file.writeText(Pin.geoJson(pins, alignment).toString(1))
                    copyToDownloads(file)
                }
                val pinNote = if (pins.isEmpty()) "" else " and ${pins.size} pins (.geojson)"
                val name = "orthowalk-${s.dir.name}.tif"
                val tif = File(s.dir, name)
                GeoTiffExporter.export(s.tileKeys(), s::loadTile, alignment, tif) { pct ->
                    runOnUiThread { stats.text = "Exporting $pct%" }
                }
                copyToDownloads(tif)
                tif.delete()
                "Saved Download/OrthoWalk/$name$pinNote\n\nGPS fit: ${alignment.fixes} fixes, " +
                    "%.1f m RMS. Check the offset against other imagery before tracing.".format(alignment.rmsMeters)
            }
        } catch (e: Exception) {
            Log.e("OrthoWalk", "Export failed", e)
            "Export failed: ${e.message}\n\nThe raw capture is in\n${s.dir}"
        }
        runOnUiThread {
            exporting = false
            store = null
            updateButtons()
            if (!isFinishing) AlertDialog.Builder(this).setTitle("Capture finished").setMessage(message)
                .setPositiveButton("OK", null).show()
        }
    }

    private fun copyToDownloads(file: File) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            // The type must match the extension or Android appends a second one.
            put(
                MediaStore.Downloads.MIME_TYPE,
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension) ?: "application/octet-stream"
            )
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OrthoWalk")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads unavailable")
        contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    // --- Status, sensors, GPS ---

    private fun showStatus(s: Status) {
        showPin(s)
        if (exporting) return
        status.text = s.message
        status.setTextColor(if (s.good) Color.WHITE else 0xFFFFB74D.toInt())
        val fix = lastFix
        val gps = when {
            !granted(Manifest.permission.ACCESS_FINE_LOCATION) -> "no location permission"
            fix == null || SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos > 10_000_000_000L -> "waiting for GPS"
            else -> "GPS ±%.0f m (%d fixes)".format(fix.accuracy, aligner.fixCount)
        }
        stats.text = "%.1f m² · %d photos · %d pins · %s".format(s.squareMeters, s.frames, s.pins, gps)
    }

    override fun onLocationChanged(loc: Location) {
        lastFix = loc
        renderer.onLocation(loc)
    }

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    override fun onSensorChanged(e: SensorEvent) {
        val r = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(r, e.values)
        renderer.onCompass(r, SystemClock.elapsedRealtimeNanos())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
