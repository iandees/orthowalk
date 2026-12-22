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
import android.view.ScaleGestureDetector
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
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
import org.json.JSONObject

class MainActivity : Activity(), SensorEventListener, LocationListener {
    private val aligner = GeoAligner()
    private val renderer = OrthoRenderer(aligner) { s -> runOnUiThread { showStatus(s) } }
    private lateinit var surface: GLSurfaceView
    private lateinit var status: TextView
    private lateinit var stats: TextView
    private lateinit var recordButton: Button
    private lateinit var finishButton: Button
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
        surface.setOnTouchListener { v, e -> zoom.onTouchEvent(e); if (e.actionMasked == 1) v.performClick(); true }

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
        val bottom = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(recordButton); addView(finishButton)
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
    }

    private fun finishCapture() {
        val s = store ?: return
        renderer.recording = false
        exporting = true
        updateButtons()
        val alignment = aligner.solve()
        surface.queueEvent {
            renderer.end()
            thread { export(s, alignment) }
        }
    }

    private fun export(s: CaptureStore, alignment: Alignment?) {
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
                val name = "orthowalk-${s.dir.name}.tif"
                val tif = File(s.dir, name)
                GeoTiffExporter.export(s.tileKeys(), s::loadTile, alignment, tif) { pct ->
                    runOnUiThread { stats.text = "Exporting $pct%" }
                }
                copyToDownloads(tif)
                "Saved Download/OrthoWalk/$name\n\nGPS fit: ${alignment.fixes} fixes, " +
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

    private fun copyToDownloads(tif: File) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, tif.name)
            put(MediaStore.Downloads.MIME_TYPE, "image/tiff")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OrthoWalk")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads unavailable")
        contentResolver.openOutputStream(uri)!!.use { out -> tif.inputStream().use { it.copyTo(out) } }
        tif.delete()
    }

    // --- Status, sensors, GPS ---

    private fun showStatus(s: Status) {
        if (exporting) return
        status.text = s.message
        status.setTextColor(if (s.good) Color.WHITE else 0xFFFFB74D.toInt())
        val fix = lastFix
        val gps = when {
            !granted(Manifest.permission.ACCESS_FINE_LOCATION) -> "no location permission"
            fix == null || SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos > 10_000_000_000L -> "waiting for GPS"
            else -> "GPS ±%.0f m (%d fixes)".format(fix.accuracy, aligner.fixCount)
        }
        stats.text = "%.1f m² · %d photos · %s".format(s.squareMeters, s.frames, gps)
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
