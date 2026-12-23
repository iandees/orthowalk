package org.orthowalk

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.SeekBar
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cosh
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln

/** What the screen hands back: the map, how it was moved, and the centre it was turned about. */
data class Aligned(val map: SavedMap, val adjustment: Adjustment, val cx: Double, val cy: Double)

/** Drag the mosaic over aerial imagery until they match. */
class AlignView(context: Context) : LinearLayout(context) {
    private val canvas = Board(context)
    private val readout = context.text(20f, sign = true)
    private val note = context.text(14f, Paints.WORN)
    private val strength = slider("Picture strength", 100) { canvas.invalidate() }
    private val size = slider("Size", 200) { canvas.scaleTo(0.9 + it * 0.001) }
    val cancel = context.action("Cancel", Paints.CONCRETE, Paints.ASPHALT)
    private val reset = context.action("Reset", Paints.CONCRETE, Paints.ASPHALT)
    val save = context.action("Save", Paints.SURVEY_PINK, Color.WHITE)

    init {
        orientation = VERTICAL
        isClickable = true
        setBackgroundColor(Color.WHITE)
        addView(canvas, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            addView(readout)
            addView(note, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            for (row in listOf(strength, size)) addView(row.first, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(LinearLayout(context).apply {
                for ((i, b) in listOf(cancel, reset, save).withIndex()) {
                    addView(b, LayoutParams(0, dp(56), 1f).apply { if (i > 0) leftMargin = dp(10) })
                }
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        })
        reset.setOnClickListener { canvas.set(Adjustment()) }
    }

    private fun slider(label: String, max: Int, changed: (Int) -> Unit): Pair<LinearLayout, SeekBar> {
        val bar = SeekBar(context).apply {
            this.max = max
            contentDescription = label
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, value: Int, fromUser: Boolean) { if (fromUser) changed(value) }
                override fun onStartTrackingTouch(b: SeekBar) {}
                override fun onStopTrackingTouch(b: SeekBar) {}
            })
        }
        val row = LinearLayout(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            addView(context.text(15f).apply { text = label }, LayoutParams(dp(112), WRAP_CONTENT))
            addView(bar, LayoutParams(0, WRAP_CONTENT, 1f))
        }
        return row to bar
    }

    /** [imagery] is off only for tests. */
    fun open(map: SavedMap, preview: Preview, pins: List<Triple<String, Double, Double>>, imagery: Boolean = true) {
        strength.second.progress = 70
        canvas.open(map, preview, pins, imagery)
    }

    fun result(): Aligned? = canvas.result()

    fun close() = canvas.close()

    private fun describe(a: Adjustment, groundPerMercator: Double) {
        readout.text = "Moved %.1f m %s, %.1f m %s".format(
            abs(a.dx * groundPerMercator), if (a.dx < 0) "west" else "east",
            abs(a.dy * groundPerMercator), if (a.dy < 0) "south" else "north",
        )
        note.text = "Turned %.1f°, size %.1f%%. Drag to move, twist to turn, pinch to zoom. ".format(a.turn, a.scale * 100) +
            "Imagery: Esri, which learns the area you view."
        size.second.progress = Math.round((a.scale - 0.9) * 1000).toInt()
    }

    private inner class Board(context: Context) : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private var map: SavedMap? = null
        private var picture: Bitmap? = null
        /** The picture's top left, top right and bottom left corners before adjusting, in mercator metres. */
        private var corners = DoubleArray(6)
        private var pins = emptyList<Pair<String, Pair<Double, Double>>>()
        private var adjustment = Adjustment()
        private var cx = 0.0
        private var cy = 0.0
        // The view: its centre in mercator metres, and pixels per metre (zero until it has a size).
        private var vx = 0.0
        private var vy = 0.0
        private var ppm = 0.0
        private var imagery: Imagery? = null
        private var lastX = 0f
        private var lastY = 0f
        private var lastSpan = 0f
        private var lastAngle = 0f
        private var twist = 0f
        private var fingers = 0

