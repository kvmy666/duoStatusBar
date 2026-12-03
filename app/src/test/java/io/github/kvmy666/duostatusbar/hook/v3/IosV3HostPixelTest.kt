package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R31g blank-host pixel proof.
 *
 * The phone's battery host is a `ViewGroup` with `WILL_NOT_DRAW`, so the hardware renderer reaches
 * `ViewGroup.dispatchDraw` and never `View.draw`. This test renders through the real
 * `ViewGroup.draw -> dispatchDraw` chain (the test double mirrors the production dispatchDraw hook:
 * `IosV3HostGate.drawViaHook` then skip super) into an ARGB_8888 bitmap and asserts the renderer's
 * pixels replaced the stock child's pixels. The plain `View.draw` path and the unregistered/shared
 * case are covered too.
 *
 * The stock child fills [STOCK_RED]; the renderer tint is [RENDER_GREEN]. A host that still showed red
 * would be the exact blank/broken phone symptom.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3HostPixelTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val state: IosV3BlockState by lazy {
        IosV3BlockState(
            surface = IosV3Surface.HOME,
            battery = IosV3Battery(
                level = 80,
                charging = false,
                plugged = false,
                low = false,
                powerSave = false,
                status = 3
            ),
            sims = listOf(
                IosV3Sim(1, 1, 3, IosV3Service.IN_SERVICE, dataSub = true),
                IosV3Sim(2, 2, 2, IosV3Service.IN_SERVICE, dataSub = false)
            ),
            wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED),
            dataLabel = "5G",
            airplane = false,
            tint = RENDER_GREEN
        )
    }

    private val metrics: IosV3Metrics by lazy {
        IosBlockGeometry.measure(
            state,
            inkPx = 40f,
            density = 2f,
            config = IosV3LayoutConfig(),
            percentInside = false
        )
    }

    private val blockWidth: Int get() = metrics.drawWidth
    private val blockHeight: Int get() = metrics.drawHeight

    @Before
    fun setUp() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        assertTrue("the test block must have a real size", blockWidth > 0 && blockHeight > 0)
    }

    @After
    fun tearDown() {
        IosV3HostGate.clear()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
    }

    /**
     * The WILL_NOT_DRAW ViewGroup host: the production hardware path. `dispatchDraw` mirrors the
     * production hook by drawing the gate and returning without `super`, so the stock red child is
     * never dispatched.
     */
    private class GatedDispatchHost(context: Context) : FrameLayout(context) {
        override fun dispatchDraw(canvas: Canvas) {
            if (IosV3HostGate.drawViaHook(this, canvas)) return
            super.dispatchDraw(canvas)
        }
    }

    /** A plain `View` host mirroring the production `View.draw` hook. */
    private class GatedPlainHost(context: Context) : View(context) {
        override fun draw(canvas: Canvas) {
            if (IosV3HostGate.drawViaHook(this, canvas)) return
            canvas.drawColor(STOCK_RED)
        }
    }

    /** The stock child: paints the whole box red whenever it is really dispatched. */
    private class RedFillView(context: Context) : View(context) {
        override fun draw(canvas: Canvas) {
            canvas.drawColor(STOCK_RED)
            super.draw(canvas)
        }
    }

    /** R31i: a Wi-Fi/mobile leaf that paints red only while it is really dispatched. */
    private class SlotRedFillView(context: Context, private val slot: String) : View(context) {
        fun getSlot(): String = slot

        override fun draw(canvas: Canvas) {
            canvas.drawColor(STOCK_RED)
            super.draw(canvas)
        }
    }

    /** A row-nested icon container with the measured ignore-list shape. */
    private class PixelIgnoringContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }
    }

    private fun renderer(): IosBlockView = IosBlockView(context).apply {
        setBlock(state, metrics, LOW_THRESHOLD, percentInside = false)
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun layout(view: View) {
        view.forceLayout()
        view.measure(exactly(blockWidth), exactly(blockHeight))
        view.layout(0, 0, blockWidth, blockHeight)
    }

    private fun render(view: View): Bitmap {
        val bitmap = Bitmap.createBitmap(blockWidth, blockHeight, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    @Test
    fun `willNotDraw ViewGroup host dispatches the block and hides the red stock child`() {
        val host = GatedDispatchHost(context).apply { setWillNotDraw(true) }
        host.addView(
            RedFillView(context),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        assertTrue(IosV3HostGate.register(host, renderer(), blockWidth, blockHeight, "home"))
        assertFalse("the hosted WILL_NOT_DRAW ViewGroup is made drawable", host.willNotDraw())
        layout(host)

        val actual = render(host)
        val green = greenishPixels(actual)
        val red = exactPixels(actual, STOCK_RED)
        println(
            "R31g host pixel group: size=${blockWidth}x$blockHeight green=$green red=$red " +
                "calls=${IosV3HostGate.drawCalls(host)} lastPx=" +
                IosV3HostGate.lastDrawSize(host)?.joinToString("x")
        )
        assertTrue("the renderer must paint the block, green=$green", green > 0)
        assertEquals("the stock red child must not be dispatched", 0, red)
        assertEquals("one real draw is recorded", 1, IosV3HostGate.drawCalls(host))
        assertArrayEquals(
            intArrayOf(blockWidth, blockHeight),
            IosV3HostGate.lastDrawSize(host)
        )

        IosV3HostGate.unregister(host)
        assertTrue("the vendor WILL_NOT_DRAW flag is restored exactly", host.willNotDraw())
        assertEquals("an unregistered host records no draw", 0, IosV3HostGate.drawCalls(host))
        assertNull(IosV3HostGate.lastDrawSize(host))

        // The restored WILL_NOT_DRAW path still dispatches the stock child; no block pixels remain.
        host.setWillNotDraw(false)
        val stock = render(host)
        assertTrue("the stock child draws again", exactPixels(stock, STOCK_RED) > 0)
        assertEquals("the unregistered host never draws the block", 0, greenishPixels(stock))
        actual.recycle()
        stock.recycle()
    }

    @Test
    fun `plain View host draw is replaced by the block`() {
        val host = GatedPlainHost(context).apply { setWillNotDraw(true) }
        assertTrue(IosV3HostGate.register(host, renderer(), blockWidth, blockHeight, "home"))
        assertFalse("the hosted plain View is made drawable", host.willNotDraw())
        layout(host)

        val actual = render(host)
        val green = greenishPixels(actual)
        val red = exactPixels(actual, STOCK_RED)
        println(
            "R31g host pixel plain: size=${blockWidth}x$blockHeight green=$green red=$red " +
                "calls=${IosV3HostGate.drawCalls(host)} lastPx=" +
                IosV3HostGate.lastDrawSize(host)?.joinToString("x")
        )
        assertTrue("the renderer must paint the block, green=$green", green > 0)
        assertEquals("the stock red draw must not run", 0, red)
        assertEquals(1, IosV3HostGate.drawCalls(host))

        IosV3HostGate.unregister(host)
        assertTrue("the vendor WILL_NOT_DRAW flag is restored exactly", host.willNotDraw())
        val stock = render(host)
        assertTrue("the stock draw returns", exactPixels(stock, STOCK_RED) > 0)
        assertEquals("the unregistered plain host never draws the block", 0, greenishPixels(stock))
        actual.recycle()
        stock.recycle()
    }

    @Test
    fun `an unregistered shared host stays stock and never claims a draw`() {
        val shared = GatedDispatchHost(context)
        shared.addView(
            RedFillView(context),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        // A shared/Compose host is not registered at all; it keeps its own drawing and pixels.
        shared.setWillNotDraw(false)
        layout(shared)

        val actual = render(shared)
        val green = greenishPixels(actual)
        val red = exactPixels(actual, STOCK_RED)
        println(
            "R31g host pixel shared: size=${blockWidth}x$blockHeight green=$green red=$red " +
                "calls=${IosV3HostGate.drawCalls(shared)}"
        )
        assertTrue("the shared stock surface still draws its child, red=$red", red > 0)
        assertEquals("the shared surface never draws the block", 0, green)
        assertEquals("nothing is registered", 0, IosV3HostGate.drawCalls(shared))
        assertNull(IosV3HostGate.lastDrawSize(shared))
        actual.recycle()
    }

    @Test
    fun `a hidden row ignores and hides the stock wifi and mobile pixels`() {
        val row = LinearLayout(context)
        val container = PixelIgnoringContainer(context)
        val wifi = SlotRedFillView(context, "wifi").apply { layout(0, 0, 20, 20) }
        val mobile = SlotRedFillView(context, "mobile").apply { layout(0, 0, 20, 20) }
        container.addView(wifi, FrameLayout.LayoutParams(20, 20))
        container.addView(mobile, FrameLayout.LayoutParams(20, 20))
        row.addView(container)
        row.measure(exactly(199), exactly(63))
        row.layout(0, 0, 199, 63)

        val before = render(row)
        assertTrue("the stock Wi-Fi/mobile pixels draw before the hide", exactPixels(before, STOCK_RED) > 0)

        val hider = IosV3ViewHider()
        val proof = hider.hideRowSlots(IosV3Surface.HOME, row)

        assertTrue("the row slots are applied", proof.applied)
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertEquals("the stock leaves are GONE", View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobile.visibility)

        val after = render(row)
        assertEquals("no stock Wi-Fi/mobile pixels remain", 0, exactPixels(after, STOCK_RED))
        println(
            "R31i row pixel: slots=${proof.slots} applied=${proof.applied} " +
                "width=${proof.containerWidth} redBefore=${exactPixels(before, STOCK_RED)} redAfter=0"
        )

        hider.restoreAll()
        assertEquals("release restores the leaves", View.VISIBLE, wifi.visibility)
        assertEquals(View.VISIBLE, mobile.visibility)
        before.recycle()
        after.recycle()
    }

    private fun greenishPixels(bitmap: Bitmap): Int = countPixels(bitmap) { pixel ->
        Color.alpha(pixel) > 0 &&
            Color.green(pixel) > Color.red(pixel) &&
            Color.green(pixel) > Color.blue(pixel)
    }

    private fun exactPixels(bitmap: Bitmap, color: Int): Int =
        countPixels(bitmap) { pixel -> pixel == color }

    private fun countPixels(bitmap: Bitmap, predicate: (Int) -> Boolean): Int {
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (predicate(bitmap.getPixel(x, y))) count++
            }
        }
        return count
    }

    private companion object {
        const val LOW_THRESHOLD = 20

        /** The stock child's fill; seeing it under a host means the stock draw leaked through. */
        const val STOCK_RED = 0xFFFF0000.toInt()

        /** Bold green so a renderer draw is unmistakable. */
        const val RENDER_GREEN = 0xFF00FF00.toInt()
    }
}
