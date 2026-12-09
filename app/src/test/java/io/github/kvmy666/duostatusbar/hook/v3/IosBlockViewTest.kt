package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [IosBlockView] is one Canvas view per surface (`.pm/out-r26/design.md` §9/§10): it exposes one
 * combined accessibility node, draws only on a real state change, measures to the geometry metrics and
 * clears on teardown. It never writes layout params and never runs a frame loop (AGENTS C2).
 *
 * UNVERIFIED: no v3 device capture yet; the composed block's iPhone parity is unproven.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosBlockViewTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val tint = 0xFF000000.toInt()

    private fun sim(slot: Int, level: Int, service: IosV3Service = IosV3Service.IN_SERVICE) =
        IosV3Sim(slot = slot, subId = slot, level = level, service = service, dataSub = slot == 1)

    private fun state(
        sims: List<IosV3Sim> = listOf(sim(1, 3), sim(2, 2)),
        level: Int = 80
    ) = IosV3BlockState(
        surface = IosV3Surface.HOME,
        battery = IosV3Battery(
            level = level,
            charging = false,
            plugged = false,
            low = level <= 20,
            powerSave = false,
            status = 3
        ),
        sims = sims,
        wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED),
        dataLabel = "5G",
        airplane = false,
        tint = tint
    )

    private fun metrics(state: IosV3BlockState, percentInside: Boolean = false) =
        IosBlockGeometry.measure(state, 40f, 2f, IosV3LayoutConfig(), percentInside)

    private fun measure(view: View) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
    }

    @Test
    fun `accessibility description names both SIMs and the battery percent, never a phone number`() {
        val view = IosBlockView(context)
        val state = state()
        val description = IosV3Accessibility.combined(state, percentInside = false)
        view.setBlock(state, metrics(state), lowThreshold = 20, percentInside = false)
        assertEquals(description, view.contentDescription.toString())
        assertTrue(description.contains("SIM 1"))
        assertTrue(description.contains("SIM 2"))
        assertTrue(description.contains("80 percent"))
        assertFalse(Regex("\\d{5,}").containsMatchIn(description))
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, view.importantForAccessibility)
        assertFalse(view.isClickable)
        assertFalse(view.isFocusable)
    }

    @Test
    fun `the same state twice keeps the description and measured size stable`() {
        val view = IosBlockView(context)
        val state = state()
        val metrics = metrics(state)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        measure(view)
        val firstDescription = view.contentDescription.toString()
        val firstWidth = view.measuredWidth
        val firstHeight = view.measuredHeight
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        measure(view)
        assertEquals(firstDescription, view.contentDescription.toString())
        assertEquals(firstWidth, view.measuredWidth)
        assertEquals(firstHeight, view.measuredHeight)
    }

    @Test
    fun `measure follows the geometry metrics`() {
        val view = IosBlockView(context)
        val metrics = metrics(state())
        view.setBlock(state(), metrics, lowThreshold = 20, percentInside = false)
        measure(view)
        assertEquals(metrics.drawWidth, view.measuredWidth)
        assertEquals(metrics.drawHeight, view.measuredHeight)
    }

    @Test
    fun `teardown clears the state metrics and description`() {
        val view = IosBlockView(context)
        val state = state()
        view.setBlock(state, metrics(state), lowThreshold = 20, percentInside = false)
        measure(view)
        view.teardown()
        assertNull(view.contentDescription)
        measure(view)
        assertEquals(0, view.measuredWidth)
        assertEquals(0, view.measuredHeight)
    }

    /**
     * R30 addendum 2: the block is static between [IosBlockView.setBlock] changes, so it is rasterised
     * once into a cache bitmap. Drawing the view must produce exactly the same pixels as the renderer on
     * a fresh bitmap (no scaling, no extra paint), with a one-channel tolerance for rasterisation.
     */
    @Test
    fun `cached bitmap matches the renderer pixel for pixel`() {
        val state = state()
        val metrics = metrics(state)
        val view = IosBlockView(context)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.drawWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.drawHeight, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, metrics.drawWidth, metrics.drawHeight)

        val actual = Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(actual))

        val expected = Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        IosBlockRenderer.draw(Canvas(expected), state, metrics, lowThreshold = 20, percentInside = false)

        assertEquals(expected.width, actual.width)
        assertEquals(expected.height, actual.height)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                val want = expected.getPixel(x, y)
                val got = actual.getPixel(x, y)
                assertEquals("red at $x,$y", android.graphics.Color.red(want).toDouble(), android.graphics.Color.red(got).toDouble(), 1.0)
                assertEquals("green at $x,$y", android.graphics.Color.green(want).toDouble(), android.graphics.Color.green(got).toDouble(), 1.0)
                assertEquals("blue at $x,$y", android.graphics.Color.blue(want).toDouble(), android.graphics.Color.blue(got).toDouble(), 1.0)
                assertEquals("alpha at $x,$y", android.graphics.Color.alpha(want).toDouble(), android.graphics.Color.alpha(got).toDouble(), 1.0)
            }
        }
    }

    /**
     * R31g: the host gate draws the renderer offscreen, at the host canvas size, without inserting the
     * view. The direct path must bypass the cache (the poisoned cache would otherwise blit magenta) and
     * reproduce the renderer pixels exactly.
     */
    @Test
    fun `renderDirect draws the block at the host size without using the cache`() {
        val state = state()
        val metrics = metrics(state)
        val view = IosBlockView(context)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        val cache = cacheOf(view) ?: throw AssertionError("expected a cache")
        cache.eraseColor(Color.MAGENTA)
        val rendersBefore = renderCount(view)

        val actual = Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        view.renderDirect(Canvas(actual), metrics.drawWidth, metrics.drawHeight)

        assertSame("the host direct path must not rebuild or replace the cache", cache, cacheOf(view))
        assertEquals("the host direct path must not re-render the cache", rendersBefore, renderCount(view))
        val expected = Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        IosBlockRenderer.draw(Canvas(expected), state, metrics, lowThreshold = 20, percentInside = false)
        assertSamePixels(expected, actual)
    }

    /**
     * R30 addendum 2: the second draw is a cache hit. Before the cache this failed because every
     * [View.onDraw] re-ran the renderer.
     */
    @Test
    fun `a second onDraw reuses the cached bitmap`() {
        val state = state()
        val metrics = metrics(state)
        val view = IosBlockView(context)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        view.layout(0, 0, metrics.drawWidth, metrics.drawHeight)

        val afterSet = renderCount(view)
        view.draw(Canvas(Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)))
        assertEquals("the first draw must not re-render", afterSet, renderCount(view))
        view.draw(Canvas(Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)))
        assertEquals("the second draw must reuse the cache", afterSet, renderCount(view))
        assertTrue("setBlock must have rendered the cache at least once", afterSet >= 1)
    }

    /**
     * R30 review fix 2: a scaled view (or ancestor) must not blit the rasterised bitmap, because the
     * bitmap is filtered by the ancestor transform and the glyphs blur. The direct renderer is used
     * instead and the cache is neither rebuilt nor consumed.
     */
    @Test
    fun `a scaled block renders directly and leaves the cache untouched`() {
        val state = state()
        val metrics = metrics(state)
        val view = IosBlockView(context)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        view.layout(0, 0, metrics.drawWidth, metrics.drawHeight)
        view.scaleX = 1.5f
        view.scaleY = 1.5f

        val cacheBefore = cacheOf(view) ?: throw AssertionError("expected a cache")
        // Poison the cache: a blit would draw magenta, the direct renderer ignores it.
        cacheBefore.eraseColor(Color.MAGENTA)
        val rendersBefore = renderCount(view)

        val actual = Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        drawOnDraw(view, Canvas(actual))

        assertSame("the cache must not be rebuilt or replaced", cacheBefore, cacheOf(view))
        assertEquals("the direct renderer must not touch the cache counter", rendersBefore, renderCount(view))
        val expected = Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        IosBlockRenderer.draw(Canvas(expected), state, metrics, lowThreshold = 20, percentInside = false)
        assertSamePixels(expected, actual)
    }

    /** R30 review fix 2: at 1:1 the block still blits the cached bitmap. */
    @Test
    fun `an unscaled block blits the cached bitmap`() {
        val state = state()
        val metrics = metrics(state)
        val view = IosBlockView(context)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        view.layout(0, 0, metrics.drawWidth, metrics.drawHeight)
        val cache = cacheOf(view) ?: throw AssertionError("expected a cache")
        cache.eraseColor(Color.MAGENTA)
        val rendersBefore = renderCount(view)

        val actual = Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        drawOnDraw(view, Canvas(actual))

        assertEquals("the unscaled path must blit the cache", Color.MAGENTA, actual.getPixel(0, 0))
        assertEquals(
            "the unscaled path must blit the far corner too",
            Color.MAGENTA,
            actual.getPixel(metrics.drawWidth - 1, metrics.drawHeight - 1)
        )
        assertSame("the cache must not be replaced", cache, cacheOf(view))
        assertEquals("blitting must not re-render", rendersBefore, renderCount(view))
    }

    @Test
    fun `a failed host draw does not stamp the draw evidence`() {
        val state = state()
        val metrics = metrics(state)
        val view = IosBlockView(context)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        SurfaceFacts.resetForTest()
        val canvas = object : Canvas(
            Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        ) {
            override fun clipRect(left: Int, top: Int, right: Int, bottom: Int): Boolean {
                throw IllegalStateException("clip failed")
            }
        }

        assertThrows(IllegalStateException::class.java) {
            view.draw(canvas, metrics.drawWidth, metrics.drawHeight)
        }
        assertNull("a failed draw is not draw evidence", SurfaceFacts.drawStampForTest(view))
    }

    private fun drawOnDraw(view: IosBlockView, canvas: Canvas) {
        val method = IosBlockView::class.java.getDeclaredMethod("onDraw", Canvas::class.java)
        method.isAccessible = true
        method.invoke(view, canvas)
    }

    private fun cacheOf(view: IosBlockView): Bitmap? {
        val field = IosBlockView::class.java.getDeclaredField("cache")
        field.isAccessible = true
        return field.get(view) as Bitmap?
    }

    private fun assertSamePixels(expected: Bitmap, actual: Bitmap) {
        assertEquals(expected.width, actual.width)
        assertEquals(expected.height, actual.height)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                val want = expected.getPixel(x, y)
                val got = actual.getPixel(x, y)
                assertEquals(
                    "red at $x,$y",
                    Color.red(want).toDouble(), Color.red(got).toDouble(), 1.0
                )
                assertEquals(
                    "green at $x,$y",
                    Color.green(want).toDouble(), Color.green(got).toDouble(), 1.0
                )
                assertEquals(
                    "blue at $x,$y",
                    Color.blue(want).toDouble(), Color.blue(got).toDouble(), 1.0
                )
                assertEquals(
                    "alpha at $x,$y",
                    Color.alpha(want).toDouble(), Color.alpha(got).toDouble(), 1.0
                )
            }
        }
    }

    private fun renderCount(view: IosBlockView): Int {
        val field = IosBlockView::class.java.getDeclaredField("renderCount")
        field.isAccessible = true
        return field.getInt(view)
    }
}