        fun open(m: SavedMap, preview: Preview, points: List<Triple<String, Double, Double>>, withImagery: Boolean) {
            val a = m.alignment
            fun at(e: Double, n: Double) = Mercator.x(a.frame.lon(a.scale * e + a.te)) to Mercator.y(a.frame.lat(a.scale * n + a.tn))
            val nw = at(preview.west, preview.north); val ne = at(preview.east, preview.north); val sw = at(preview.west, preview.south)
            corners = doubleArrayOf(nw.first, nw.second, ne.first, ne.second, sw.first, sw.second)
            cx = (ne.first + sw.first) / 2
            cy = (ne.second + sw.second) / 2
            map = m
            picture = preview.bitmap
            pins = points.map { (name, lon, lat) -> name to (Mercator.x(lon) to Mercator.y(lat)) }
            imagery = if (withImagery) Imagery { postInvalidate() } else null
            ppm = 0.0
            set(m.adjustment())
        }

        fun close() {
            imagery?.close()
            imagery = null
            picture = null
            map = null
        }

        fun result() = map?.let { Aligned(it, adjustment, cx, cy) }

        fun set(a: Adjustment) {
            adjustment = a
            describe(a, 1 / cosh(cy / R))
            invalidate()
        }

        fun scaleTo(scale: Double) = set(adjustment.copy(scale = scale))

        private fun sx(x: Double) = ((x - vx) * ppm + width / 2.0).toFloat()
        private fun sy(y: Double) = ((vy - y) * ppm + height / 2.0).toFloat()

        override fun onDraw(c: Canvas) {
            val picture = picture ?: return
            if (ppm == 0.0) {
                // Start with room around the map to drag it into.
                val wide = hypot(corners[2] - corners[0], corners[3] - corners[1])
                val tall = hypot(corners[4] - corners[0], corners[5] - corners[1])
                ppm = 0.6 * minOf(width / wide, height / tall)
                vx = cx + adjustment.dx
                vy = cy + adjustment.dy
            }
            c.clipRect(0, 0, width, height)
            c.drawColor(Paints.CONCRETE)
            imagery?.let { drawImagery(c, it) }
            val to = FloatArray(6)
            for (i in 0..2) {
                val (x, y) = adjustment.move(corners[2 * i], corners[2 * i + 1], cx, cy)
                to[2 * i] = sx(x); to[2 * i + 1] = sy(y)
            }
            val w = picture.width.toFloat(); val h = picture.height.toFloat()
            val matrix = Matrix().apply { setPolyToPoly(floatArrayOf(0f, 0f, w, 0f, 0f, h), 0, to, 0, 3) }
            paint.alpha = strength.second.progress * 255 / 100
            c.drawBitmap(picture, matrix, paint)
            paint.alpha = 255
            for ((_, point) in pins) {
                val (x, y) = adjustment.move(point.first, point.second, cx, cy)
                paint.color = Color.WHITE
                c.drawCircle(sx(x), sy(y), dp(7).toFloat(), paint)
                paint.color = Paints.SURVEY_PINK
                c.drawCircle(sx(x), sy(y), dp(5).toFloat(), paint)
            }
        }

        private fun drawImagery(c: Canvas, source: Imagery) {
            val world = 2 * PI * R
            val z = ceil(ln(world * ppm / 256) / ln(2.0)).toInt().coerceIn(0, MAX_ZOOM)
            val tile = world / (1 shl z)
            val west = floor((vx - width / 2 / ppm + world / 2) / tile).toInt()
            val east = floor((vx + width / 2 / ppm + world / 2) / tile).toInt()
            val north = floor((world / 2 - vy - height / 2 / ppm) / tile).toInt()
            val south = floor((world / 2 - vy + height / 2 / ppm) / tile).toInt()
            for (col in west..east) for (row in north..south) {
                val to = RectF(
                    sx(col * tile - world / 2), sy(world / 2 - row * tile),
                    sx((col + 1) * tile - world / 2), sy(world / 2 - (row + 1) * tile),
                )
                if (source.get(z, col, row)?.also { c.drawBitmap(it, null, to, paint) } != null) continue
                // Until it arrives, stretch whatever wider tile is already here.
                for (up in 1..minOf(z, 4)) {
                    val wider = source.peek(z - up, col shr up, row shr up) ?: continue
                    val part = 256 shr up
                    val left = (col and ((1 shl up) - 1)) * part
                    val top = (row and ((1 shl up) - 1)) * part
                    c.drawBitmap(wider, Rect(left, top, left + part, top + part), to, paint)
                    break
                }
            }
            if (source.failed) {
                paint.color = Color.WHITE
                c.drawRect(0f, 0f, width.toFloat(), dp(40).toFloat(), paint)
                paint.color = Paints.ASPHALT
                paint.textSize = dp(16).toFloat()
                c.drawText("Imagery didn't load. Check your connection.", dp(12).toFloat(), dp(26).toFloat(), paint)
            }
        }

