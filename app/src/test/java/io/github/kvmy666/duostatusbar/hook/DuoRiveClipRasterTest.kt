package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRegistry
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * R36b-FR: the offscreen Rive host uses lane F's F1 window clamp.
 *
 * The tree is the p151 OOS home geometry (`DuoRingClipRasterTest`):
 * `status_bar_end_side_container` 689,31..1272,135 -> `status_bar_end_side_content` 0,0..120,104 ->
 * `system_icons` 0,17..120,87 -> stock battery 0,0..96,70. At `sizePercent=135` and `DESIGN_OLD`
 * (base 96, window cap 141) the size owner is 120x136 and the row-centred top is -33, so the host would
 * sit at absolute y 15..151 and the 141 px window would cut the classic bottom dots.
 *
 * This test drives the production [DuoRuntime.start] adoption path (not a manual
 * [HostGateRegistry.register]), then draws the whole window through the production-equivalent
 * `layout`/`draw` overrides (`rewriteLayout`/`drawViaHook`, the same policies the Xposed hooks call).
 * The Animated sink is the injected fake, so the host draws the sink's 120x136 classic ring frame:
 * both the offscreen bitmap and the host box must use F1's corrected seat (`DuoSeat.clampTop`), and the
 * negative control below proves the un-clamped seat would have cut the dots.
 *
 * The v3 `BatteryMeterView` is final and cannot carry the layout/draw overrides, so the host here is
 * the F1-style `RasterBatteryView`; its simple name still satisfies `IosV3BatteryFinder`'s `BatteryView`
 * class token, so real row discovery and adoption run exactly as in production.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoRiveClipRasterTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private companion object {
        const val BASE = 96
        const val SIZE_PERCENT = 135
        const val HOME_W = 1272
        const val HOME_H = 141

        /** The stock battery height inside `system_icons`, the row the host is centred on. */
        const val STOCK_H = 70

        /** `system_icons` sits 31 + 17 px down the 141 px window. */
        const val PARENT_Y_IN_ROOT = 31 + 17

        /** Painted over the frame's transparent top-left corner so the frame path is provable. */
        val FRAME_MARKER = Color.MAGENTA
    }

    @Before
    fun setUp() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        DuoRiveState.resetForTest()
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        DuoRiveState.resetForTest()
    }

    // --------------------------------------------------------------------------- fakes

    /** The stock-view host mirroring the production `View.layout` and `View.draw` hooks. */
    private class RasterBatteryView(context: Context, private val gate: HostGateRegistry) : View(context) {
        override fun layout(left: Int, top: Int, right: Int, bottom: Int) {
            val edges = gate.rewriteLayout(this, left, top, right, bottom)
            if (edges != null) super.layout(edges[0], edges[1], edges[2], edges[3])
            else super.layout(left, top, right, bottom)
        }

        override fun draw(canvas: Canvas) {
            if (gate.drawViaHook(this, canvas)) return
            super.draw(canvas)
        }
    }

    private class FakeSink(private val w: Int, private val h: Int) : DuoRiveSink {
        val frames = HashMap<Int, Bitmap>()
        var initCalls = 0
        var releaseCalls = 0

        override fun init(): String? {
            initCalls++
            return null
        }

        override fun onState(v: DuoVisual, tints: Set<Int>) {}

        override fun frameFor(tint: Int): Bitmap? = frames[tint]

        override fun release() {
            releaseCalls++
        }
    }

    private class FakeFactory {
        var calls = 0
        var lastStyle: String? = null
        var lastW = 0
        var lastH = 0
        var last: FakeSink? = null

        val factory: (Context, String, Int, Int, (Int, Bitmap) -> Unit, (String) -> Unit) -> DuoRiveSink =
            { _, style, w, h, _, _ ->
                calls++
                lastStyle = style
                lastW = w
                lastH = h
                FakeSink(w, h).also { last = it }
            }
    }

    // --------------------------------------------------------------------------- test

    @Test
    fun `the Rive host uses F1's window clamp and draws the complete classic ring`() {
        val root = FrameLayout(context)
        val endSide = FrameLayout(context)
        val content = FrameLayout(context)
        val systemIcons = FrameLayout(context)
        clearClips(root, endSide, content, systemIcons)
        root.addView(endSide)
        endSide.addView(content)
        content.addView(systemIcons)

        val fakes = FakeFactory()
        val duo = runtime(root, fakes)
        val battery = RasterBatteryView(context, duo.gateForTest())
        systemIcons.addView(battery)

        // Children are laid out last-to-first so the parent's onLayout cannot reset a real box.
        root.layout(0, 0, HOME_W, HOME_H)
        endSide.layout(689, 31, 1272, 135)
        content.layout(0, 0, 120, 104)
        systemIcons.layout(0, 17, 120, 87)
        battery.layout(0, 0, BASE, STOCK_H)

        val frameRecycle = ArrayList<Bitmap>()
        try {
            duo.start()
            assertEquals("production discovery adopts exactly the one home row", 1, duo.rowCountForTest())
            assertTrue("the battery is the adopted host", duo.gateForTest().isHost(battery))

            val side = DuoSeat.sidePx(BASE, SIZE_PERCENT, DuoPrefs.DESIGN_OLD, HOME_H)
            val height = DuoSeat.heightPx(side)
            assertEquals("the R36b-F1 size owner at base 96 / 135 % / OLD", 120, side)
            assertEquals("the 120x136 artboard height", 136, height)

            // One sink, at the one size owner (the runtime, not a test literal, chose it).
            assertEquals("exactly one offscreen sink", 1, fakes.calls)
            assertEquals("the sink initialised once", 1, fakes.last!!.initCalls)
            assertEquals(DuoPrefs.DESIGN_OLD, fakes.lastStyle)
            assertEquals("the sink width is the DuoSeat side", side, fakes.lastW)
            assertEquals("the sink height is the DuoSeat height", height, fakes.lastH)
            val spec = duo.gateForTest().spec(battery)!!
            assertEquals("one size owner: gate width", side, spec.width)
            assertEquals("one size owner: gate height", height, spec.height)

            // The production layout hook now rewrites the stock 96x70 box to the seat.
            battery.layout(0, 0, BASE, STOCK_H)
            assertEquals("the host layout width is the DuoSeat side", side, battery.width)
            assertEquals("the host layout height is the DuoSeat height", height, battery.height)

            // Drive a visual and paint the offscreen classic frame the sink would have rendered.
            val v = visual(level = 50)
            duo.render(v) { BarTint.WHITE }
            val inner = duo.renderersForTest().single()
            val tint = inner.tint
            val frame = Bitmap.createBitmap(side, height, Bitmap.Config.ARGB_8888)
            frameRecycle += frame
            DuoCanvasRing(classic = true).draw(
                Canvas(frame),
                side,
                height,
                v,
                tint,
                DuoPart.ALL,
                SystemClock.uptimeMillis(),
                0f,
                0f
            )
            frame.setPixel(0, 0, FRAME_MARKER)
            fakes.last!!.frames[tint] = frame

            // Draw the whole window: the bitmap edge is the window surface.
            val window = Bitmap.createBitmap(HOME_W, HOME_H, Bitmap.Config.ARGB_8888)
            frameRecycle += window
            root.draw(Canvas(window))
            assertEquals("the host drew once through the gate", 1, duo.gateForTest().drawCalls(battery))

            val (hostLeft, hostTop) = offsetIn(root, battery)
            val scale = side / RingGeometry.ARTBOARD_SIZE

            // (a) The host box is F1-clamped, strictly above the un-clamped row-centred top.
            val centredTop = (STOCK_H - height) / 2
            val expectedTop = DuoSeat.clampTop(
                centredTop = centredTop,
                rootHeight = HOME_H,
                parentYInRoot = PARENT_Y_IN_ROOT,
                height = height
            )
            assertEquals("R36b-FR: the host uses F1's clamped top", expectedTop, battery.top)
            assertTrue(
                "the clamp moves the host above the un-clamped top $centredTop",
                battery.top < centredTop
            )
            assertTrue(
                "the host bottom stays inside the 141 px window (abs ${hostTop + height})",
                hostTop + height <= HOME_H
            )
            assertEquals("at size 135 the clamped bottom lands exactly on the window edge", HOME_H, hostTop + height)

            // (b) Negative control: without F1 the lowest classic dot would be cut by the surface.
            val lowestDotY = RingGeometry.CLASSIC_CELL_DOT_POSITIONS.maxOf { it[1] }
            val unClampedAbsoluteTop = PARENT_Y_IN_ROOT + centredTop
            val unClampedLowestInk = unClampedAbsoluteTop +
                RingGeometry.RING_CENTER_Y * scale +
                lowestDotY * scale +
                RingGeometry.CLASSIC_DOT_RADIUS * scale
            assertTrue(
                "without F1 the lowest dot would reach y=$unClampedLowestInk, past the $HOME_H px window",
                unClampedLowestInk > HOME_H
            )

            // (c) Every classic dot centre and its lowest row are inside the window and carry ink.
            assertDotsComplete(window, hostLeft, hostTop, side, "R36b-FR home")

            // (d) The frame path (not Canvas) was drawn at the host bounds.
            val dx = inner.drawDx
            val dy = inner.drawDy
            assertEquals(
                "the Rive frame is drawn at the host's seat",
                FRAME_MARKER,
                window.getPixel(hostLeft + dx.roundToInt(), hostTop + dy.roundToInt())
            )
        } finally {
            duo.stop()
            frameRecycle.forEach { it.recycle() }
            root.removeAllViews()
        }
    }

    // --------------------------------------------------------------------------- fixtures

    private fun runtime(root: FrameLayout, fakes: FakeFactory): DuoRuntime = DuoRuntime(
        context = context,
        classLoader = context.classLoader,
        registry = ActiveRegistry(),
        roots = DuoRoots(home = { root }, bar = { root }),
        settingsProvider = { settings() },
        featuresProvider = { features() },
        surfaces = setOf(IosV3Surface.HOME),
        installHooks = false,
        startMonitor = false,
        riveFactory = fakes.factory
    )

    private fun settings() = ModuleSettings.DEFAULT.copy(
        enabled = true,
        sizePercent = SIZE_PERCENT,
        designStyle = DuoPrefs.DESIGN_OLD,
        offsetX = 0,
        lockRing = false,
        splitIndicators = false,
        indicatorsOffsetX = 0,
        hiddenStockIcons = "",
        hideOtherIcons = false
    )

    private fun features() = FeatureSet(
        BarOwner.DUO,
        DuoRenderer.RIVE,
        setOf(DuoFeature.RING),
        SharedHook.entries.toSet()
    )

    private fun visual(level: Int) = DuoMapping.visual(
        level = level,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 2,
        cellLevel = 4,
        airplane = false,
        fgColor = BarTint.WHITE
    )

    private fun clearClips(vararg views: FrameLayout) {
        for (view in views) {
            view.clipChildren = false
            view.clipToPadding = false
        }
    }

    /** The view's (x, y) inside [root], by summing each child's left/top up to the root. */
    private fun offsetIn(root: View, view: View): Pair<Int, Int> {
        var x = 0
        var y = 0
        var node: View = view
        while (node !== root) {
            val parent = node.parent as? View ?: break
            x += node.left
            y += node.top
            node = parent
        }
        return x to y
    }

    /** The F1 dot check: every classic centre and its lowest row land on ink inside the window. */
    private fun assertDotsComplete(
        bitmap: Bitmap,
        hostLeft: Int,
        hostTop: Int,
        hostWidth: Int,
        label: String
    ) {
        val scale = hostWidth / RingGeometry.ARTBOARD_SIZE
        val ringCx = hostLeft + hostWidth / 2f
        val ringCy = hostTop + RingGeometry.RING_CENTER_Y * scale
        val radius = RingGeometry.CLASSIC_DOT_RADIUS * scale
        for (i in RingGeometry.CLASSIC_CELL_DOT_POSITIONS.indices) {
            val p = RingGeometry.CLASSIC_CELL_DOT_POSITIONS[i]
            val dotCx = ringCx + p[0] * scale
            val dotCy = ringCy + p[1] * scale
            val cx = dotCx.roundToInt()
            val cy = dotCy.roundToInt()
            val low = floor(dotCy + radius - 1f).toInt()
            assertTrue(
                "$label dot $i centre ($cx,$cy) must be inside ${bitmap.width}x${bitmap.height}",
                cx in 0 until bitmap.width && cy in 0 until bitmap.height
            )
            assertTrue("$label dot $i centre ($cx,$cy) must be ink", alpha(bitmap, cx, cy) > 0)
            assertTrue(
                "$label dot $i lowest row ($cx,$low) must be inside ${bitmap.width}x${bitmap.height}",
                cx in 0 until bitmap.width && low in 0 until bitmap.height
            )
            assertTrue("$label dot $i lowest row ($cx,$low) must be ink", alpha(bitmap, cx, low) > 0)
        }
    }

    private fun alpha(bitmap: Bitmap, x: Int, y: Int): Int {
        if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) return -1
        return bitmap.getPixel(x, y) ushr 24
    }
}
