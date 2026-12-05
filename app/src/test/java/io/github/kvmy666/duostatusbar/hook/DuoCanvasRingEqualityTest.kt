package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * R36b-L2: the extracted [DuoCanvasRing] painter must produce exactly the pixels [DuoCanvasView]
 * produced before the extraction.
 *
 * For each real design (classic/old and dual/new) and each level, the view is rendered through the
 * same measure/layout/draw sequence the R35 raster tests use, and the painter is drawn straight into
 * an identical bitmap with the same [DuoVisual]. The two bitmaps must be byte-for-byte equal. This is
 * the parity gate for design §2 R1: the "thin View adapter + pure painter" split may not change a
 * single pixel.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoCanvasRingEqualityTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private companion object {
        const val W = 240
        const val H = 272
        val BG = 0xFF101018.toInt()
        val LEVELS = intArrayOf(10, 43, 50, 75, 100)
    }

    @Test
    fun `classic view and ring painter are pixel identical`() {
        assertSame(DuoPrefs.DESIGN_OLD)
    }

    @Test
    fun `dual view and ring painter are pixel identical`() {
        assertSame(DuoPrefs.DESIGN_NEW)
    }

    @Test
    fun `the view delegates drawing to the ring`() {
        val source = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoCanvasView.kt")
        assertTrue("DuoCanvasView must delegate painting to ring.draw(", source.contains("ring.draw("))
        assertFalse(
            "DuoCanvasView must not own drawArc any more; that code lives in DuoCanvasRing",
            source.contains("canvas.drawArc(")
        )
    }

    @Test
    fun `visualForDraw reuses the same instance on the normal ALL path`() {
        val v = visual(43)
        org.junit.Assert.assertSame(
            "a normal visual already has both groups at 1, so ALL must not copy it",
            v,
            visualForDraw(v, DuoPart.ALL)
        )
    }

    @Test
    fun `step reuses the visual on the normal ALL path and copies for a split part`() {
        val v = visual(43)
        val ring = DuoCanvasRing(classic = true)
        org.junit.Assert.assertSame(
            "a normal ALL step must not copy the visual",
            v,
            ring.step(v, DuoPart.ALL, 0L)
        )
        assertNotSame(
            "a split part must still produce its own visual",
            v,
            ring.step(v, DuoPart.RING, 0L)
        )
    }

    @Test
    fun `visualForDraw applies the split parts and forces ALL when a group differs`() {
        val v = visual(43)

        val ring = visualForDraw(v, DuoPart.RING)
        assertNotSame("RING must produce the part's visual", v, ring)
        assertEquals(1f, ring.ringOpacity, 0f)
        assertEquals(0f, ring.indicatorsOpacity, 0f)

        val indicators = visualForDraw(v, DuoPart.INDICATORS)
        assertNotSame("INDICATORS must produce the part's visual", v, indicators)
        assertEquals(0f, indicators.ringOpacity, 0f)
        assertEquals(1f, indicators.indicatorsOpacity, 0f)

        val faded = v.copy(ringOpacity = 0f)
        val all = visualForDraw(faded, DuoPart.ALL)
        assertNotSame("ALL must force the opacities when a group is not 1", faded, all)
        assertEquals(1f, all.ringOpacity, 0f)
        assertEquals(1f, all.indicatorsOpacity, 0f)
    }

    private fun assertSame(designStyle: String) {
        for (level in LEVELS) {
            val viewBitmap = renderView(designStyle, level)
            val ringBitmap = renderRing(designStyle, level)
            try {
                assertTrue(
                    "$designStyle level $level: DuoCanvasRing pixels differ from DuoCanvasView",
                    viewBitmap.sameAs(ringBitmap)
                )
            } finally {
                viewBitmap.recycle()
                ringBitmap.recycle()
            }
        }
    }

    /** The view exactly as the R35 raster tests render it. */
    private fun renderView(designStyle: String, level: Int): Bitmap {
        val view = DuoCanvasView(context, DuoPart.ALL, designStyle)
        view.start()
        view.render(visual(level))
        view.measure(
            View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, W, H)
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(BG)
        view.draw(canvas)
        view.teardown()
        return bitmap
    }

    /** The same snapshot stepped and drawn straight into the painter. */
    private fun renderRing(designStyle: String, level: Int): Bitmap {
        val ring = DuoCanvasRing(DuoPrefs.normalizeDesignStyle(designStyle) == DuoPrefs.DESIGN_OLD)
        val stepped = ring.step(visual(level), DuoPart.ALL, 0L)
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(BG)
        ring.draw(canvas, W, H, stepped, stepped.fgColor, DuoPart.ALL, 0L)
        return bitmap
    }

    private fun visual(level: Int): DuoVisual = DuoMapping.visual(
        level = level,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 3,
        cellLevel = 4,
        airplane = false
    )

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