        /** One finger moves the picture. Two move and zoom the view, and twisting turns the picture. */
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (ppm == 0.0) return true
            val up = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
            val down = (0 until e.pointerCount).filter { it != up }.take(2)
            val x = down.map { e.getX(it) }.average().toFloat()
            val y = down.map { e.getY(it) }.average().toFloat()
            var span = 0f
            var angle = 0f
            if (down.size == 2) {
                val dx = e.getX(down[1]) - e.getX(down[0]); val dy = e.getY(down[1]) - e.getY(down[0])
                span = hypot(dx, dy)
                angle = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat() // Clockwise on screen.
            }
            if (e.actionMasked == MotionEvent.ACTION_MOVE && down.size == fingers) {
                if (fingers == 1) {
                    set(adjustment.copy(dx = adjustment.dx + (x - lastX) / ppm, dy = adjustment.dy - (y - lastY) / ppm))
                } else {
                    vx -= (x - lastX) / ppm
                    vy += (y - lastY) / ppm
                    if (lastSpan > 0 && span > 0) ppm = (ppm * span / lastSpan).coerceIn(0.2, 400.0)
                    var by = angle - lastAngle
                    if (by > 180) by -= 360f
                    if (by < -180) by += 360f
                    // A pinch always wobbles a little, so turning starts only after a deliberate twist.
                    val before = twist
                    twist += by
                    if (abs(twist) > TWIST_SLOP) set(adjustment.copy(turn = adjustment.turn + if (abs(before) > TWIST_SLOP) by else 0f))
                    invalidate()
                }
            } else {
                twist = 0f
            }
            fingers = if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) 0 else down.size
            lastX = x; lastY = y; lastSpan = span; lastAngle = angle
            return true
        }
    }

    private companion object {
        const val R = 6378137.0
        const val MAX_ZOOM = 19 // Past this Esri often answers with a "no data" tile.
        const val TWIST_SLOP = 6f
    }
}

/** Esri World Imagery tiles, which OpenStreetMap editors may trace from. Kept in memory only. */
private class Imagery(private val arrived: () -> Unit) {
    private val pool = Executors.newFixedThreadPool(4)
    private val cache = object : LruCache<String, Bitmap>(48 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val asked = HashSet<String>()

    @Volatile
    var failed = false
        private set

    fun peek(z: Int, x: Int, y: Int): Bitmap? = cache.get("$z/$y/$x")

    fun get(z: Int, x: Int, y: Int): Bitmap? {
        val key = "$z/$y/$x"
        cache.get(key)?.let { return it }
        if (synchronized(asked) { asked.add(key) }) pool.execute {
            try {
                val c = URL("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$key")
                    .openConnection() as HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                c.setRequestProperty("User-Agent", "OrthoWalk")
                val bitmap = c.inputStream.use(BitmapFactory::decodeStream) ?: error("Not an image")
                cache.put(key, bitmap)
                synchronized(asked) { asked.remove(key) }
                failed = false
            } catch (e: Exception) {
                failed = true
                // Ask again later, but not on the very next frame.
                runCatching { Thread.sleep(3000) }
                synchronized(asked) { asked.remove(key) }
            }
            arrived()
        }
        return null
    }

    fun close() = pool.shutdownNow().let {}
}
