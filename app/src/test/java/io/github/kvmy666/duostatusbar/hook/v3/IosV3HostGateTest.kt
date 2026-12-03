package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R31g host-in-battery gate, exercised in-process with the same policy methods the Xposed hooks call
 * (the test never installs a hook).
 *
 * The host keeps the parent's stock **end** edge, grows left to the block width and is vertically
 * centred; its `measure/layout/draw` are replaced while every unregistered view stays stock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3HostGateTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val tint = 0xFF000000.toInt()

    @Before
    fun setUp() {
        // The policy tests exercise the hook bodies in-process; mark the gate usable first. A host is
        // now refused when the production gate could not install, and this is the seam for that.
        IosV3HostGate.markInstalledForTest()
    }

    @After
    fun tearDown() {
        IosV3HostGate.clear()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
    }

    /**
     * A fake vendor battery whose measure/layout/draw call the same [IosV3HostGate] policy the real
     * hooks use. `View.measure` is final, so the measure half is exercised through `onMeasure`, which
     * receives the same `measureSize` result the hook would write before skipping the original.
     */
    private class HostSpyView(context: Context) : View(context) {
        var stockDraws: Int = 0
        var stockMeasuredWidth: Int = 17
        var stockMeasuredHeight: Int = 13

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val size = IosV3HostGate.measureSize(this)
            if (size != null) {
                setMeasuredDimension(size[0], size[1])
            } else {
                setMeasuredDimension(stockMeasuredWidth, stockMeasuredHeight)
            }
        }

        override fun layout(left: Int, top: Int, right: Int, bottom: Int) {
            val edges = IosV3HostGate.rewriteLayout(this, left, top, right, bottom)
            if (edges != null) {
                super.layout(edges[0], edges[1], edges[2], edges[3])
            } else {
                super.layout(left, top, right, bottom)
            }
        }

        override fun draw(canvas: Canvas) {
            // Mirror the production draw hook so the gate records a real draw.
            if (IosV3HostGate.drawViaHook(this, canvas)) return
            stockDraws++
            canvas.drawColor(STOCK_COLOR)
            super.draw(canvas)
        }
    }

    /** A row whose right edge is fixed at its own width, like the vendor header row. */
    private class FixedEndRow(context: Context) : FrameLayout(context) {
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            for (index in 0 until childCount) {
                getChildAt(index).layout(0, 0, width, height)
            }
        }
    }

    private fun measure(view: View, width: Int = 500, height: Int = 82) {
        view.forceLayout()
        view.measure(exactly(width), exactly(height))
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun sim(slot: Int, level: Int) =
        IosV3Sim(slot = slot, subId = slot, level = level, service = IosV3Service.IN_SERVICE, dataSub = slot == 1)

    private fun state() = IosV3BlockState(
        surface = IosV3Surface.HOME,
        battery = IosV3Battery(
            level = 80,
            charging = false,
            plugged = false,
            low = false,
            powerSave = false,
            status = 3
        ),
        sims = listOf(sim(1, 3), sim(2, 2)),
        wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED),
        dataLabel = "5G",
        airplane = false,
        tint = tint
    )

    @Test
    fun `measure and layout pin the host to the block size and keep the stock end edge`() {
        val host = HostSpyView(context)
        val renderer = IosBlockView(context)
        IosV3HostGate.register(host, renderer, width = 230, height = 41)

        assertTrue(IosV3HostGate.isHost(host))
        val spec = IosV3HostGate.spec(host) ?: throw AssertionError("expected a host spec")
        assertSame(renderer, spec.renderer)
        assertEquals(230, spec.width)
        assertEquals(41, spec.height)
        assertArrayEquals(intArrayOf(230, 41), IosV3HostGate.measureSize(host))

        measure(host)
        assertEquals("the host measures the block width", 230, host.measuredWidth)
        assertEquals("the host measures the block height", 41, host.measuredHeight)

        // The parent offers 0..500 with a 10..92 vertical band; the host must stay on its END edge.
        host.layout(0, 10, 500, 92)
        assertEquals("the start grows left by the block width", 270, host.left)
        assertEquals("the stock end edge is preserved", 500, host.right)
        assertEquals("the host is vertically centred", 30, host.top)
        assertEquals("the centred height is the block height", 71, host.bottom)
        assertEquals(230, host.width)
        assertEquals(41, host.height)
        assertEquals(500, IosV3HostGate.stockEnd(host))
    }

    @Test
    fun `fifty measure and layout passes keep the size the row width and the layout params stable`() {
        val row = FixedEndRow(context)
        val host = HostSpyView(context)
        host.layoutParams = ViewGroup.LayoutParams(77, 33)
        row.addView(host)
        val params = host.layoutParams
        IosV3HostGate.register(host, IosBlockView(context), width = 230, height = 41)

        repeat(50) { pass ->
            row.forceLayout()
            host.forceLayout()
            row.measure(exactly(500), exactly(82))
            row.layout(0, 0, 500, 82)

            assertEquals("pass $pass measured width", 230, host.measuredWidth)
            assertEquals("pass $pass measured height", 41, host.measuredHeight)
            assertEquals("pass $pass laid out width", 230, host.width)
            assertEquals("pass $pass laid out height", 41, host.height)
            assertEquals("pass $pass stock end edge", 500, host.right)
            assertEquals("pass $pass row width", 500, row.width)
            assertSame("pass $pass layout params object", params, host.layoutParams)
            assertEquals("pass $pass layout params width", 77, params.width)
            assertEquals("pass $pass layout params height", 33, params.height)
        }
    }

    @Test
    fun `draw replaces the stock view with the renderer at the block size`() {
        val state = state()
        val metrics = IosBlockGeometry.measure(
            state,
            inkPx = 40f,
            density = 2f,
            config = IosV3LayoutConfig(),
            percentInside = false
        )
        assertTrue("the test block must have a real size", metrics.drawWidth > 0)
        assertTrue(metrics.drawHeight > 0)
        val renderer = IosBlockView(context).apply {
            setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        }
        val host = HostSpyView(context)
        IosV3HostGate.register(
            host,
            renderer,
            metrics.drawWidth,
            metrics.drawHeight,
            label = "home"
        )

        measure(host, metrics.drawWidth, metrics.drawHeight)
        host.layout(0, 0, metrics.drawWidth, metrics.drawHeight)

        val actual = Bitmap.createBitmap(
            metrics.drawWidth,
            metrics.drawHeight,
            Bitmap.Config.ARGB_8888
        )
        L.clearRecentForTest()
        host.draw(Canvas(actual))

        assertEquals("the stock battery draw must never run for a host", 0, host.stockDraws)
        assertEquals("the renderer is measured offscreen at the block width", metrics.drawWidth, renderer.width)
        assertEquals("the renderer is laid out offscreen at the block height", metrics.drawHeight, renderer.height)
        assertEquals("one real host draw is recorded", 1, IosV3HostGate.drawCalls(host))
        assertArrayEquals(
            intArrayOf(metrics.drawWidth, metrics.drawHeight),
            IosV3HostGate.lastDrawSize(host)
        )
        assertEquals(
            "one draw proof line names the surface and pixels",
            1,
            count(L.recentText(), "v3 host draw: surface=home calls=1 " +
                "lastPx=${metrics.drawWidth}x${metrics.drawHeight}")
        )
        println(
            "R31g host gate draw log: " +
                L.recentText().lineSequence().firstOrNull { it.contains("v3 host draw:") }
        )

        val expected = Bitmap.createBitmap(
            metrics.drawWidth,
            metrics.drawHeight,
            Bitmap.Config.ARGB_8888
        )
        IosBlockRenderer.draw(
            Canvas(expected),
            state,
            metrics,
            lowThreshold = 20,
            percentInside = false
        )
        assertSamePixels(expected, actual)
    }

    @Test
    fun `an unregistered shared-style host stays stock and is not intercepted`() {
        val host = HostSpyView(context)
        assertFalse("nothing is a host until it is registered", IosV3HostGate.isHost(host))
        assertNull(IosV3HostGate.spec(host))
        assertNull(IosV3HostGate.measureSize(host))
        assertNull(IosV3HostGate.rewriteLayout(host, 0, 0, 500, 82))

        val canvas = Canvas(Bitmap.createBitmap(500, 82, Bitmap.Config.ARGB_8888))
        assertFalse("the draw gate must leave an unregistered node alone", IosV3HostGate.drawHost(host, canvas))

        measure(host)
        host.layout(0, 0, 500, 82)
        assertEquals("the fake stock measure is untouched", 17, host.measuredWidth)
        assertEquals(13, host.measuredHeight)
        val bitmap = Bitmap.createBitmap(500, 82, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bitmap))
        assertEquals("the stock draw runs", 1, host.stockDraws)
        assertEquals("the stock fill is what was drawn", STOCK_COLOR, bitmap.getPixel(0, 0))
    }

    @Test
    fun `update keeps the renderer and stock end edge while unregister and clear remove the host`() {
        val host = HostSpyView(context)
        val renderer = IosBlockView(context)
        IosV3HostGate.register(host, renderer, width = 230, height = 41)
        IosV3HostGate.rewriteLayout(host, 0, 0, 500, 82)
        assertEquals(500, IosV3HostGate.stockEnd(host))

        IosV3HostGate.update(host, width = 240, height = 45)
        val updated = IosV3HostGate.spec(host) ?: throw AssertionError("expected an updated spec")
        assertSame(renderer, updated.renderer)
        assertEquals(240, updated.width)
        assertEquals(45, updated.height)
        assertEquals("an update must not forget the stock end edge", 500, IosV3HostGate.stockEnd(host))

        IosV3HostGate.unregister(host)
        assertFalse(IosV3HostGate.isHost(host))
        assertNull(IosV3HostGate.spec(host))
        assertNull(IosV3HostGate.stockEnd(host))

        IosV3HostGate.register(host, renderer, 230, 41)
        IosV3HostGate.clear()
        assertFalse(IosV3HostGate.isHost(host))
        assertNull(IosV3HostGate.spec(host))
    }

    @Test
    fun `willNotDraw is cleared while hosted and restored exactly on unregister and clear`() {
        val host = HostSpyView(context).apply { setWillNotDraw(true) }
        val renderer = IosBlockView(context)
        IosV3HostGate.register(host, renderer, 230, 41, label = "home")
        assertFalse("the host must be drawable while hosted", host.willNotDraw())

        IosV3HostGate.unregister(host)
        assertTrue("unregister restores the vendor flag", host.willNotDraw())

        IosV3HostGate.register(host, renderer, 230, 41, label = "home")
        assertFalse(host.willNotDraw())
        IosV3HostGate.clear()
        assertTrue("clear restores the vendor flag", host.willNotDraw())
    }

    @Test
    fun `draw counters start at zero and only a hook draw increments them`() {
        val host = HostSpyView(context)
        val renderer = IosBlockView(context)
        IosV3HostGate.register(host, renderer, 230, 41, label = "home")
        assertEquals("registration is not a draw", 0, IosV3HostGate.drawCalls(host))
        assertNull(IosV3HostGate.lastDrawSize(host))

        // The pure policy seam is not evidence of a draw.
        val canvas = Canvas(Bitmap.createBitmap(230, 41, Bitmap.Config.ARGB_8888))
        assertTrue(IosV3HostGate.drawHost(host, canvas))
        assertEquals(0, IosV3HostGate.drawCalls(host))

        assertTrue(IosV3HostGate.drawViaHook(host, canvas))
        assertEquals(1, IosV3HostGate.drawCalls(host))
        assertArrayEquals(intArrayOf(230, 41), IosV3HostGate.lastDrawSize(host))

        IosV3HostGate.clear()
        assertEquals("clear resets the draw counter", 0, IosV3HostGate.drawCalls(host))
        assertNull(IosV3HostGate.lastDrawSize(host))
    }

    @Test
    fun `registered sizes are never zero`() {
        val host = HostSpyView(context)
        IosV3HostGate.register(host, IosBlockView(context), width = 0, height = 0)
        val spec = IosV3HostGate.spec(host) ?: throw AssertionError("expected a spec")
        assertEquals("a zero block width is never used", 1, spec.width)
        assertEquals("a zero block height is never used", 1, spec.height)
        assertArrayEquals(intArrayOf(1, 1), IosV3HostGate.measureSize(host))
    }

    @Test
    fun `install state is a test seam and clear resets it`() {
        IosV3HostGate.clear()
        assertFalse(IosV3HostGate.installedForTest())
        IosV3HostGate.markInstalledForTest()
        assertTrue(IosV3HostGate.installedForTest())
        IosV3HostGate.clear()
        assertFalse(IosV3HostGate.installedForTest())
    }

    private fun count(text: String, needle: String): Int {
        var n = 0
        var i = text.indexOf(needle)
        while (i >= 0) {
            n++
            i = text.indexOf(needle, i + needle.length)
        }
        return n
    }

    private fun assertSamePixels(expected: Bitmap, actual: Bitmap) {
        assertEquals(expected.width, actual.width)
        assertEquals(expected.height, actual.height)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                val want = expected.getPixel(x, y)
                val got = actual.getPixel(x, y)
                assertEquals("red at $x,$y", android.graphics.Color.red(want), android.graphics.Color.red(got))
                assertEquals("green at $x,$y", android.graphics.Color.green(want), android.graphics.Color.green(got))
                assertEquals("blue at $x,$y", android.graphics.Color.blue(want), android.graphics.Color.blue(got))
                assertEquals("alpha at $x,$y", android.graphics.Color.alpha(want), android.graphics.Color.alpha(got))
            }
        }
    }

    private companion object {
        const val STOCK_COLOR = 0xFFFF00FF.toInt()
    }
}
