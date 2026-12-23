package org.orthowalk

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Colours borrowed from the street: fresh paint, concrete, asphalt, and survey-marking pink. */
object Paints {
    const val WHITE = 0xFFFFFFFF.toInt()
    const val CONCRETE = 0xFFD5D8D5.toInt()
    const val ASPHALT = 0xFF2B3033.toInt()
    const val WORN = 0xFF5A6165.toInt() // secondary text, 6:1 on white
    const val SURVEY_PINK = 0xFFC9105F.toInt()
    const val SAFETY_YELLOW = 0xFFFFCB05.toInt()
    const val WATER_BLUE = 0xFF0A62B8.toInt()
}

fun View.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).toInt()

fun Context.text(size: Float, color: Int = Paints.ASPHALT, sign: Boolean = false) = TextView(this).apply {
    textSize = size
    setTextColor(color)
    includeFontPadding = false
    if (sign) typeface = SIGN
}

private val SIGN: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)

fun iconFor(type: PinType) = when (type.label) {
    "Tree" -> R.drawable.ic_tree
    "Building corner" -> R.drawable.ic_corner
    "Path point" -> R.drawable.ic_path
    "Bench" -> R.drawable.ic_bench
    "Street lamp" -> R.drawable.ic_lamp
    "Fire hydrant" -> R.drawable.ic_hydrant
    else -> R.drawable.ic_other
}

/** An icon over a short label, at least 56dp each way for thumbs on the move. */
class IconButton(context: Context, icon: Int, label: String) : LinearLayout(context) {
    private val image = ImageView(context)
    private val caption = context.text(14f).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        minimumHeight = dp(64)
        minimumWidth = dp(64)
        setPadding(dp(4), dp(8), dp(4), dp(8))
        background = RippleDrawable(ColorStateList.valueOf(Paints.CONCRETE), null, GradientDrawable().apply {
            cornerRadius = dp(12).toFloat(); setColor(Color.WHITE)
        })
        addView(image, LayoutParams(dp(28), dp(28)))
        addView(caption, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        set(icon, label)
    }

