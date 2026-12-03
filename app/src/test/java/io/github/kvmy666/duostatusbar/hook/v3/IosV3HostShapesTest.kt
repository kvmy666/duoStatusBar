package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.IosBatteryReading
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import java.util.concurrent.Executor
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R31g host-shape harness. The adopted stock battery is the draw host; the gate measures it as the
 * 230x41 block, rewrites its bounds to keep the parent's stock **end** edge and draws the renderer in
 * its place. No `IosBlockView` is inserted and no child/row is reparented.
 *
 * These are the measured families the owner reports come from:
 * - AOSP `system_icons` LinearLayout with a `BatteryMeterView` at the end.
 * - Oplus QS `ConstraintLayout#quick_qs_status_icons`: the battery `batteryRemainingIcon` is 86x56 and
 *   the block at `64..294` is 230x41 (`.pm/evidence/phone-r31f/dump.txt:11249`), row width 294.
 * - Oplus keyguard/home `system_icons` and the home end-side row.
 * - HyperOS-shaped `MiuiStatusBatteryContainer`: a container that lays the battery by its measured
 *   width; the battery is the host and the container/header stay untouched.
 * - vivo-shaped end row (`LinearLayout`/`FrameLayout` end).
 * - A shared Compose node that draws a battery plus another icon: never a host, stock stays whole,
 *   `reason=node_shared`.
 *
 * Honesty boundary: `View.measure` is final and the Xposed `measure/layout/draw` hooks cannot install
 * under Robolectric, so the test host mirrors the exact policy methods the hooks call
 * ([IosV3HostGate.measureSize], [IosV3HostGate.rewriteLayout], [IosV3HostGate.drawHost]). Real parent
 * layouts still run; only the gate seam is in-process.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3HostShapesTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val density: Float get() = context.resources.displayMetrics.density

    private val state: IosV3BlockState by lazy { blockState() }
    private val metrics: IosV3Metrics by lazy {
        IosBlockGeometry.measure(
            state,
            inkPx = 40f,
            density = 2f,
            config = IosV3LayoutConfig(),
            percentInside = false
        )
    }
    private val expectedBlock: Bitmap by lazy {
        Bitmap.createBitmap(BLOCK_WIDTH, BLOCK_HEIGHT, Bitmap.Config.ARGB_8888).also { bitmap ->
            IosBlockRenderer.draw(
                Canvas(bitmap),
                state,
                metrics,
                lowThreshold = LOW_THRESHOLD,
                percentInside = false
            )
        }
    }

    @Before
    fun setUp() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        assertTrue("the renderer sentinel must draw", hasOpaquePixel(expectedBlock))
    }

    @After
    fun tearDown() {
        IosV3HostGate.clear()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        ModeKeyController.resetForTest()
    }

    // ---------------------------------------------------------------------------------------------
    // The measured families
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `aosp system_icons LinearLayout hosts the end battery`() {
        verifyShape(aospSystemIcons(), baseWidth = 500)
    }

    @Test
    fun `oplus QS ConstraintLayout hosts the battery at 64 to 294`() {
        val shape = oplusQuickQs()
        val baseline = shape.pass(QS_ROW_WIDTH)
        assertEquals("the measured QS row is 294 px", QS_ROW_WIDTH, baseline.rowWidth)
        assertEquals("the stock battery ends at 294", QS_ROW_WIDTH, endInWindow(shape.host))
        verifyShape(shape, baseWidth = QS_ROW_WIDTH, expectedLeftAtBase = 64)
    }

    @Test
    fun `oplus keyguard system_icons LinearLayout hosts the end battery`() {
        verifyShape(oplusKeyguardSystemIcons(), baseWidth = 497)
    }

    @Test
    fun `oplus home end-side row hosts the end battery`() {
        verifyShape(oplusHomeEndSide(), baseWidth = 584)
    }

    @Test
    fun `hyperOS battery container keeps the container and header untouched`() {
        val shape = hyperOsBatteryContainer()
        val containerBefore = shape.container ?: throw AssertionError("expected a container")
        val headerBefore = shape.header ?: throw AssertionError("expected a header")
        val containerParams = containerBefore.layoutParams
        val headerChildren = headerBefore.childCount
        val containerChildren = containerBefore.childCount

        verifyShape(shape, baseWidth = 600)

        assertSame("the container keeps its LayoutParams object", containerParams, containerBefore.layoutParams)
        assertEquals("the container keeps its width", CONTAINER_WIDTH, containerBefore.width)
        assertEquals("the header keeps its child count", headerChildren, headerBefore.childCount)
        assertEquals("the container keeps its child count", containerChildren, containerBefore.childCount)
    }

    @Test
    fun `vivo end row hosts the end battery`() {
        verifyShape(vivoEndRow(), baseWidth = 500)
    }

    @Test
    fun `a shared Compose node is not a host and the stock surface stays whole`() {
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val compose = SharedStatusIconsComposeView(context).apply {
            layoutParams = LinearLayout.LayoutParams(80, 34)
        }
        // The shared node draws a battery plus a signal icon in the same view; the shared shape is why
        // it can never become the host (it would be hidden with the battery).
        compose.addView(View(context).apply { tag = "battery" }, FrameLayout.LayoutParams(40, 20))
        compose.addView(View(context).apply { tag = "signal" }, FrameLayout.LayoutParams(20, 20))
        row.addView(icons)
        row.addView(compose)
        row.measure(exactly(300), exactly(63))
        row.layout(0, 0, 300, 63)
        compose.stockDraws = 0

        val engine = buildEngine()
        try {
            assertTrue(engine.start())
            assertEquals(
                AttachResult.Refused("node_shared"),
                engine.attach(IosV3Surface.HOME, row, compose)
            )
            assertEquals("node_shared", engine.snapshot().reason)
            assertNull("no host is adopted", engine.attachedHostForTest())
            assertFalse("the shared node is never registered", IosV3HostGate.isHost(compose))
            assertNull(IosV3HostGate.spec(compose))
            assertEquals("nothing is inserted", 2, row.childCount)
            assertEquals("the stock node stays visible", View.VISIBLE, compose.visibility)

            val bitmap = Bitmap.createBitmap(300, 63, Bitmap.Config.ARGB_8888)
            compose.draw(Canvas(bitmap))
            assertTrue("the stock shared node still draws", compose.stockDraws > 0)
            bitmap.recycle()
        } finally {
            engine.stop()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // One verifier for every host shape
    // ---------------------------------------------------------------------------------------------

    private fun verifyShape(shape: Shape, baseWidth: Int, expectedLeftAtBase: Int? = null) {
        // The stock end before the gate owns the layout; the pull later changes the row width and the
        // host must follow the same stock end on each pass.
        val baseline = shape.pass(baseWidth)
        assertEquals(
            "${shape.label}: stock row width",
            shape.expectedRowWidth(baseWidth),
            baseline.rowWidth
        )
        assertEquals(
            "${shape.label}: stock end before the gate",
            baseline.expectedEnd,
            endInWindow(shape.host)
        )

        val renderer = IosBlockView(context).apply {
            setBlock(state, metrics, LOW_THRESHOLD, percentInside = false)
        }
        assertTrue(
            "${shape.label}: the block 230x41 is registered",
            IosV3HostGate.register(shape.host, renderer, BLOCK_WIDTH, BLOCK_HEIGHT, label = "home")
        )
        assertFalse(
            "${shape.label}: the host is drawable while hosted",
            shape.host.willNotDraw()
        )
        val params = shape.host.layoutParams as ViewGroup.MarginLayoutParams
        val paramsBefore = params.snapshot()

        val hold = IosV3BatteryHold()
        hold.hostChildren(shape.host)
        try {
            assertEquals("${shape.label}: children hidden", View.INVISIBLE, shape.child.visibility)
            shape.host.stockDraws = 0
            shape.host.blockDraws = 0
            shape.child.drawCount = 0
            var lastFacts: ShapePass? = null

            repeat(PASSES) { pass ->
                // A pull slides the row end; the block must track it without a LayoutParams write.
                val target = if (pass < PULL_AT) baseWidth else baseWidth + PULL_DELTA
                val facts = shape.pass(target)
                lastFacts = facts
                val prefix = "${shape.label} pass $pass"

                assertEquals("$prefix: row width", shape.expectedRowWidth(target), facts.rowWidth)
                assertEquals("$prefix: host measured width", BLOCK_WIDTH, shape.host.measuredWidth)
                assertEquals("$prefix: host measured height", BLOCK_HEIGHT, shape.host.measuredHeight)
                if (pass == 0 && expectedLeftAtBase != null) {
                    assertEquals("$prefix: block start", expectedLeftAtBase, shape.host.left)
                    assertEquals("$prefix: block end", baseWidth, shape.host.right)
                }
                assertTrue(
                    "$prefix: host end=${endInWindow(shape.host)} stock end=${facts.expectedEnd}",
                    abs(endInWindow(shape.host) - facts.expectedEnd) <= END_TOLERANCE_PX
                )
                assertEquals(
                    "$prefix: the gate captured the parent's stock end",
                    shape.expectedLocalEnd(target),
                    IosV3HostGate.stockEnd(shape.host)
                )
                assertSame("$prefix: the host keeps its params object", params, shape.host.layoutParams)
                assertEquals("$prefix: no LayoutParams write", paramsBefore, params.snapshot())

                // Draw the host itself: the gate intercepts its draw and paints the renderer. Drawing the
                // whole row is not reliable under Robolectric (an unattached ViewGroup may skip
                // dispatchDraw), while the host draw is exactly the production hook point.
                val bitmap = Bitmap.createBitmap(BLOCK_WIDTH, BLOCK_HEIGHT, Bitmap.Config.ARGB_8888)
                shape.host.draw(Canvas(bitmap))
                assertFalse("$prefix: the stock battery never draws", hasColor(bitmap, STOCK_SENTINEL))
                assertTrue("$prefix: the renderer drew", hasOpaquePixel(bitmap))
                bitmap.recycle()
            }

            assertEquals("${shape.label}: the stock battery was never drawn", 0, shape.host.stockDraws)
            assertTrue("${shape.label}: the renderer drew", shape.host.blockDraws > 0)
            assertEquals("${shape.label}: hidden children never draw", 0, shape.child.drawCount)
            assertEquals(
                "${shape.label}: every pass recorded a real host draw",
                PASSES,
                IosV3HostGate.drawCalls(shape.host)
            )
            assertArrayEquals(
                "${shape.label}: the last real draw is the block size",
                intArrayOf(BLOCK_WIDTH, BLOCK_HEIGHT),
                IosV3HostGate.lastDrawSize(shape.host)
            )

            val last = lastFacts ?: throw AssertionError("no pass ran")
            println(
                "R31g host shape ${shape.label}: baseRow=${baseline.rowWidth} " +
                    "lastRow=${last.rowWidth} measured=${shape.host.measuredWidth}x" +
                    "${shape.host.measuredHeight} hostEnd=${endInWindow(shape.host)} " +
                    "stockEnd=${last.expectedEnd} params=${params.snapshot()}"
            )

            // Renderer sentinel: draw the host alone and compare with the expected block pixels.
            val actual = Bitmap.createBitmap(BLOCK_WIDTH, BLOCK_HEIGHT, Bitmap.Config.ARGB_8888)
            shape.host.draw(Canvas(actual))
            assertSamePixels(expectedBlock, actual)
            actual.recycle()

            // Settings change: the one allowed write is the end margin, applied once. It must not be
            // rewritten by later layout passes.
            val marginBefore = params.rightMargin
            applyOneShotEndMargin(shape.host, xDp = -8f)
            assertNotEquals(
                "${shape.label}: a settings change moves the end margin",
                marginBefore,
                params.rightMargin
            )
            val paramsAfter = params.snapshot()
            repeat(PASSES) { pass ->
                shape.pass(baseWidth + PULL_DELTA)
                assertEquals(
                    "${shape.label}: pass $pass after settings keeps the margin",
                    paramsAfter,
                    params.snapshot()
                )
            }
        } finally {
            hold.release(shape.host)
            IosV3HostGate.unregister(shape.host)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Shapes
    // ---------------------------------------------------------------------------------------------

    private class Shape(
        val label: String,
        val host: GatedBatteryMeterView,
        val child: SentinelChild,
        val pass: (Int) -> ShapePass,
        val expectedRowWidth: (Int) -> Int,
        val expectedLocalEnd: (Int) -> Int,
        val container: ViewGroup? = null,
        val header: ViewGroup? = null
    )

    private data class ShapePass(
        val rowWidth: Int,
        val expectedEnd: Int
    )

    private fun aospSystemIcons(): Shape {
        val row = LinearLayout(context).apply {
            id = Ids.SYSTEM_ICONS
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.RIGHT
        }
        val (host, child) = hostView(LinearLayout.LayoutParams(STOCK_WIDTH, STOCK_HEIGHT))
        row.addView(host)
        return Shape(
            label = "aosp-system_icons",
            host = host,
            child = child,
            pass = { target -> directPass(row, host, target) },
            expectedRowWidth = { it },
            expectedLocalEnd = { it }
        )
    }

    private fun oplusQuickQs(): Shape {
        val row = ConstraintLayout(context).apply { id = Ids.QUICK_QS_STATUS_ICONS }
        val (host, child) = hostView(
            ConstraintLayout.LayoutParams(STOCK_WIDTH, STOCK_HEIGHT).apply {
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            }
        )
        row.addView(host)
        return Shape(
            label = "oplus-quick_qs_status_icons",
            host = host,
            child = child,
            pass = { target -> directPass(row, host, target) },
            expectedRowWidth = { it },
            expectedLocalEnd = { it }
        )
    }

    private fun oplusKeyguardSystemIcons(): Shape {
        val row = LinearLayout(context).apply {
            id = Ids.SYSTEM_ICONS
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.RIGHT
        }
        row.addView(StatusIconContainer(context), LinearLayout.LayoutParams(40, ROW_HEIGHT))
        val (host, child) = hostView(LinearLayout.LayoutParams(STOCK_WIDTH, STOCK_HEIGHT))
        row.addView(host)
        return Shape(
            label = "oplus-keyguard-system_icons",
            host = host,
            child = child,
            pass = { target -> directPass(row, host, target) },
            expectedRowWidth = { it },
            expectedLocalEnd = { it }
        )
    }

    private fun oplusHomeEndSide(): Shape {
        val row = FrameLayout(context).apply { id = Ids.STATUS_BAR_END_SIDE }
        val (host, child) = hostView(
            FrameLayout.LayoutParams(
                STOCK_WIDTH,
                STOCK_HEIGHT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        )
        row.addView(host)
        return Shape(
            label = "oplus-home-end-side",
            host = host,
            child = child,
            pass = { target -> directPass(row, host, target) },
            expectedRowWidth = { it },
            expectedLocalEnd = { it }
        )
    }

    private fun hyperOsBatteryContainer(): Shape {
        val header = FrameLayout(context)
        val container = MeasuredWidthBatteryContainer(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                CONTAINER_WIDTH,
                ROW_HEIGHT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        }
        val (host, child) = hostView(FrameLayout.LayoutParams(STOCK_WIDTH, STOCK_HEIGHT))
        container.addView(host)
        header.addView(container)
        return Shape(
            label = "hyperos-battery-container",
            host = host,
            child = child,
            pass = { target ->
                header.forceLayout()
                container.forceLayout()
                host.forceLayout()
                header.measure(exactly(target), exactly(ROW_HEIGHT))
                header.layout(0, 0, target, ROW_HEIGHT)
                ShapePass(
                    rowWidth = container.width,
                    expectedEnd = header.right
                )
            },
            expectedRowWidth = { CONTAINER_WIDTH },
            expectedLocalEnd = { CONTAINER_WIDTH },
            container = container,
            header = header
        )
    }

    private fun vivoEndRow(): Shape {
        val row = FrameLayout(context).apply { id = Ids.VIVO_END_ROW }
        val (host, child) = hostView(
            FrameLayout.LayoutParams(
                STOCK_WIDTH,
                STOCK_HEIGHT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        )
        row.addView(host)
        return Shape(
            label = "vivo-end-row",
            host = host,
            child = child,
            pass = { target -> directPass(row, host, target) },
            expectedRowWidth = { it },
            expectedLocalEnd = { it }
        )
    }

    private fun directPass(row: ViewGroup, host: View, target: Int): ShapePass {
        row.forceLayout()
        host.forceLayout()
        row.measure(exactly(target), exactly(ROW_HEIGHT))
        row.layout(0, 0, target, ROW_HEIGHT)
        return ShapePass(
            rowWidth = row.width,
            expectedEnd = row.right
        )
    }

    private fun hostView(lp: ViewGroup.MarginLayoutParams): Pair<GatedBatteryMeterView, SentinelChild> {
        val child = SentinelChild(context)
        val host = GatedBatteryMeterView(context).apply {
            layoutParams = lp
            addView(child, FrameLayout.LayoutParams(10, 10))
        }
        return host to child
    }

    // ---------------------------------------------------------------------------------------------
    // Host stand-ins and helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Mirrors the three production hook bodies. `onMeasure` receives the same size the measure hook
     * writes; `layout` applies the same end-preserving rewrite; `draw` renders the block and never
     * touches the stock battery or its children.
     */
    private class GatedBatteryMeterView(context: Context) : FrameLayout(context) {
        var stockDraws: Int = 0
        var blockDraws: Int = 0

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val size = IosV3HostGate.measureSize(this)
            if (size != null) setMeasuredDimension(size[0], size[1]) else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        /**
         * `ViewGroup.layout` is final, so the same rewrite runs at the view's own `onLayout`: the
         * parent still measures/lays out normally, and the final frame keeps the stock end edge.
         */
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val edges = IosV3HostGate.rewriteLayout(this, left, top, right, bottom)
            if (edges != null) {
                setLeft(edges[0])
                setTop(edges[1])
                setRight(edges[2])
                setBottom(edges[3])
            }
            super.onLayout(changed, this.left, this.top, this.right, this.bottom)
        }

        override fun draw(canvas: Canvas) {
            // Real host draw through the recorder; the stock path never claims a draw.
            if (IosV3HostGate.drawViaHook(this, canvas)) {
                blockDraws++
                return
            }
            stockDraws++
            canvas.drawColor(STOCK_SENTINEL)
            super.draw(canvas)
        }
    }

    private class SentinelChild(context: Context) : View(context) {
        var drawCount: Int = 0

        override fun draw(canvas: Canvas) {
            drawCount++
            canvas.drawColor(CHILD_SENTINEL)
            super.draw(canvas)
        }
    }

    /** Lays its battery child out at the container end using the child's own measured width. */
    private class MeasuredWidthBatteryContainer(context: Context) : FrameLayout(context) {
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                val childWidth = child.measuredWidth
                val childHeight = child.measuredHeight
                val childLeft = width - childWidth
                val childTop = (height - childHeight) / 2
                child.layout(childLeft, childTop, childLeft + childWidth, childTop + childHeight)
            }
        }
    }

    /**
     * A wrong host: the shared Compose node draws a battery plus a signal icon and names the icon strip
     * (`SharedStatusIconsComposeView` / `status_bar_icons`). Its simple name still ends in `ComposeView`,
     * so the finder classifies it COMPOSE and the engine refuses it as `node_shared`.
     */
    private class SharedStatusIconsComposeView(context: Context) : FrameLayout(context) {
        var stockDraws: Int = 0

        override fun draw(canvas: Canvas) {
            stockDraws++
            canvas.drawColor(COMPOSE_SENTINEL)
            super.draw(canvas)
        }
    }

    private data class MarginSnapshot(
        val width: Int,
        val height: Int,
        val leftMargin: Int,
        val topMargin: Int,
        val rightMargin: Int,
        val bottomMargin: Int,
        val marginStart: Int,
        val marginEnd: Int
    )

    private fun ViewGroup.MarginLayoutParams.snapshot(): MarginSnapshot = MarginSnapshot(
        width = width,
        height = height,
        leftMargin = leftMargin,
        topMargin = topMargin,
        rightMargin = rightMargin,
        bottomMargin = bottomMargin,
        marginStart = marginStart,
        marginEnd = marginEnd
    )

    /** The one allowed settings write: the host's own end margin, mirroring the engine placement. */
    private fun applyOneShotEndMargin(host: View, xDp: Float) {
        val params = host.layoutParams as ViewGroup.MarginLayoutParams
        val base = if (params.marginEnd != DEFAULT_MARGIN_RELATIVE) params.marginEnd else params.rightMargin
        val end = IosV3PlacementModel.endMarginPx(base, xDp, density)
        if (params.marginEnd != DEFAULT_MARGIN_RELATIVE) params.marginEnd = end
        params.rightMargin = end
        host.requestLayout()
    }

    private fun endInWindow(view: View): Int = IosV3RowProof.endInWindow(view) ?: -1

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun hasOpaquePixel(bitmap: Bitmap): Boolean {
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (Color.alpha(bitmap.getPixel(x, y)) != 0) return true
            }
        }
        return false
    }

    private fun hasColor(bitmap: Bitmap, color: Int): Boolean {
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == color) return true
            }
        }
        return false
    }

    private fun assertSamePixels(expected: Bitmap, actual: Bitmap) {
        assertEquals(expected.width, actual.width)
        assertEquals(expected.height, actual.height)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                val want = expected.getPixel(x, y)
                val got = actual.getPixel(x, y)
                assertEquals("red at $x,$y", Color.red(want), Color.red(got))
                assertEquals("green at $x,$y", Color.green(want), Color.green(got))
                assertEquals("blue at $x,$y", Color.blue(want), Color.blue(got))
                assertEquals("alpha at $x,$y", Color.alpha(want), Color.alpha(got))
            }
        }
    }

    private fun blockState(): IosV3BlockState = IosV3BlockState(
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
            IosV3Sim(slot = 1, subId = 1, level = 3, service = IosV3Service.IN_SERVICE, dataSub = true),
            IosV3Sim(slot = 2, subId = 2, level = 2, service = IosV3Service.IN_SERVICE, dataSub = false)
        ),
        wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED),
        dataLabel = "5G",
        airplane = false,
        // The sentinel tint proves the renderer (not the stock draw) produced the pixels.
        tint = RENDER_SENTINEL
    )

    // ---- minimal engine for the shared-node refusal ---------------------------------------------

    private class EngineGateway : IosV3Gateway {
        private var callback: (() -> Unit)? = null

        override fun start(onChange: () -> Unit) {
            callback = onChange
            onChange()
        }

        override fun stop() {
            callback = null
        }

        override fun read(): IosV3Raw = IosV3Raw(
            battery = IosBatteryReading(80, plugged = false, status = 3),
            powerSave = false,
            airplane = false,
            sims = emptyList(),
            wifi = null,
            displayOverride = 0,
            dataNetworkType = 0,
            nrConnected = false,
            dataEnabled = true,
            tint = 0xFF000000.toInt()
        )
    }

    private class FakeHide : IosV3HideController {
        override val available: Boolean = true
        override fun activate(plan: IosV3HidePlan) = Unit
        override fun deactivate() = Unit
    }

    private fun buildEngine(): IosV3Engine {
        enterIos()
        val engine = IosV3Engine(
            context = context,
            systemUiPackage = "com.android.systemui",
            surface = IosV3Surface.HOME,
            gatewayFactory = { EngineGateway() },
            hideFactory = { FakeHide() },
            surfaceProver = { true },
            stockHeightProvider = { 44 },
            userListProvider = { emptySet() },
            familyProvider = { "aosp" },
            capabilityGate = { true }
        )
        engine.stateExecutor = Executor { it.run() }
        return engine
    }

    private fun enterIos() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : ModeRuntime {
                override val mode: Mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        ModeKeyController.enter(Mode.IOS)
    }

    private object Ids {
        const val SYSTEM_ICONS = 0x7f0e0001
        const val QUICK_QS_STATUS_ICONS = 0x7f0e0002
        const val STATUS_BAR_END_SIDE = 0x7f0e0003
        const val VIVO_END_ROW = 0x7f0e0004
    }

    private companion object {
        const val PASSES = 50
        const val PULL_AT = 25
        const val PULL_DELTA = 120
        const val ROW_HEIGHT = 56
        const val QS_ROW_WIDTH = 294
        const val CONTAINER_WIDTH = 230
        const val STOCK_WIDTH = 86
        const val STOCK_HEIGHT = 56
        const val BLOCK_WIDTH = 230
        const val BLOCK_HEIGHT = 41
        const val LOW_THRESHOLD = 20
        const val END_TOLERANCE_PX = 2
        const val DEFAULT_MARGIN_RELATIVE = Int.MIN_VALUE

        /** The stock battery's fill when the gate does not intercept the draw. */
        const val STOCK_SENTINEL = 0xFFFF00FF.toInt()
        const val CHILD_SENTINEL = 0xFFFF8800.toInt()
        const val COMPOSE_SENTINEL = 0xFFFF4400.toInt()

        /** Bold green: cell/Wi-Fi pieces are tinted with it, so a renderer draw is unmistakable. */
        const val RENDER_SENTINEL = 0xFF00FF00.toInt()
    }
}
