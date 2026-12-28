package org.orthowalk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
import android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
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
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity(), SensorEventListener, LocationListener {
    private val aligner = GeoAligner()
    private val renderer = OrthoRenderer(aligner, { getSystemService(PowerManager::class.java).currentThermalStatus }) { s ->
        runOnUiThread { showStatus(s) }
    }
    private lateinit var surface: GLSurfaceView
    private lateinit var banner: TextView
    private lateinit var emptyMap: TextView
    private lateinit var captureDeck: CaptureDeck
    private lateinit var pinDeck: PinDeck
    private lateinit var picker: TypePicker
    private lateinit var result: ResultView
    private var pinSelected = false
    private var pinCount = 0
    private var problem: String? = null
    private var problemSince = 0L
    private var toldOfGaps = false
    private var shared: List<Uri> = emptyList()
    private var downX = 0f
    private var downY = 0f
    private var gesture = Gesture.NONE
    private var session: Session? = null
    private var store: CaptureStore? = null
    private var installRequested = false
    private var askedPermissions = false
    private var exporting = false
    private lateinit var align: AlignView
    /** The newest capture that has a map, which is the one that can be lined up. */
    private var lastMap: File? = null
    private val back = if (Build.VERSION.SDK_INT >= 33) OnBackInvokedCallback { closeAlign() } else null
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

        // Laid out so that no control ever covers the camera or the map.
        banner = text(20f, sign = true).apply {
            setBackgroundColor(Paints.SAFETY_YELLOW)
            gravity = Gravity.CENTER
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        emptyMap = text(17f, Paints.WORN).apply {
            text = "The map builds here as you walk.\nPinch to zoom."
            gravity = Gravity.CENTER
        }
        captureDeck = CaptureDeck(this).apply {
            record.setOnClickListener { toggleRecording() }
            finish.setOnClickListener { if (store == null) openAlign() else confirmFinish() }
            pinType.setOnClickListener { togglePicker() }
        }
        pinDeck = PinDeck(this).apply {
            visibility = View.INVISIBLE // Keeps its height, so the map never jumps.
            type.setOnClickListener { togglePicker() }
            undo.setOnClickListener { surface.queueEvent { renderer.editSelected { it.undo() } } }
            delete.setOnClickListener { surface.queueEvent { renderer.deleteSelected() } }
            done.setOnClickListener { surface.queueEvent { renderer.deselect() } }
        }
        picker = TypePicker(this, ::onTypePicked).apply { visibility = View.GONE }
        result = ResultView(this).apply {
            visibility = View.GONE
            share.setOnClickListener { shareFiles() }
            done.setOnClickListener { visibility = View.GONE; updateStatusBar() }
            lineUp.setOnClickListener { openAlign() }
        }
        align = AlignView(this).apply {
            visibility = View.GONE
            cancel.setOnClickListener { closeAlign() }
            save.setOnClickListener { saveAligned() }
        }
        lastMap = SavedMap.latest(getExternalFilesDir(null))
        val views = FrameLayout(this).apply {
            addView(surface)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, 0, 55f))
                addView(emptyMap, LinearLayout.LayoutParams(MATCH_PARENT, 0, 45f))
            })
            addView(banner, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            addView(picker, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        }
        val deck = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(captureDeck, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            addView(pinDeck, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        }
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(views, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(deck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(FrameLayout(this).apply {
            addView(main); addView(result); addView(align)
            setOnApplyWindowInsetsListener { _, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                banner.setPadding(surface.dp(20), i.top + surface.dp(10), surface.dp(20), surface.dp(14))
                deck.setPadding(0, 0, 0, i.bottom)
                result.setPadding(0, i.top, 0, i.bottom)
                align.setPadding(0, i.top, 0, i.bottom)
                insets
            }
        })
        window.insetsController?.setSystemBarsAppearance(APPEARANCE_LIGHT_NAVIGATION_BARS, APPEARANCE_LIGHT_NAVIGATION_BARS)
        renderer.onPinMoved = {
            runOnUiThread { Toast.makeText(this, "Pin moved. Finish uses both spots to correct drift.", Toast.LENGTH_LONG).show() }
        }
        updateButtons()
        captureDeck.setProgress("Ready", "Tap the pink button to start")
        captureDeck.setGps("No GPS yet", "Best outdoors")
    }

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
                showBanner("Tap to allow the camera in settings")
                banner.setOnClickListener {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
                return
            }
        }
        try {
            val s = session ?: createSession() ?: return
            s.resume()
            renderer.session = s
            banner.setOnClickListener(null)
            banner.isClickable = false
        } catch (e: UnavailableException) {
            showBanner("Google Play Services for AR isn't available on this phone")
            return
        } catch (e: CameraNotAvailableException) {
            showBanner("Close the other app that is using the camera")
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

    /** One finger taps or drags pins; a second finger turns the gesture into a map zoom. */
    private fun onPinTouch(e: MotionEvent) {
        val x = e.x; val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                picker.visibility = View.GONE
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
                    if (store == null) Toast.makeText(this, "Start capturing first, then tap to add a pin", Toast.LENGTH_SHORT).show()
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

    private fun togglePicker() {
        picker.visibility = if (picker.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun onTypePicked(type: PinType) {
        picker.visibility = View.GONE
        // Takes effect right away, so closing the naming dialog can't leave the previous type in place.
        applyType(type)
        if (type == PinType.OTHER) nameOther()
    }

    private fun nameOther() {
        val input = EditText(this).apply {
            hint = "Such as manhole or gate"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val frame = FrameLayout(this).apply { setPadding(surface.dp(20), surface.dp(8), surface.dp(20), 0); addView(input) }
        fun save() = input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { applyType(PinType(it)) }
        val dialog = AlertDialog.Builder(this).setTitle("Name it, if you like").setView(frame)
            .setPositiveButton("Save name") { _, _ -> save() }
            .setNegativeButton("Skip", null).create()
        input.setOnEditorActionListener { _, _, _ -> save(); dialog.dismiss(); true }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    /** Sets the type for new pins, and for the selected pin if there is one. */
    private fun applyType(type: PinType) {
        renderer.pinType = type
        if (pinSelected) surface.queueEvent { renderer.editSelected { it.type = type } }
        updateButtons()
    }

    private fun showPin(s: Status) {
        if (s.pins > pinCount) surface.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        pinCount = s.pins
        val pin = s.selected
        pinSelected = pin != null
        pinDeck.visibility = if (pin != null) View.VISIBLE else View.INVISIBLE
        captureDeck.visibility = if (pin != null) View.INVISIBLE else View.VISIBLE
        pin?.let(pinDeck::show)
    }

    // --- Capture control ---

    private fun toggleRecording() {
        if (store == null) {
            val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val s = CaptureStore(File(getExternalFilesDir(null), "captures/$name"))
            store = s
            toldOfGaps = false
            surface.queueEvent { renderer.begin(s) }
        }
        renderer.recording = !renderer.recording
        updateButtons()
    }

    private fun updateButtons() {
        captureDeck.setState(store != null && !exporting, renderer.recording, store == null && lastMap != null)
        captureDeck.pinType.set(iconFor(renderer.pinType), renderer.pinType.label)
    }

    private fun confirmFinish() {
        val gaps = renderer.gapCount
        val dialog = AlertDialog.Builder(this)
        if (gaps == 0) {
            dialog.setTitle("Finish this capture?")
                .setMessage("The map and pins are saved to Downloads. You can't add to this capture afterwards.")
                .setPositiveButton("Finish") { _, _ -> finishCapture() }
                .setNegativeButton("Keep going", null)
        } else {
            dialog.setTitle(if (gaps == 1) "Fill the gap first?" else "Fill $gaps gaps first?")
                .setMessage(
                    "The map may not line up along the yellow ${if (gaps == 1) "strip" else "strips"}, which few photos cover. " +
                        "Walking along ${if (gaps == 1) "it" else "them"} while capturing should help. You can't add to this capture once it's finished."
                )
                .setPositiveButton("Keep walking") { _, _ -> if (!renderer.recording) toggleRecording() }
                .setNegativeButton("Finish anyway") { _, _ -> finishCapture() }
        }
        dialog.show()
    }

    private fun shareFiles() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(shared))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, "Share files"))
    }

    private fun finishCapture() {
        val s = store ?: return
        renderer.recording = false
        exporting = true
        updateButtons()
        picker.visibility = View.GONE
        result.progress(0, "Lining up the photos")
        result.visibility = View.VISIBLE
        updateStatusBar()
        surface.queueEvent {
            val pins = renderer.end()
            thread { export(s, pins) }
        }
    }

    private fun showProgress(percent: Int, stage: String) = runOnUiThread { result.progress(percent, stage) }

    private class Refined(val tiles: CaptureStore, val aligner: GeoAligner, val pins: List<Pin>)

    /** Corrects tracking drift, or returns null to keep the map as it was drawn live. */
    private fun refine(s: CaptureStore, pins: List<Pin>): Refined? {
        val dir = File(s.dir, "refined")
        return try {
            val frames = SavedFrame.readAll(s.dir)
            if (frames.size < 2) return null
            val refiner = Refiner(frames)
            refiner.solve(pins) { showProgress(it, "Lining up the photos") }
            val track = refiner.track
            File(s.dir, "refined.json").writeText(
                JSONObject().put("matches", refiner.matches).put("pin_ties", refiner.ties).put("moves", JSONArray(track.moves.map {
                    JSONArray(listOf(it.dx, it.dz, it.turn, it.cx, it.cz))
                })).toString()
            )
            val tiles = CaptureStore(dir)
            refiner.render(tiles) { showProgress(it, "Redrawing the map") }
            tiles.close()
            tiles.error?.let { error(it) }
            Refined(tiles, aligner.corrected(track), pins.map { pin ->
                pin.map { look ->
                    val move = if (look.onMap) track.moves[refiner.photoOf(look)] else track.at(look.t)
                    move.apply(look)
                }
            })
        } catch (e: Throwable) { // Including running out of memory: the live map must still be exported.
            Log.e("OrthoWalk", "Could not line up the photos", e)
            null
        }
    }

    private fun export(s: CaptureStore, livePins: List<Pin>) {
        val files = ArrayList<Uri>()
        var preview: Bitmap? = null
        var heading: String
        var text: String
        var saved: File? = null
        try {
            s.close()
            s.error?.let { error("Some data could not be written: $it") }
            val refined = refine(s, livePins)
            val tiles = refined?.tiles ?: s
            val pins = refined?.pins ?: livePins
            val alignment = (refined?.aligner ?: aligner).solve()
            if (alignment == null) {
                heading = "Kept, but not on the map"
                text = "There was no usable GPS fix, so this capture has no location. " +
                    "The photos and pins are in\n${s.dir}"
            } else {
                SavedMap(s.dir, alignment, tiles.dir).write(aligner.hasCompass)
                // Pins first: they are hand-made and must survive a failed mosaic export.
                if (pins.isNotEmpty()) {
                    val file = File(s.dir, "orthowalk-${s.dir.name}-pins.geojson")
                    file.writeText(Pin.geoJson(pins, alignment).toString(1))
                    files.add(copyToDownloads(file))
                }
                files.add(exportTif(tiles, alignment, "orthowalk-${s.dir.name}.tif", s.dir))
                saved = s.dir
                preview = previewMosaic(tiles, alignment)?.bitmap
                heading = "Saved to Downloads"
                text = (if (pins.isEmpty()) "" else "Includes ${pins.size} ${if (pins.size == 1) "pin" else "pins"}. ") +
                    (if (refined == null) "The photos could not be lined up, so this is the map as you saw it live. " else "") +
                    gpsSummary(alignment) +
                    "Line it up with imagery before tracing."
            }
        } catch (e: Exception) {
            Log.e("OrthoWalk", "Export failed", e)
            heading = "Export failed"
            text = "${e.message}\n\nThe photos and pins are still in\n${s.dir}"
        }
        runOnUiThread {
            exporting = false
            store = null
            shared = files
            saved?.let { lastMap = it }
            updateButtons()
            result.finished(heading, text, preview, files.isNotEmpty(), canLineUp = saved != null)
        }
    }

    private fun exportTif(tiles: CaptureStore, alignment: Alignment, name: String, dir: File): Uri {
        val tif = File(dir, name)
        GeoTiffExporter.export(tiles.tileKeys(), tiles::loadTile, alignment, tif) { showProgress(it, "Exporting") }
        return copyToDownloads(tif).also { tif.delete() }
    }

    // --- Lining up with imagery ---

    private fun openAlign() {
        val dir = lastMap ?: return
        if (exporting) return
        exporting = true // Holds off capturing while the picture loads and the screen is open.
        updateButtons()
        thread {
            val loaded = runCatching {
                val map = SavedMap.read(dir)
                val preview = previewMosaic(CaptureStore(map.tiles), map.alignment, 2048) ?: error("The map is empty")
                Triple(map, preview, map.pins())
            }.onFailure { Log.e("OrthoWalk", "Could not open the map", it) }
            runOnUiThread {
                loaded.onSuccess { (map, preview, pins) ->
                    align.open(map, preview, pins)
                    align.visibility = View.VISIBLE
                    updateStatusBar()
                    if (Build.VERSION.SDK_INT >= 33) {
                        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back!!)
                    }
                }.onFailure {
                    exporting = false
                    updateButtons()
                    Toast.makeText(this, "Couldn't open the map: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun closeAlign() {
        align.close()
        align.visibility = View.GONE
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back!!)
        exporting = false
        updateButtons()
        updateStatusBar()
    }

    @Deprecated("Only used before Android 13")
    override fun onBackPressed() {
        if (align.visibility == View.VISIBLE) closeAlign() else super.onBackPressed()
    }

    private fun saveAligned() {
        val (map, adjustment, cx, cy) = align.result() ?: return
        closeAlign()
        exporting = true
        updateButtons()
        result.progress(0, "Exporting")
        result.visibility = View.VISIBLE
        updateStatusBar()
        thread {
            val files = ArrayList<Uri>()
            var preview: Bitmap? = null
            var heading = "Saved to Downloads"
            var text = "The lined-up files end in \"-aligned\". The originals are still there."
            try {
                map.saveAdjustment(adjustment)
                val alignment = adjustment.apply(map.alignment, cx, cy)
                map.pinsFile.takeIf { it.exists() }?.let { from ->
                    val file = File(map.dir, "orthowalk-${map.dir.name}-pins-aligned.geojson")
                    file.writeText(adjustment.apply(JSONObject(from.readText()), cx, cy).toString(1))
                    files.add(copyToDownloads(file))
                }
                val tiles = CaptureStore(map.tiles)
                files.add(exportTif(tiles, alignment, "orthowalk-${map.dir.name}-aligned.tif", map.dir))
                preview = previewMosaic(tiles, alignment)?.bitmap
            } catch (e: Exception) {
                Log.e("OrthoWalk", "Export failed", e)
                heading = "Export failed"
                text = "${e.message}"
            }
            runOnUiThread {
                exporting = false
                shared = files
                updateButtons()
                result.finished(heading, text, preview, files.isNotEmpty(), canLineUp = true)
            }
        }
    }

    private fun gpsSummary(a: Alignment) = if (a.fixes < 10) {
        "Only ${a.fixes} GPS ${if (a.fixes == 1) "fix" else "fixes"}, so the position could be well off. "
    } else {
        "GPS fixes were typically %.1f\u00A0m from the fitted track. ".format(a.rmsMeters)
    }

    private fun copyToDownloads(file: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            // The type must match the extension or Android appends a second one.
            put(
                MediaStore.Downloads.MIME_TYPE,
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension) ?: "application/octet-stream"
            )
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OrthoWalk")
        }
        // Lining up again replaces the earlier copy rather than adding "name (1)".
        contentResolver.delete(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
            arrayOf(file.name, Environment.DIRECTORY_DOWNLOADS + "/OrthoWalk/")
        )
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads unavailable")
        contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        return uri
    }

    // --- Status, sensors, GPS ---

    private fun showStatus(s: Status) {
        showPin(s)
        if (exporting) return
        // Only interrupt for problems that last; tracking and blur warnings can flicker.
        val now = SystemClock.elapsedRealtime()
        val current = s.message.takeIf { !s.good }
        if (current != problem) {
            problem = current
            problemSince = now
        }
        if (now - problemSince >= 500) showBanner(current)
        if (store != null) {
            val photos = "${s.frames} ${if (s.frames == 1) "photo" else "photos"}"
            val pins = if (s.pins == 0) "" else ", ${s.pins} ${if (s.pins == 1) "pin" else "pins"}"
            captureDeck.setProgress("%.0f m²".format(s.squareMeters), (if (renderer.recording) "" else "Paused, ") + photos + pins + when (s.gaps) {
                0 -> ""
                1 -> ", 1 gap"
                else -> ", ${s.gaps} gaps"
            })
            if (s.gaps > 0 && !toldOfGaps) {
                toldOfGaps = true
                Toast.makeText(this, "Yellow strips are thinly covered. Walk along them so the map lines up.", Toast.LENGTH_LONG).show()
            }
        } else if (banner.visibility == View.VISIBLE) {
            captureDeck.setProgress("Not ready yet", "See the message above")
        } else {
            captureDeck.setProgress("Ready", "Tap the pink button to start")
        }
        emptyMap.visibility = if (s.squareMeters > 0) View.GONE else View.VISIBLE
        val fix = lastFix
        when {
            !granted(Manifest.permission.ACCESS_FINE_LOCATION) -> captureDeck.setGps("No location", "Allow it in settings")
            fix == null || SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos > 10_000_000_000L ->
                captureDeck.setGps("No GPS yet", "Best outdoors")
            else -> captureDeck.setGps(
                "GPS ±%.0f m".format(fix.accuracy),
                if (fix.accuracy > 15) "Too rough to use" else if (fix.accuracy > 6) "Still settling" else "Good"
            )
        }
    }

    /** Dark status icons over the yellow banner or the white result screen, light ones over the camera. */
    private fun updateStatusBar() {
        val light = banner.visibility == View.VISIBLE || result.visibility == View.VISIBLE || align.visibility == View.VISIBLE
        window.insetsController?.setSystemBarsAppearance(
            if (light) APPEARANCE_LIGHT_STATUS_BARS else 0, APPEARANCE_LIGHT_STATUS_BARS
        )
    }

    private fun showBanner(message: String?) {
        val wasShown = banner.visibility == View.VISIBLE
        banner.visibility = if (message == null) View.GONE else View.VISIBLE
        updateStatusBar()
        if (message == null) return
        if (banner.text.toString() != message) banner.text = message
        // You're watching the ground, not the screen.
        if (!wasShown && renderer.recording) surface.performHapticFeedback(HapticFeedbackConstants.REJECT)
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