    fun set(icon: Int, label: String) {
        image.setImageResource(icon)
        caption.text = label
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.35f
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}

/** The one round control: a pink disc to capture, pause bars while capturing. */
class RecordButton(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var recording = false
        set(v) { field = v; invalidate() }

    init { isClickable = true; isFocusable = true }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(dp(76), dp(76))

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    override fun onDraw(c: Canvas) {
        val m = width / 2f
        paint.color = Paints.ASPHALT
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(4).toFloat()
        c.drawCircle(m, m, m - dp(3), paint)
        paint.style = Paint.Style.FILL
        paint.color = Paints.SURVEY_PINK
        if (recording) {
            val r = dp(3).toFloat()
            c.drawRoundRect(m - dp(14), m - dp(16), m - dp(4), m + dp(16), r, r, paint)
            c.drawRoundRect(m + dp(4), m - dp(16), m + dp(14), m + dp(16), r, r, paint)
        } else {
            c.drawCircle(m, m, m - dp(if (isPressed) 12 else 9), paint)
        }
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}

/**
 * The pin seen from above, turned the same way as the map. Each blue line is a direction it has been
 * sighted from; the pink disc shrinks as the position firms up. Wide gaps show where to stand next.
 */
class SightingDial(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var pin: SelectedPin? = null

    fun show(p: SelectedPin) {
        if (p == pin) return
        pin = p
        contentDescription = "Sighted from ${p.bearings.size} directions"
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val p = pin ?: return
        val m = min(width, height) / 2f
        val rim = m - dp(6)
        paint.style = Paint.Style.FILL
        paint.color = Paints.CONCRETE
        c.drawCircle(m, m, rim, paint)
        paint.color = Paints.SURVEY_PINK
        paint.alpha = 70
        c.drawCircle(m, m, (rim * sqrt(p.sigma / 2f)).coerceIn(dp(7).toFloat(), rim), paint)
        paint.color = Paints.WATER_BLUE
        paint.strokeWidth = dp(3).toFloat()
        for (b in p.bearings) {
            val x = m + rim * sin(b); val y = m - rim * cos(b)
            c.drawLine(x, y, m, m, paint)
            c.drawCircle(x, y, dp(5).toFloat(), paint)
        }
        paint.color = Paints.SURVEY_PINK
        c.drawCircle(m, m, dp(5).toFloat(), paint)
    }
}

/** Controls while capturing. */
class CaptureDeck(context: Context) : LinearLayout(context) {
    private val area = context.text(28f, sign = true)
    private val detail = context.text(15f, Paints.WORN)
    private val gps = context.text(20f, sign = true).apply { gravity = Gravity.END }
    private val gpsDetail = context.text(15f, Paints.WORN).apply { gravity = Gravity.END }
    val pinType = IconButton(context, R.drawable.ic_tree, "Tree")
    val finish = IconButton(context, R.drawable.ic_check, "Finish")
    val record = RecordButton(context)

    init {
        orientation = VERTICAL
        setPadding(dp(20), dp(14), dp(20), dp(8))
        val left = LinearLayout(context).apply { orientation = VERTICAL; addView(area, below(0)); addView(detail, below(4)) }
        val right = LinearLayout(context).apply {
            orientation = VERTICAL; gravity = Gravity.END
            addView(gps, below(0)); addView(gpsDetail, below(4))
        }
        addView(LinearLayout(context).apply {
            gravity = Gravity.BOTTOM
            addView(left, LayoutParams(0, WRAP_CONTENT, 1f)); addView(right)
        })
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(pinType, LayoutParams(dp(124), WRAP_CONTENT))
            addView(FrameLayout(context).apply {
                addView(record, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            }, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(finish, LayoutParams(dp(124), WRAP_CONTENT))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    private fun below(v: Int) = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(v) }

    fun setProgress(headline: String, more: String) { area.text = headline; detail.text = more }
    fun setGps(headline: String, more: String) { gps.text = headline; gpsDetail.text = more }

    /** Between captures the Finish button offers to line up the last map instead. */
    fun setState(started: Boolean, recording: Boolean, canLineUp: Boolean = false) {
        record.recording = recording
        record.contentDescription = if (recording) "Pause capture" else if (started) "Resume capture" else "Start capture"
        if (!started && canLineUp) finish.set(R.drawable.ic_align, "Line up") else finish.set(R.drawable.ic_check, "Finish")
        finish.isEnabled = started || canLineUp
    }
}

/** Replaces the capture controls while a pin is selected. */
class PinDeck(context: Context) : LinearLayout(context) {
    private val dial = SightingDial(context)
    private val name = context.text(24f, sign = true).apply { maxLines = 1 }
    private val error = context.text(17f, sign = true)
    private val hint = context.text(15f, Paints.WORN).apply { minLines = 2; maxLines = 2 }
    val type = IconButton(context, R.drawable.ic_tree, "Type")
    val undo = IconButton(context, R.drawable.ic_undo, "Undo")
    val delete = IconButton(context, R.drawable.ic_delete, "Delete")
    val done = IconButton(context, R.drawable.ic_check, "Done")

    init {
        orientation = VERTICAL
        gravity = Gravity.BOTTOM
        isClickable = true
        setBackgroundColor(Color.WHITE)
        setPadding(dp(20), dp(12), dp(20), dp(8))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(dial, LayoutParams(dp(84), dp(84)))
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(name)
                addView(error, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
                addView(hint, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            }, LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(14) })
        })
        addView(LinearLayout(context).apply {
            for (b in listOf(type, undo, delete, done)) addView(b, LayoutParams(0, WRAP_CONTENT, 1f))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
    }

    fun show(p: SelectedPin) {
        dial.show(p)
        name.text = p.name
        type.set(p.icon, "Type")
        undo.isEnabled = p.canUndo
        error.text = when {
            p.sigma > 3 -> "Distance unknown"
            p.sigma < 1 -> "Within about ${(p.sigma * 100).toInt().coerceAtLeast(1)} cm"
            else -> "Within about %.1f m".format(p.sigma)
        }
        hint.text = when {
            p.sigma <= 0.3f -> "Good position. Drag on the camera to adjust it."
            p.bearings.size < 2 -> "Step a few metres sideways, then drag the pin back onto it."
            else -> "Sight it from a direction with no blue line yet."
        }
    }
}

/** Large targets for choosing what the next (or selected) pin marks. */
class TypePicker(context: Context, private val pick: (PinType) -> Unit) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        isClickable = true
        setBackgroundColor(Color.WHITE)
        setPadding(dp(12), dp(16), dp(12), dp(8))
        addView(context.text(20f, sign = true).apply { text = "What are you marking?"; setPadding(dp(8), 0, 0, dp(8)) })
        for (row in (PinType.PRESETS + PinType.OTHER).chunked(3)) addView(LinearLayout(context).apply {
            for (type in row) {
                addView(IconButton(context, iconFor(type), type.label).apply {
                    setOnClickListener { pick(type) }
                }, LayoutParams(0, dp(80), 1f))
            }
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}

/** Covers the screen while exporting, then shows what was saved. */
class ResultView(context: Context) : LinearLayout(context) {
    private val image = ImageView(context).apply { setBackgroundColor(Paints.CONCRETE); setPadding(dp(16), dp(16), dp(16), dp(16)) }
    private val title = context.text(30f, sign = true)
    private val body = context.text(17f).apply { setLineSpacing(0f, 1.2f); setTextIsSelectable(true) }
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        progressTintList = ColorStateList.valueOf(Paints.SURVEY_PINK)
    }
    val share = context.action("Share files", Paints.SURVEY_PINK, Color.WHITE)
    val lineUp = context.action("Line up with imagery", Paints.ASPHALT, Color.WHITE)
    val done = context.action("Done", Paints.CONCRETE, Paints.ASPHALT)

    init {
        orientation = VERTICAL
        isClickable = true
        setBackgroundColor(Color.WHITE)
        addView(image, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            addView(title)
            addView(bar, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
            addView(body, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            addView(share, LayoutParams(MATCH_PARENT, dp(56)).apply { topMargin = dp(20) })
            addView(lineUp, LayoutParams(MATCH_PARENT, dp(56)).apply { topMargin = dp(10) })
            addView(done, LayoutParams(MATCH_PARENT, dp(56)).apply { topMargin = dp(10) })
        })
    }

    fun progress(percent: Int, stage: String) {
        image.setImageBitmap(null)
        title.text = stage
        body.text = "Keep the app open until this finishes."
        bar.progress = percent
        bar.visibility = VISIBLE
        share.visibility = GONE
        lineUp.visibility = GONE
        done.visibility = GONE
    }

    fun finished(heading: String, text: String, preview: Bitmap?, canShare: Boolean, canLineUp: Boolean = false) {
        title.text = heading
        body.text = text
        image.setImageBitmap(preview)
        bar.visibility = GONE
        share.visibility = if (canShare) VISIBLE else GONE
        lineUp.visibility = if (canLineUp) VISIBLE else GONE
        done.visibility = VISIBLE
    }
}

fun Context.action(label: String, color: Int, ink: Int) = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = 18f
    typeface = SIGN
    setTextColor(ink)
    stateListAnimator = null
    background = RippleDrawable(ColorStateList.valueOf(0x33000000), GradientDrawable().apply {
        cornerRadius = dp(12).toFloat(); setColor(color)
    }, null)
}

/** A north-up picture and its edges, in metres east and north before the alignment's scale and shift. */
class Preview(val bitmap: Bitmap, val west: Double, val south: Double, val east: Double, val north: Double)

/** A small north-up picture of the finished mosaic. */
fun previewMosaic(store: CaptureStore, a: Alignment, pixels: Int = 1000): Preview? {
    val step = 4
    val n = TileKey.PX / step
    var west = Double.MAX_VALUE; var east = -Double.MAX_VALUE; var south = Double.MAX_VALUE; var north = -Double.MAX_VALUE
    val c = cos(a.yaw); val s = sin(a.yaw)
    val tiles = store.tileKeys().take(400).mapNotNull { key ->
        val data = store.loadTile(key) ?: return@mapNotNull null
        val colors = IntArray(n * n) { i ->
            val row = i / n; val col = i % n
            val o = (row * step * TileKey.PX + col * step) * 4
            if (data[o + 3].toInt() == 0) return@IntArray 0
            val x = (key.i + col / n.toDouble()) * TileKey.METERS; val z = (key.j + row / n.toDouble()) * TileKey.METERS
            val e = c * x + s * z; val no = s * x - c * z
            west = minOf(west, e); east = maxOf(east, e); south = minOf(south, no); north = maxOf(north, no)
            Color.rgb(data[o].toInt() and 255, data[o + 1].toInt() and 255, data[o + 2].toInt() and 255)
        }
        key to Bitmap.createBitmap(colors, n, n, Bitmap.Config.ARGB_8888)
    }
    if (east <= west || north <= south) return null
    val k = pixels / maxOf(east - west, north - south)
    val out = Bitmap.createBitmap(
        ((east - west) * k).toInt().coerceAtLeast(1), ((north - south) * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888
    )
    val canvas = Canvas(out)
    canvas.setMatrix(Matrix().apply {
        setValues(floatArrayOf(
            (c * k).toFloat(), (s * k).toFloat(), (-west * k).toFloat(),
            (-s * k).toFloat(), (c * k).toFloat(), (north * k).toFloat(), 0f, 0f, 1f,
        ))
    })
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    val size = TileKey.METERS
    for ((key, bitmap) in tiles) {
        canvas.drawBitmap(bitmap, null, RectF(key.i * size, key.j * size, (key.i + 1) * size, (key.j + 1) * size), paint)
    }
    return Preview(out, west, south, east, north)
}
