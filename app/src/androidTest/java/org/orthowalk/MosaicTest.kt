package org.orthowalk

import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Runs the real shaders on the device GPU, offscreen, against a synthetic camera image. */
@RunWith(AndroidJUnit4::class)
class MosaicTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "mosaic-test")

    @Before fun context() {
        dir.deleteRecursively()
        val display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        eglInitialize(display, IntArray(1), 0, IntArray(1), 0)
        val configs = arrayOfNulls<EGLConfig>(1)
        eglChooseConfig(
            display, intArrayOf(EGL_RENDERABLE_TYPE, 0x40, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_NONE), 0,
            configs, 0, 1, IntArray(1), 0
        )
        val context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE), 0)
        val surface = eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE), 0)
        assertTrue(eglMakeCurrent(display, surface, surface, context))
    }

    /** 1000x1000 image filled with [base], with a 40 px red square at (700, 200). */
    private fun cameraTexture(base: Int): Int {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        val texture = SurfaceTexture(id[0]).apply { setDefaultBufferSize(1000, 1000) }
        val surface = Surface(texture)
        val canvas = surface.lockCanvas(null)
        canvas.drawColor(base)
        canvas.drawRect(680f, 180f, 720f, 220f, Paint().apply { color = Color.RED })
        surface.unlockCanvasAndPost(canvas)
        texture.updateTexImage()
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        return id[0]
    }

    /** Camera looking straight down from (x, height, 1) with the image top towards -Z. */
    private fun shot(x: Float, height: Float) = Shot(
        floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f), x, height, 1f,
        1000f, 1000f, 500f, 500f, 1000f, 1000f,
        floatArrayOf(.001f, 0f, 0f), floatArrayOf(0f, .001f, 0f), Plane(0f, 0f, 0f)
    )

    private fun pixel(tile: ByteArray, x: Float, z: Float): List<Int> {
        val o = ((z / 5.12f * 512).toInt() * 512 + (x / 5.12f * 512).toInt()) * 4
        return (0..3).map { tile[o + it].toInt() and 255 }
    }

    private fun assertColor(want: Int, got: List<Int>) {
        for ((c, i) in listOf(Color.red(want) to 0, Color.green(want) to 1, Color.blue(want) to 2)) {
            assertEquals("want ${Integer.toHexString(want)} got $got", c.toDouble(), got[i].toDouble(), 12.0)
        }
        assertTrue(got[3] > 0)
    }

    @Test fun projectsKeepsBestViewAndSurvivesReload() {
        val blue = cameraTexture(Color.BLUE)
        val green = cameraTexture(Color.GREEN)
        val first = CaptureStore(dir)
        val mosaic = Mosaic().apply { createGl() }
        shot(1f, 1.5f).let { mosaic.add(it, SurfaceMesh.build(it, null), blue, first) }
        mosaic.flush(first)
        // Image (700, 200) is 0.3 m right and 0.45 m towards -Z of the point below the camera.
        var tile = first.loadTile(TileKey(0, 0))!!
        assertColor(Color.RED, pixel(tile, 1.305f, 0.555f))
        assertColor(Color.BLUE, pixel(tile, 1.005f, 1.005f))
        assertEquals(0, pixel(tile, 3f, 3f)[3])
        // 1.5 m square whose edges fall on cell centres, so allow one extra 10 cm cell each way.
        assertEquals(2.25f, mosaic.coveredSquareMeters, 0.32f)
        first.close()

        // A fresh mosaic must restore pixels and their quality from disk before adding a new view.
        val second = CaptureStore(dir)
        val reloaded = Mosaic().apply { createGl() }
        shot(1.6f, 1.5f).let { reloaded.add(it, SurfaceMesh.build(it, null), green, second) }
        reloaded.flush(second)
        tile = second.loadTile(TileKey(0, 0))!!
        assertColor(Color.BLUE, pixel(tile, 1.005f, 1.005f)) // still best seen from the first position
        assertColor(Color.GREEN, pixel(tile, 1.605f, 1.005f)) // better from the second
        second.close()
        assertEquals(GL_NO_ERROR, glGetError())
    }

    @Test fun raisedObjectLandsAtItsTruePosition() {
        // The red square is the top of a box 0.5 m high: 1.0 m from the camera, so 0.2 m right and 0.3 m up.
        val mm = ShortArray(200 * 200) { i ->
            val u = i % 200 * 5 + 2.5f; val v = i / 200 * 5 + 2.5f
            if (u in 660f..740f && v in 160f..240f) 1000 else 1500
        }
        val depth = DepthMap(200, 200, mm, floatArrayOf(5f, 0f, 0f), floatArrayOf(0f, 5f, 0f))
        val texture = cameraTexture(Color.BLUE)
        val store = CaptureStore(dir)
        val mosaic = Mosaic().apply { createGl() }
        shot(1f, 1.5f).let { mosaic.add(it, SurfaceMesh.build(it, depth), texture, store) }
        mosaic.flush(store)
        val tile = store.loadTile(TileKey(0, 0))!!
        assertColor(Color.RED, pixel(tile, 1.205f, 0.705f))
        assertEquals(0, pixel(tile, 1.305f, 0.555f)[3]) // where flat projection would have smeared it
        store.close()
    }

    @Test fun screenShadersCompile() {
        Program(OrthoRenderer.BACKGROUND_VERTEX, OrthoRenderer.BACKGROUND)
        Program(OrthoRenderer.LINE_VERTEX, OrthoRenderer.LINE)
        Program(OrthoRenderer.MARKER_VERTEX, OrthoRenderer.MARKER)
    }
}
