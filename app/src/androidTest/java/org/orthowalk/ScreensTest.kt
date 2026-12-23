package org.orthowalk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Draws each panel offscreen with realistic content, checks nothing is cut off, and saves PNGs for review. */
@RunWith(AndroidJUnit4::class)
class ScreensTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun render(name: String, height: Int = 0, build: (Context) -> View) = instrumentation.runOnMainSync {
        val context = ContextThemeWrapper(instrumentation.targetContext, R.style.AppTheme)
        val view = build(context)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            if (height > 0) View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY) else View.MeasureSpec.UNSPECIFIED
        )
        view.layout(0, 0, 1080, view.measuredHeight)
        val bitmap = Bitmap.createBitmap(1080, view.measuredHeight, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap).apply { drawColor(Color.WHITE) })
        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "screens").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        checkText(view)
    }

    private fun checkText(v: View) {
        if (v is android.widget.TextView && v.visibility == View.VISIBLE && v.layout != null) {
            for (i in 0 until v.layout.lineCount) assertEquals("cut off: ${v.text}", 0, v.layout.getEllipsisCount(i))
            assertTrue("clipped: ${v.text}", v.layout.height <= v.height)
            if (v.maxLines == 1) assertTrue("too wide: ${v.text}", v.layout.getLineWidth(0) <= v.width + 1)
        }
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) checkText(v.getChildAt(i))
    }

    @Test fun everyPickerChoiceAppliesItself() = instrumentation.runOnMainSync {
        val picked = ArrayList<PinType>()
        fun click(v: View) {
            if (v is IconButton) v.performClick()
            else if (v is android.view.ViewGroup) for (i in 0 until v.childCount) click(v.getChildAt(i))
        }
        click(TypePicker(ContextThemeWrapper(instrumentation.targetContext, R.style.AppTheme)) { picked.add(it) })
        assertEquals(PinType.PRESETS + PinType.OTHER, picked)
        assertTrue(PinType.OTHER.tags.isEmpty())
    }

    @Test fun panels() {
        render("capture") { CaptureDeck(it).apply {
            setProgress("127 m²", "219 photos, 3 pins"); setGps("GPS ±4 m", "Good"); setState(true, true)
            pinType.set(R.drawable.ic_corner, "Building corner")
        } }
        render("ready") { CaptureDeck(it).apply {
            setProgress("Ready", "Tap the pink button to start"); setGps("GPS ±56 m", "Too rough to use"); setState(false, false)
        } }
        render("pin-new") { PinDeck(it).apply { show(SelectedPin("Tree 1", R.drawable.ic_tree, 14f, false, listOf(3.3f))) } }
        render("pin-good") { PinDeck(it).apply {
            show(SelectedPin("Building corner 12", R.drawable.ic_corner, .24f, true, listOf(3.3f, 4.2f, 2.1f)))
        } }
        render("picker") { TypePicker(it) {} }
        val a = Alignment(LocalFrame(45.0, -93.0), 0.0, 0.0, 0.0, 10, 3.6)
        render("result", 2200) { c ->
            val dir = File(c.cacheDir, "screens-store").apply { deleteRecursively() }
            val store = CaptureStore(dir)
            // Red to the east, green to the south, so orientation is visible and checked.
            val tile = ByteArray(Mosaic.BYTES) { i ->
                val x = i / 4 % 512; val z = i / 4 / 512
                when (i % 4) { 0 -> if (x > 255) -1 else 90; 1 -> if (z > 255) -1 else 90; 2 -> 90; else -> -1 }.toByte()
            }
            store.saveTile(TileKey(0, 0), tile); store.close()
            val preview = previewMosaic(store, a)!!.bitmap
            assertEquals(255, Color.red(preview.getPixel(preview.width - 50, 50)))
            assertEquals(255, Color.green(preview.getPixel(50, preview.height - 50)))
            ResultView(c).apply {
                finished("Saved to Downloads", "Includes 3 pins. GPS fixes were typically 3.6 m from the fitted track. " +
                    "Line it up with imagery before tracing.", preview, true, canLineUp = true)
            }
        }
        render("align", 2200) { c ->
            AlignView(c).apply {
                val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
                open(SavedMap(c.cacheDir, a, c.cacheDir), Preview(bitmap, -20.0, -10.0, 20.0, 10.0), emptyList(), imagery = false)
            }
        }
        render("exporting", 2200) { ResultView(it).apply { progress(45, "Lining up the photos") } }
    }
}
