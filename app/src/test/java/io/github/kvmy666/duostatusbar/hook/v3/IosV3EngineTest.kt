package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.BatteryManager
import android.telephony.TelephonyManager
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.IosBatteryReading
import io.github.kvmy666.duostatusbar.hook.IosMapping
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import io.github.kvmy666.duostatusbar.hook.WifiSample
import java.io.File
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A second classic battery shape so a replaced row can be named without matching the first one. */
private class ReplacedBatteryMeterView(context: Context) : View(context)

/** A visible stock Wi-Fi leaf whose simple name carries the `wifi`/`wifiview` shape token. */
private class EngineFakeWifiView(context: Context) : FrameLayout(context) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        getChildAt(0)?.layout(0, 0, r - l, b - t)
    }
}

/** oos16-shaped icon container; both ignored slots shrink the measured width from 190 to 108. */
private class EngineIgnoringStatusIconContainer(context: Context) : FrameLayout(context) {
    @JvmField
    val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

    fun addIgnoredSlot(slot: String) {
        if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        applyMeasuredWidth()
    }

    fun removeIgnoredSlot(slot: String) {
        if (mIgnoredSlots.remove(slot)) applyMeasuredWidth()
    }

    private fun applyMeasuredWidth() {
        val width = if (mIgnoredSlots.contains("wifi") && mIgnoredSlots.contains("mobile")) 108 else 190
        layout(0, 0, width, 63)
    }
}

/** A container that advertises the ignore-list shape but cannot accept a slot (proof must fail). */
private class EngineImmutableIgnoredContainer(context: Context) : FrameLayout(context) {
    @JvmField
    val mIgnoredSlots: Set<String> = setOf("alarm_clock")
}

private class EngineSlotWifiView(context: Context) : FrameLayout(context) {
    fun getSlot(): String = "wifi"
}

private class EngineSlotMobileView(context: Context) : FrameLayout(context) {
    fun getSlot(): String = "mobile"
}

/**
 * R31i: a row-nested icon container whose measured width excludes the ignored slots (199 -> 108). It
 * deliberately does not lay itself out from `addIgnoredSlot`, so a hidden row remains `width=0` at
 * birth and only a later real measure proves the width.
 */
private class EngineRowIgnoringContainer(context: Context) : FrameLayout(context) {
    @JvmField
    val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

    var addCalls: Int = 0

    fun addIgnoredSlot(slot: String) {
        addCalls++
        if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        requestLayout()
    }

    fun removeIgnoredSlot(slot: String) {
        if (mIgnoredSlots.remove(slot)) requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = if (mIgnoredSlots.contains("wifi") && mIgnoredSlots.contains("mobile")) 108 else 199
        setMeasuredDimension(width, 63)
    }
}

/**
 * R31g host stand-in: `View.measure`/`layout` are final, so the same policy the Xposed hooks apply is
 * exercised through `onMeasure`, `layout` and `draw`. It is a real `View`, so the production host proof
 * reads the same measured size/end edge it would read on a device.
 */
private class HostBatteryMeterView(context: Context) : View(context) {
    var stockDraws: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = IosV3HostGate.measureSize(this)
        if (size != null) setMeasuredDimension(size[0], size[1]) else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun layout(left: Int, top: Int, right: Int, bottom: Int) {
        val edges = IosV3HostGate.rewriteLayout(this, left, top, right, bottom)
        if (edges != null) super.layout(edges[0], edges[1], edges[2], edges[3])
        else super.layout(left, top, right, bottom)
    }

    override fun draw(canvas: Canvas) {
        // Mirror the production draw hook: the renderer draw is recorded, the stock draw is not.
        if (IosV3HostGate.drawViaHook(this, canvas)) return
        stockDraws++
        super.draw(canvas)
    }
}

/** A host with a real child subtree, used to prove only descendants are hidden. */
private class HostBatteryMeterViewGroup(context: Context) : FrameLayout(context) {
    override fun draw(canvas: Canvas) {
        // Mirror the production draw hook so `drawCalls` records a real host draw.
        if (IosV3HostGate.drawViaHook(this, canvas)) return
        super.draw(canvas)
    }
}

/** An anonymous battery-position Compose host: a FrameLayout whose simple name ends `ComposeView`. */
private class AnonymousComposeView(context: Context) : FrameLayout(context)

/** A host whose simple name still reads as a battery but which deliberately ignores the gate policy. */
private class UngatedBatteryMeterView(context: Context) : View(context)

/** A paint whose `getTextBounds("0")` height is a fixed cap, so a clock test is not font-dependent. */
private class FixedCapPaint(private val capPx: Int) : TextPaint() {
    override fun getTextBounds(text: String, start: Int, end: Int, bounds: Rect) {
        bounds.set(0, 0, capPx, capPx)
    }
}

/** A real TextView whose clock cap is exactly [capPx], as `IosV3ClockCap` measures it. */
private class FixedCapTextView(context: Context, private val capPx: Int) : TextView(context) {
    private val capPaint = FixedCapPaint(capPx)
    override fun getPaint(): TextPaint = capPaint
}

/**
 * R31g engine: the adopted stock battery is the **host**; no `IosBlockView` is inserted into any row.
 * The renderer stays offscreen and the gate measures/lays out/draws the host. These tests exercise the
 * same production attach/state/detach paths with a gate-aware host stand-in (no Xposed hooks).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3EngineTest {

    private val direct = Executor { it.run() }
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var engine: IosV3Engine? = null

    @Before
    fun setUp() {
        // The engine refuses a host when the production gate could not install. These tests exercise
        // the Xposed hook bodies in-process through the seam, not via real hooks.
        IosV3HostGate.markInstalledForTest()
    }

    @After
    fun tearDown() {
        engine?.stop()
        engine = null
        ModeKeyController.resetForTest()
        IosV3HostGate.clear()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        IosV3LayoutPass.resetForTest()
    }

    private fun raw(
        level: Int = 80,
        charging: Boolean = true,
        wifi: WifiSample? = WifiSample(
            rssi = -55,
            calc5 = 4,
            stockBars = 3,
            dots = 3,
            on = true,
            active = true,
            validated = true,
            source = "connectionInfo"
        ),
        sims: List<IosV3RawSim> = listOf(
            IosV3RawSim(slot = 1, subId = 101, level = 4, service = IosV3Service.IN_SERVICE, dataSub = true),
            IosV3RawSim(slot = 2, subId = 102, level = 2, service = IosV3Service.IN_SERVICE, dataSub = false)
        )
    ): IosV3Raw = IosV3Raw(
        battery = IosBatteryReading(
            level,
            plugged = charging,
            status = if (charging) BatteryManager.BATTERY_STATUS_CHARGING
            else BatteryManager.BATTERY_STATUS_DISCHARGING
        ),
        powerSave = false,
        airplane = false,
        sims = sims,
        wifi = wifi,
        displayOverride = 0,
        dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE,
        nrConnected = false,
        dataEnabled = true,
        tint = Color.WHITE
    )

    private class FakeGateway(@Volatile var raw: IosV3Raw) : IosV3Gateway {
        var startCount = 0
        var stopCount = 0
        var callback: (() -> Unit)? = null

        override fun start(onChange: () -> Unit) {
            startCount++
            callback = onChange
            onChange()
        }

        override fun stop() {
            stopCount++
            callback = null
        }

        override fun read(): IosV3Raw = raw

        fun trigger() {
            callback?.invoke()
        }
    }

    private class FakeHide(override val available: Boolean = true) : IosV3HideController {
        var activateCount = 0
        var deactivateCount = 0
        var lastPlan: IosV3HidePlan? = null

        override fun activate(plan: IosV3HidePlan) {
            activateCount++
            lastPlan = plan
        }

        override fun deactivate() {
            deactivateCount++
        }
    }

    private fun enterIos() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, object : ModeFactory {
            override fun create(registry: ActiveRegistry): ModeRuntime = object : ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        ModeKeyController.enter(Mode.IOS)
    }

    private fun build(
        gateway: FakeGateway = FakeGateway(raw()),
        hide: IosV3HideController = FakeHide(),
        prover: () -> Boolean = { false },
        userListProvider: () -> Set<String>? = { emptySet() },
        percentInside: Boolean = false,
        capabilityGate: (String) -> Boolean = { true },
        familyProvider: () -> String = { "aosp" },
        lowThreshold: Int = IosMapping.FALLBACK_LOW_THRESHOLD,
        beta: () -> Boolean = { false },
        proofPost: ((View, Runnable) -> Unit)? = null,
        surface: IosV3Surface = IosV3Surface.HOME,
        stockHeight: Int? = 44,
        clockViewProvider: () -> TextView? = { null },
        sizeOwnerProvider: () -> IosV3Size? = { null },
        sizeOwnerSink: (IosV3Size, IosV3Surface) -> Unit = { _, _ -> },
        clockSizeProvider: () -> IosV3Size? = { null },
        clockSizeSink: (IosV3Size, IosV3Surface) -> Unit = { _, _ -> }
    ): IosV3Engine {
        val engine = IosV3Engine(
            context = context,
            systemUiPackage = "com.android.systemui",
            surface = surface,
            gatewayFactory = { gateway },
            hideFactory = { hide },
            surfaceProver = prover,
            clockViewProvider = clockViewProvider,
            stockHeightProvider = { stockHeight },
            percentInside = percentInside,
            lowThreshold = lowThreshold,
            userListProvider = userListProvider,
            familyProvider = familyProvider,
            capabilityGate = capabilityGate,
            beta = beta,
            proofPost = proofPost,
            sizeOwnerProvider = sizeOwnerProvider,
            sizeOwnerSink = sizeOwnerSink,
            clockSizeProvider = clockSizeProvider,
            clockSizeSink = clockSizeSink
        )
        engine.stateExecutor = direct
        this.engine = engine
        return engine
    }

    private fun fakeWifi(inkPx: Int, boxPx: Int): EngineFakeWifiView {
        val bitmap = Bitmap.createBitmap(20, boxPx, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val top = (boxPx - inkPx) / 2
        Canvas(bitmap).drawRect(5f, top.toFloat(), 15f, (top + inkPx).toFloat(), paint)
        val image = ImageView(context).apply {
            setImageDrawable(BitmapDrawable(context.resources, bitmap))
            layout(0, 0, 20, boxPx)
        }
        return EngineFakeWifiView(context).apply {
            addView(image)
            layout(0, 0, 20, boxPx)
        }
    }

    /** A stock-shaped row with the gate-aware host and a measurable Wi-Fi ink. */
    private fun hostRow(
        host: View = HostBatteryMeterView(context),
        wifi: EngineFakeWifiView = fakeWifi(inkPx = 35, boxPx = 63),
        data: View = View(context).apply { tag = "mobile_type" }
    ): LinearLayout {
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val icons = StatusIconContainer(context)
        row.addView(icons)
        row.addView(wifi)
        row.addView(host)
        row.addView(data)
        row.layout(0, 0, 125, 63)
        icons.layout(0, 0, 53, 53)
        wifi.layout(0, 0, 20, 63)
        host.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)
        return row
    }

    private fun countBlocks(view: View): Int {
        var count = if (view is IosBlockView) 1 else 0
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) count += countBlocks(view.getChildAt(index))
        }
        return count
    }

    private fun countHosts(view: View): Int {
        var count = if (IosV3HostGate.isHost(view)) 1 else 0
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) count += countHosts(view.getChildAt(index))
        }
        return count
    }

    private fun runPending(pending: ArrayDeque<Runnable>) {
        while (pending.isNotEmpty()) pending.removeFirst().run()
    }

    private fun applyHostLayout(host: View, stockWidth: Int, stockHeight: Int, blockW: Int, blockH: Int) {
        host.forceLayout()
        host.measure(
            View.MeasureSpec.makeMeasureSpec(blockW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(blockH, View.MeasureSpec.EXACTLY)
        )
        host.layout(0, 0, stockWidth, stockHeight)
    }

    /** Drives one real host draw through the same recorder the production hook uses. */
    private fun drawHost(host: View, blockW: Int, blockH: Int) {
        val bitmap = Bitmap.createBitmap(blockW, blockH, Bitmap.Config.ARGB_8888)
        try {
            host.draw(Canvas(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `start refuses off and duo, and starts only in ios`() {
        val gateway = FakeGateway(raw())
        val hide = FakeHide()
        val refused = build(gateway, hide)

        L.clearRecentForTest()
        assertFalse(refused.start())
        assertEquals("mode_off", refused.snapshot().reason)
        assertFalse(refused.snapshot().active)
        assertEquals(0, hide.activateCount)
        val refusedLog = L.recentText()
        assertEquals(1, count(refusedLog, "v3 engine: refused reason=mode_off"))
        assertFalse(refusedLog.contains("v3 size:"))
        assertFalse(refusedLog.contains("v3 hide:"))

        ModeKeyController.attachLegacyDuo { }
        assertFalse(refused.start())
        assertEquals("mode_duo", refused.snapshot().reason)
        assertFalse(refused.snapshot().active)

        enterIos()
        L.clearRecentForTest()
        assertTrue(refused.start())
        assertTrue(refused.snapshot().active)
        assertEquals(IosV3Surface.HOME, refused.snapshot().surface)
        assertEquals(1, gateway.startCount)
        assertFalse(L.recentText().contains("v3 engine: refused"))
    }

    @Test
    fun `capability off refuses start and attach touches no parent`() {
        val engine = build(capabilityGate = { false })
        enterIos()

        L.clearRecentForTest()
        assertFalse(engine.start())
        assertEquals("capability_off:aosp", engine.snapshot().reason)
        assertFalse(engine.snapshot().active)
        assertEquals(1, count(L.recentText(), "v3 engine: refused reason=capability_off:aosp"))

        val parent = FrameLayout(context)
        assertEquals(AttachResult.Refused("not_active"), engine.attach(IosV3Surface.HOME, parent, null))
        assertEquals(0, parent.childCount)
    }

    @Test
    fun `attach refuses an empty surface with the finder reason`() {
        val engine = build()
        enterIos()
        assertTrue(engine.start())
        val parent = FrameLayout(context)

        assertEquals(
            AttachResult.Refused("no_battery_node"),
            engine.attach(IosV3Surface.HOME, parent, anchor = null)
        )
        assertEquals(
            AttachResult.Refused("no_battery_row"),
            engine.attach(IosV3Surface.QS, parent, anchor = null)
        )
        assertEquals(0, parent.childCount)
    }

    @Test
    fun `attach hosts the stock battery and inserts no block`() {
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)
        val childrenBefore = row.childCount

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))

        assertEquals("no view is inserted into the row", childrenBefore, row.childCount)
        assertEquals("no IosBlockView exists anywhere in the row", 0, countBlocks(row))
        assertEquals("the stock battery is the registered host", 1, countHosts(row))
        assertSame(host, engine.attachedHostForTest())
        assertSame(host, engine.attachedBatteryView())
        assertTrue(IosV3HostGate.isHost(host))
        assertEquals("the host stays visible", View.VISIBLE, host.visibility)
        assertNull("the renderer is offscreen", engine.rendererForTest()!!.parent)
        val metrics = engine.metricsForTest()!!
        val spec = IosV3HostGate.spec(host)!!
        assertEquals(metrics.drawWidth, spec.width)
        assertEquals(metrics.drawHeight, spec.height)
        assertEquals("the host keeps the stock battery end edge", 64, host.right)
        assertEquals("host", engine.snapshot().hideRoutes["battery"])
        assertTrue(engine.snapshot().attached)
        engine.stop()
        assertFalse(IosV3HostGate.isHost(host))
    }

    @Test
    fun `attach hides only the host children and restores them exactly on detach`() {
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterViewGroup(context)
        val child = View(context).apply {
            visibility = View.VISIBLE
            layoutParams = ViewGroup.LayoutParams(20, 20)
            layout(0, 0, 20, 20)
        }
        val row = hostRow(host)
        host.addView(child)
        child.layout(0, 0, 20, 20)
        val widthBefore = host.layoutParams.width
        val heightBefore = host.layoutParams.height

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))

        assertEquals("only the descendant is hidden", View.INVISIBLE, child.visibility)
        assertEquals("the host itself stays visible", View.VISIBLE, host.visibility)
        assertFalse("the host is never put on the 0x0 measure gate", IosV3MeasureGate.shouldZero(host))
        assertEquals(widthBefore, host.layoutParams.width)
        assertEquals(heightBefore, host.layoutParams.height)

        engine.stop()

        assertEquals("the children's exact visibility is restored", View.VISIBLE, child.visibility)
        assertFalse(IosV3HostGate.isHost(host))
        assertTrue(engine.snapshot().attached.not())
    }

    @Test
    fun `host proof line emits block size and hidden children once`() {
        val pending = ArrayDeque<Runnable>()
        val engine = build(prover = { true }, proofPost = { _, runnable -> pending += runnable })
        IosV3HostGate.markInstalledForTest()
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        val block = engine.metricsForTest()!!
        applyHostLayout(host, stockWidth = 64, stockHeight = 53, blockW = block.drawWidth, blockH = block.drawHeight)
        drawHost(host, block.drawWidth, block.drawHeight)
        runPending(pending)

        val log = L.recentText()
        assertTrue(log, log.contains("v3 host: surface=home"))
        assertTrue(log, log.contains("class=HostBatteryMeterView"))
        assertTrue(log, log.contains("measured=${block.drawWidth}x${block.drawHeight}"))
        assertTrue(log, log.contains("blockSize=${block.drawWidth}x${block.drawHeight}"))
        assertTrue(log, log.contains("drawn=block children=hidden"))
        assertEquals("one host line per attach", 1, count(log, "v3 host:"))
        assertEquals("the host end edge is the stock end", 64, host.right)
        assertEquals("one real host draw recorded", 1, IosV3HostGate.drawCalls(host))
        println("R31g engine host proof: " + log.lineSequence().firstOrNull { it.contains("v3 host:") })

        engine.setTint(Color.WHITE)
        (runCatching { null } ?: Unit)
        runPending(pending)
        assertTrue(engine.snapshot().host)
        assertTrue("the host is proven", engine.snapshot().hostProven)
    }

    @Test
    fun `fifty layout passes keep the row width and the child count identical`() {
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)
        val fixedRow = FrameLayout(context)
        fixedRow.addView(row, FrameLayout.LayoutParams(500, 63))
        fixedRow.layout(0, 0, 500, 63)
        row.layout(0, 0, 500, 63)
        val childrenBefore = row.childCount

        assertTrue(engine.start())
        val block = engine.metricsForTest()
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        val spec = IosV3HostGate.spec(host)!!
        val blockW = spec.width
        val blockH = spec.height

        repeat(50) { pass ->
            row.forceLayout()
            row.measure(
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
            )
            row.layout(0, 0, 500, 63)
            assertEquals("pass $pass row width", 500, row.width)
            assertEquals("pass $pass child count", childrenBefore, row.childCount)
            assertEquals("pass $pass host width", blockW, host.measuredWidth)
            assertEquals("pass $pass host height", blockH, host.measuredHeight)
            assertEquals("pass $pass no block", 0, countBlocks(row))
        }
        engine.stop()
        assertNotNull(block)
    }

    @Test
    fun `a battery-only Compose node is accepted as a host`() {
        val engine = build(prover = { true })
        enterIos()
        // AOSP 17's only anchor: `ComposeView#battery_meter_composable_view 80x34`, battery only.
        val id = 0x7f0f00ba
        val resources = NamedResources(
            context.resources,
            mapOf(id to "battery_meter_composable_view")
        )
        val composeContext = FixedResourcesContext(context, resources)
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val compose = ComposeView(composeContext).apply { setId(id) }
        row.addView(icons)
        row.addView(compose)
        row.layout(0, 0, 207, 58)
        icons.layout(0, 0, 53, 53)
        compose.layout(53, 0, 133, 34)

        assertTrue(engine.start())
        assertEquals(
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, row, compose)
        )
        assertSame("the battery-only Compose node is the host", compose, engine.attachedHostForTest())
        assertTrue("the Compose host is registered", IosV3HostGate.isHost(compose))
        assertTrue("the engine reports the host", engine.snapshot().host)
        assertEquals("nothing is inserted", 2, row.childCount)
        assertEquals("the stock node stays visible", View.VISIBLE, compose.visibility)
    }

    @Test
    fun `a status_bar_icons Compose node is not a host and the stock surface stays whole`() {
        val engine = build(prover = { true })
        enterIos()
        val id = 0x7f0f00bb
        val resources = NamedResources(
            context.resources,
            mapOf(id to "status_bar_icons")
        )
        val composeContext = FixedResourcesContext(context, resources)
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val compose = ComposeView(composeContext).apply { setId(id) }
        row.addView(icons)
        row.addView(compose)
        row.layout(0, 0, 200, 58)
        icons.layout(0, 0, 83, 53)
        compose.layout(83, 0, 163, 34)

        assertTrue(engine.start())
        assertEquals(
            AttachResult.Refused("node_shared"),
            engine.attach(IosV3Surface.HOME, row, compose)
        )
        assertEquals("nothing is inserted", 2, row.childCount)
        assertNull(engine.attachedHostForTest())
        assertFalse(IosV3HostGate.isHost(compose))
        assertEquals(View.VISIBLE, compose.visibility)
    }

    // R38 item 3 (RED): an anonymous Compose host in the battery position of an icon row is a valid
    // host. It is not battery-named, so the base treats it as a shared node and refuses node_shared.
    @Test
    fun `a battery-position anonymous Compose is a valid host`() {
        val engine = build(familyProvider = { "aosp" }, stockHeight = 44, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val stub = BatteryMeterView(context).apply { visibility = View.GONE }
        val compose = AnonymousComposeView(context)
        row.addView(icons)
        row.addView(stub)
        row.addView(compose)
        row.layout(0, 0, 232, 67)
        icons.layout(0, 0, 153, 39)
        stub.layout(0, 0, 0, 0)
        compose.layout(153, 0, 232, 67)

        assertTrue(engine.start())
        IosV3HostGate.markInstalledForTest()
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, compose))

        assertSame("the positional Compose is the host", compose, engine.attachedHostForTest())
        assertTrue("the Compose host is registered", IosV3HostGate.isHost(compose))
        assertEquals("nothing is inserted into the row", 3, row.childCount)
        assertEquals("no IosBlockView exists anywhere in the row", 0, countBlocks(row))
        assertEquals("the stock node stays visible", View.VISIBLE, compose.visibility)
    }

    @Test
    fun `a state push redraws the same host renderer and never creates a block`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        val renderer = engine.rendererForTest()!!
        val creations = engine.snapshot().creations
        val descriptionBefore = renderer.contentDescription?.toString() ?: ""

        gateway.raw = raw(level = 79)
        gateway.trigger()

        assertSame("the renderer is reused", renderer, engine.rendererForTest())
        assertEquals(creations, engine.snapshot().creations)
        assertNotSame(descriptionBefore, renderer.contentDescription?.toString())
        assertTrue(renderer.contentDescription.toString().contains("79 percent"))
        assertEquals(0, countBlocks(row))
    }

    @Test
    fun `percent inside updates the renderer and the host size`() {
        // percentInside starts false and must be applied in place, without recreating the renderer.
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        val renderer = engine.rendererForTest()!!
        assertFalse(renderer.contentDescription.toString().contains("Battery 80 percent"))

        engine.setPercentInside(true)

        assertTrue(
            "the inside option reaches the renderer: ${renderer.contentDescription}",
            renderer.contentDescription.toString().contains("Battery 80 percent")
        )
        val metrics = engine.metricsForTest()!!
        assertEquals(metrics.drawWidth, IosV3HostGate.spec(host)!!.width)
    }

    @Test
    fun `thirty rapid settings changes update the host once each and do not oscillate the row`() {
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)
        val fixedRow = FrameLayout(context)
        fixedRow.addView(row, FrameLayout.LayoutParams(500, 63))
        fixedRow.layout(0, 0, 500, 63)
        row.layout(0, 0, 500, 63)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        val widthBefore = row.width
        val childrenBefore = row.childCount
        val appliesBefore = engine.hostPlacementAppliesForTest()

        for (step in 0 until 30) {
            assertTrue(
                engine.applyLayout(
                    row,
                    IosV3Placement(-step.toFloat(), 0f),
                    IosV3LayoutConfig()
                )
            )
        }

        assertEquals(
            "one host update per settings change",
            appliesBefore + 30,
            engine.hostPlacementAppliesForTest()
        )
        assertEquals("the row width never oscillates", widthBefore, row.width)
        assertEquals(childrenBefore, row.childCount)
        assertSame(host, engine.attachedHostForTest())
        assertEquals(0, countBlocks(row))
        engine.stop()
    }

    @Test
    fun `applyLayout same placement is a no-op and a changed placement moves the host`() {
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)
        val config = IosV3LayoutConfig()
        assertTrue(engine.start())
        assertEquals(
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, row, host, IosV3Placement(10f, 0f), config)
        )
        val params = host.layoutParams as ViewGroup.MarginLayoutParams
        val endBefore = params.marginEnd
        val applies = engine.hostPlacementAppliesForTest()

        assertTrue(engine.applyLayout(row, IosV3Placement(10f, 0f), config))
        assertEquals("a same placement is not re-applied", applies, engine.hostPlacementAppliesForTest())

        assertTrue(engine.applyLayout(row, IosV3Placement(-12f, 2f), config))
        assertEquals(applies + 1, engine.hostPlacementAppliesForTest())
        assertTrue("x moves the host end margin", params.marginEnd > endBefore)
        assertEquals(IosV3PlacementModel.translationYPx(2f, context.resources.displayMetrics.density), host.translationY, 0.01f)
        engine.stop()
    }

    @Test
    fun `a replaced host row re-adopts the new stock battery with the same renderer`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val root = FrameLayout(context)
        val rowA = LinearLayout(context)
        val hostA = HostBatteryMeterView(context)
        rowA.addView(hostA)
        root.addView(rowA)
        root.layout(0, 0, 300, 100)
        rowA.layout(0, 0, 125, 53)
        hostA.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, root, hostA))
        val renderer = engine.rendererForTest()!!
        assertTrue(IosV3HostGate.isHost(hostA))

        root.removeView(rowA)
        val rowB = LinearLayout(context)
        val hostB = HostBatteryMeterView(context)
        rowB.addView(hostB)
        root.addView(rowB)
        rowB.layout(0, 0, 125, 53)
        hostB.layout(0, 0, 64, 53)

        gateway.raw = raw(level = 78)
        gateway.trigger()

        // R43-A: a state callback never re-attaches on its own; it releases the lost host and keeps
        // the renderer. The runtime's coalesced attach pass re-homes the same engine afterwards.
        assertFalse("the old host is released", IosV3HostGate.isHost(hostA))
        assertNull("the state callback leaves the engine detached", engine.attachedRow())
        assertSame("the renderer survives the release", renderer, engine.rendererForTest())

        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, root, hostB))
        assertTrue(IosV3HostGate.isHost(hostB))
        assertSame(hostB, engine.attachedHostForTest())
        assertSame("the renderer is reused", renderer, engine.rendererForTest())
        assertEquals(0, countBlocks(root))
        assertEquals("one host in the root", 1, countHosts(root))
        engine.stop()
    }

    @Test
    fun `releaseForRowAlive unregisters the host and restores the stock placement`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val root = FrameLayout(context)
        val row = LinearLayout(context)
        val host = HostBatteryMeterView(context)
        row.addView(host)
        root.addView(row)
        root.layout(0, 0, 300, 100)
        row.layout(0, 0, 125, 53)
        host.layout(0, 0, 64, 53)
        val params = host.layoutParams as ViewGroup.MarginLayoutParams
        val rightBefore = params.rightMargin
        val endBefore = params.marginEnd
        val translationBefore = host.translationY

        assertTrue(engine.start())
        assertEquals(
            AttachResult.Attached,
            engine.attach(
                IosV3Surface.HOME,
                root,
                host,
                IosV3Placement(10f, 2f),
                IosV3LayoutConfig()
            )
        )
        val renderer = engine.rendererForTest()!!
        assertTrue("the host is registered before the release", IosV3HostGate.isHost(host))

        engine.releaseForRowAlive("row_gone")

        assertFalse("the transient release unregisters the host", IosV3HostGate.isHost(host))
        assertNull("no host is recorded", engine.attachedHostForTest())
        assertNull("no row is attached", engine.attachedRow())
        assertSame("the renderer survives for the re-adopt", renderer, engine.rendererForTest())
        assertEquals("the stock translation is restored", translationBefore, host.translationY, 0f)
        assertEquals("the stock right margin is restored", rightBefore, params.rightMargin)
        assertEquals("the stock end margin is restored", endBefore, params.marginEnd)
        engine.stop()
    }

    @Test
    fun `attachForTest keeps the renderer offscreen and replaces it without leaking`() {
        val engine = build()
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))
        assertEquals("no child is inserted", 0, parent.childCount)
        val first = engine.rendererForTest()!!
        assertNull(first.parent)
        assertTrue(first.contentDescription.toString().contains("SIM 1"))

        assertEquals(AttachResult.Attached, engine.attachForTest(parent))
        val second = engine.rendererForTest()!!
        assertNotSame(first, second)
        assertEquals(0, first.contentDescription?.length ?: 0)
        assertEquals(0, parent.childCount)
    }

    @Test
    fun `stop clears listeners restores hide tears the renderer down and is idempotent`() {
        val gateway = FakeGateway(raw())
        val hide = FakeHide()
        val engine = build(gateway, hide, prover = { true })
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        assertTrue(engine.start())
        engine.attachForTest(parent)
        val renderer = engine.rendererForTest()!!
        assertEquals(1, engine.listenerCountForTest())
        assertEquals(1, hide.activateCount)

        engine.stop()

        assertEquals(0, engine.listenerCountForTest())
        assertEquals(1, hide.deactivateCount)
        assertNull(renderer.contentDescription)
        assertFalse(engine.snapshot().active)

        engine.stop()
        assertEquals(1, hide.deactivateCount)
        assertEquals(1, gateway.stopCount)
    }

    @Test
    fun `hide activates the owned union without airplane when proven`() {
        val hide = FakeHide()
        val engine = build(hide = hide, prover = { true })
        enterIos()
        engine.start()

        assertEquals(1, hide.activateCount)
        val plan = hide.lastPlan!!
        assertTrue(plan.owned.containsAll(listOf("battery", "wifi", "mobile")))
        assertFalse(plan.owned.contains("airplane"))
        assertTrue(engine.snapshot().hideActive)
    }

    @Test
    fun `a null user list never activates hide even when the surface is proven`() {
        val hide = FakeHide()
        val engine = build(hide = hide, prover = { true }, userListProvider = { null })
        enterIos()
        engine.start()
        assertEquals(0, hide.activateCount)
        assertFalse(engine.snapshot().hideActive)
    }

    @Test
    fun `the low threshold reaches the state source`() {
        val gateway = FakeGateway(raw(level = 40, charging = false))
        val engine = build(gateway, lowThreshold = 50)
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))
        val renderer = engine.rendererForTest()!!
        assertTrue(
            "a level at 40 with threshold 50 must read low: ${renderer.contentDescription}",
            renderer.contentDescription?.toString()?.contains(", low") == true
        )
    }

    @Test
    fun `the engine uses L not android util Log and runs no frame loop`() {
        val code = engineSource().readText()
        assertFalse(code.contains("android.util.Log"))
        assertFalse(code.contains("postDelayed"))
        assertFalse(code.contains("Choreographer"))
        assertEquals(1, count(code, "v3 engine: refused reason="))
    }

    private fun engineSource(): File {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosV3Engine.kt"
        return listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("IosV3Engine.kt not found from ${File(".").absolutePath}")
    }

    @Test
    fun `keyguard reuses the home owner size over its own stock height`() {
        val home = IosV3Size(
            IosV3SizeSource.STOCK_INK,
            38f,
            "stock-ink 38px box 63px",
            38,
            63,
            ownerSurface = "home",
            reusedBy = "home"
        )
        val published = ArrayList<Pair<IosV3Size, IosV3Surface>>()
        val engine = build(
            surface = IosV3Surface.KEYGUARD,
            stockHeight = 70,
            sizeOwnerProvider = { home },
            sizeOwnerSink = { size, surface -> published += size to surface }
        )
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        val log = L.recentText()
        assertTrue(
            log,
            log.contains(
                "v3 size: owner=home source=STOCK_INK inkPx=38 boxPx=63 " +
                    "reusedBy=keyguard surface=keyguard"
            )
        )
        assertFalse("a reused size is not re-published", log.contains("inkPx=70"))
        assertTrue("the provider size is not a new resolution", published.isEmpty())
        assertEquals(IosV3SizeSource.STOCK_INK, engine.snapshot().sizeSource)
    }

    @Test
    fun `a home measurement is published to the owner sink`() {
        var published: IosV3Size? = null
        val engine = build(stockHeight = 38, sizeOwnerSink = { size, _ -> published = size })
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        assertEquals(38, published?.inkPx)
        assertEquals("home", published?.ownerSurface)
        assertTrue(
            L.recentText(),
            L.recentText().contains(
                "v3 size: owner=home source=STOCK_INK inkPx=38 boxPx=0 reusedBy=home surface=home"
            )
        )
    }

    // R39-KG item 1: the field keyguard measured no stock ink and no clock (`owner=- source=NONE` then
    // `reason=size_none`), so one surface became device broken. It must reuse the published home clock.
    @Test
    fun `keyguard reuses the published clock size when it has no ink and no clock`() {
        val homeClock = IosV3Size(
            IosV3SizeSource.CLOCK,
            43f,
            "clock-cap 40px",
            43,
            0,
            ownerSurface = "home",
            reusedBy = "home"
        )
        val engine = build(
            surface = IosV3Surface.KEYGUARD,
            stockHeight = null,
            clockSizeProvider = { homeClock }
        )
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        val log = L.recentText()
        assertTrue(
            log,
            log.contains(
                "v3 size: owner=home source=CLOCK inkPx=43 boxPx=0 " +
                    "reusedBy=keyguard surface=keyguard"
            )
        )
        assertEquals(IosV3SizeSource.CLOCK, engine.snapshot().sizeSource)
    }

    @Test
    fun `a home clock measurement is published to the clock owner sink`() {
        var published: IosV3Size? = null
        val clock = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 40f)
        }
        val engine = build(
            stockHeight = null,
            clockViewProvider = { clock },
            clockSizeSink = { size, _ -> published = size }
        )
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        assertNotNull(published)
        assertEquals(IosV3SizeSource.CLOCK, published?.source)
        assertEquals("home", published?.ownerSurface)
        assertTrue("the clock ink is positive", (published?.inkPx ?: 0) > 0)
        assertEquals(IosV3SizeSource.CLOCK, engine.snapshot().sizeSource)
    }

    // R39-KG order: a non-home surface's own clock wins over a published process clock owner.
    @Test
    fun `a keyguard row clock wins over the published home clock`() {
        val clock = FixedCapTextView(context, 27).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 27f)
        }
        val homeClock = IosV3Size(
            IosV3SizeSource.CLOCK,
            43f,
            "clock-cap 40px",
            43,
            0,
            ownerSurface = "home",
            reusedBy = "home"
        )
        val engine = build(
            surface = IosV3Surface.KEYGUARD,
            stockHeight = null,
            clockViewProvider = { clock },
            clockSizeProvider = { homeClock }
        )
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        assertEquals(IosV3SizeSource.CLOCK, engine.snapshot().sizeSource)
        val log = L.recentText()
        assertTrue("the row clock cap is 27: $log", log.contains("owner=first source=CLOCK inkPx=29"))
        assertTrue(log, log.contains("reusedBy=keyguard surface=keyguard"))
        assertFalse("the published home clock is not adopted here", log.contains("inkPx=43"))
    }

    // M15 edge: HOME resolves no ink, but another surface already measured the stock ink. The home
    // bar must keep that stock-ink owner instead of adopting a clock; only HOME reaches this branch.
    @Test
    fun `home prefers a published stock ink owner over a clock when it resolves none`() {
        val keyguardInk = IosV3Size(
            IosV3SizeSource.STOCK_INK,
            36f,
            "stock-ink 36px box 0px",
            36,
            0,
            ownerSurface = "first",
            reusedBy = "keyguard"
        )
        val engine = build(
            surface = IosV3Surface.HOME,
            stockHeight = null,
            sizeOwnerProvider = { keyguardInk }
        )
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        assertEquals(IosV3SizeSource.STOCK_INK, engine.snapshot().sizeSource)
        val log = L.recentText()
        assertTrue(log, log.contains("owner=first source=STOCK_INK inkPx=36"))
        assertTrue(log, log.contains("reusedBy=home surface=home"))
    }

    @Test
    fun `attach refuses size_none when only the dimension fallback is unavailable`() {
        val engine = build(stockHeight = null, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Refused("size_none"), engine.attach(IosV3Surface.HOME, row, battery))
        assertEquals("no child is inserted", 1, row.childCount)
        assertEquals(View.VISIBLE, battery.visibility)
        assertFalse(engine.snapshot().attached)
    }

    // R39-KG item 1: prove the u1208 field order through the production attach path. The keyguard
    // attaches first with no ink and no clock (refused size_none); once the home clock is published,
    // the same row re-attaches and re-resolves instead of staying broken.
    @Test
    fun `a keyguard attach refused size_none re-resolves the published clock on the next attach`() {
        var clockOwner: IosV3Size? = null
        val engine = build(
            surface = IosV3Surface.KEYGUARD,
            stockHeight = null,
            clockSizeProvider = { clockOwner },
            prover = { true }
        )
        enterIos()
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(
            "the keyguard has no ink and no published clock yet",
            AttachResult.Refused("size_none"),
            engine.attach(IosV3Surface.KEYGUARD, row, battery)
        )
        assertFalse(engine.snapshot().attached)

        clockOwner = IosV3Size(
            IosV3SizeSource.CLOCK,
            43f,
            "clock-cap 40px",
            43,
            0,
            ownerSurface = "home",
            reusedBy = "home"
        )
        assertEquals(
            "the same row re-resolves the published clock",
            AttachResult.Attached,
            engine.attach(IosV3Surface.KEYGUARD, row, battery)
        )
        assertEquals(IosV3SizeSource.CLOCK, engine.snapshot().sizeSource)
        val log = L.recentText()
        assertTrue(
            log,
            log.contains(
                "v3 size: owner=home source=CLOCK inkPx=43 boxPx=0 " +
                    "reusedBy=keyguard surface=keyguard"
            )
        )
    }

    @Test
    fun `a host that cannot draw the block fails silent and restores the stock bar`() {
        val pending = ArrayDeque<Runnable>()
        val engine = build(prover = { true }, proofPost = { _, runnable -> pending += runnable })
        enterIos()
        val host = UngatedBatteryMeterView(context)
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        row.addView(host)
        row.layout(0, 0, 64, 53)
        host.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        IosV3HostGate.markInstalledForTest()
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        runPending(pending)

        assertFalse("a failed host is not attached", engine.snapshot().attached)
        assertEquals("host_unproven", engine.snapshot().reason)
        assertFalse(IosV3HostGate.isHost(host))
        assertEquals(View.VISIBLE, host.visibility)
        assertEquals("the stock row is whole", 1, row.childCount)
        assertEquals(0, countBlocks(row))
    }

    // R38 item 4a (RED): the row is hidden at birth, so the host proof cannot be proven yet. A visible
    // descendant on a hidden row is pending, never host_unproven (which would detach and lose the host).
    @Test
    fun `a failing host proof on a hidden row stays pending never host_unproven`() {
        val pending = ArrayDeque<Runnable>()
        val engine = build(prover = { true }, proofPost = { _, runnable -> pending += runnable })
        enterIos()
        val host = HostBatteryMeterViewGroup(context)
        val child = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(20, 20)
            layout(0, 0, 20, 20)
        }
        host.addView(child)
        val row = LinearLayout(context).apply {
            visibility = View.INVISIBLE
            alpha = 0f
        }
        row.addView(host)
        row.layout(0, 0, 64, 53)
        host.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        IosV3HostGate.markInstalledForTest()
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        val block = engine.metricsForTest()!!
        applyHostLayout(host, stockWidth = 64, stockHeight = 53, blockW = block.drawWidth, blockH = block.drawHeight)
        // The hold hid the child at attach; re-show it to reproduce the visible-descendant proof.
        child.visibility = View.VISIBLE
        runPending(pending)
        runPending(pending)

        assertTrue("a hidden row stays attached: ${engine.snapshot()}", engine.snapshot().attached)
        assertNotEquals("host_unproven", engine.snapshot().reason)
        assertFalse(engine.snapshot().hideFailures.contains("battery:host_unproven"))
        assertTrue(engine.snapshot().proof.startsWith("pending"))
    }

    // R38 item 4b (RED): the vendor restores a held child, but the draw gate suppresses it, so it
    // cannot draw over the block. That child must not fail the host proof.
    @Test
    fun `a vendor-restored child that the draw gate suppresses does not fail the host proof`() {
        val pending = ArrayDeque<Runnable>()
        val engine = build(prover = { true }, proofPost = { _, runnable -> pending += runnable })
        enterIos()
        val host = HostBatteryMeterViewGroup(context)
        val child = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(20, 20)
            layout(0, 0, 20, 20)
        }
        host.addView(child)
        val row = LinearLayout(context)
        row.addView(host)
        row.layout(0, 0, 64, 53)
        host.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        IosV3HostGate.markInstalledForTest()
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        assertEquals("the hold makes the child invisible", View.INVISIBLE, child.visibility)

        val block = engine.metricsForTest()!!
        applyHostLayout(host, stockWidth = 64, stockHeight = 53, blockW = block.drawWidth, blockH = block.drawHeight)
        drawHost(host, block.drawWidth, block.drawHeight)

        // The vendor restores the child after the layout pass; the draw gate still owns it.
        child.visibility = View.VISIBLE
        IosV3DrawGate.markInstalledForTest()
        IosV3DrawGate.register(listOf(child))
        runPending(pending)

        assertTrue("the host stays attached: ${engine.snapshot()}", engine.snapshot().attached)
        assertTrue("the draw-suppressed child does not fail the proof", engine.snapshot().hostProven)
        assertFalse(engine.snapshot().hideFailures.contains("battery:host_unproven"))
        assertTrue("a real host draw was recorded", IosV3HostGate.drawCalls(host) > 0)
    }

    @Test
    fun `an unavailable host gate refuses the host and leaves the stock bar whole`() {
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)
        val childrenBefore = row.childCount

        assertTrue(engine.start())
        // Simulate the production install having failed: the gate is present but not installed. No
        // host may be registered, and no stock child may be hidden under an un-hooked view.
        IosV3HostGate.clear()
        assertFalse(IosV3HostGate.installedForTest())
        L.clearRecentForTest()

        assertEquals(
            AttachResult.Refused("host_unavailable"),
            engine.attach(IosV3Surface.HOME, row, host)
        )
        assertFalse("the stock battery is not a host", IosV3HostGate.isHost(host))
        assertNull(engine.attachedHostForTest())
        assertEquals("nothing is inserted", childrenBefore, row.childCount)
        assertEquals("the stock battery stays visible", View.VISIBLE, host.visibility)

        val log = L.recentText()
        assertTrue(log, log.contains("v3 host: unavailable"))
        assertEquals("the unavailable warning is emitted once", 1, count(log, "v3 host: unavailable"))
    }

    @Test
    fun `a re-inflated row of the same shape is refused after a host failure`() {
        val pending = ArrayDeque<Runnable>()
        val engine = build(prover = { true }, proofPost = { _, runnable -> pending += runnable })
        enterIos()
        val row1 = LinearLayout(context)
        val host1 = UngatedBatteryMeterView(context)
        row1.addView(host1)
        row1.layout(0, 0, 64, 53)
        host1.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        IosV3HostGate.markInstalledForTest()
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row1, host1))
        runPending(pending)
        assertFalse(engine.snapshot().attached)
        assertEquals("host_unproven", engine.snapshot().reason)
        val creations = engine.snapshot().creations

        val row2 = LinearLayout(context)
        val host2 = UngatedBatteryMeterView(context)
        row2.addView(host2)
        row2.layout(0, 0, 64, 53)
        host2.layout(0, 0, 64, 53)
        assertEquals(
            AttachResult.Refused("host_unproven"),
            engine.attach(IosV3Surface.HOME, row2, host2)
        )
        assertEquals("no new renderer for a refused shape", creations, engine.snapshot().creations)
        assertEquals(View.VISIBLE, host2.visibility)
        assertEquals(0, countHosts(row2))
    }

    @Test
    fun `attach proves ignored slots for wifi and mobile and hosts the battery`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val container = EngineIgnoringStatusIconContainer(context)
        val wifi = EngineSlotWifiView(context)
        val mobile = EngineSlotMobileView(context)
        val battery = HostBatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        wifi.layoutParams = FrameLayout.LayoutParams(63, 63)
        mobile.layoutParams = FrameLayout.LayoutParams(63, 63)
        battery.layoutParams = LinearLayout.LayoutParams(64, 53)
        container.addView(wifi)
        container.addView(mobile)
        row.addView(container)
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 300, 63)
        val spec = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        container.measure(spec, heightSpec)
        container.layout(0, 0, 190, 63)
        wifi.layout(0, 0, 63, 63)
        mobile.layout(0, 0, 63, 63)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        val log = L.recentText()
        assertTrue(
            log,
            log.contains("hide=battery:host,wifi:ignored_slots,mobile:ignored_slots,data:view")
        )
        assertEquals("the battery is the visible host", View.VISIBLE, battery.visibility)
        assertTrue(IosV3HostGate.isHost(battery))
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertEquals("the ignored slots shrink the container", 108, container.width)
        assertEquals(View.GONE, wifi.visibility)
        assertTrue(
            "mobile must be hidden too: routes=${engine.snapshot().hideRoutes} log=${L.recentText()}",
            mobile.visibility == View.GONE
        )

        engine.stop()
        assertEquals(View.VISIBLE, wifi.visibility)
        assertEquals(View.VISIBLE, mobile.visibility)
        assertEquals("stop restores only our slots", listOf("alarm_clock"), container.mIgnoredSlots)
        assertEquals(190, container.width)
    }

    /** A hidden header row with a supported icon container and its Wi-Fi/mobile leaves. */
    private class HiddenRow(
        val row: LinearLayout,
        val container: EngineRowIgnoringContainer,
        val wifi: EngineSlotWifiView,
        val mobile: EngineSlotMobileView,
        val battery: HostBatteryMeterView
    )

    private fun hiddenRow(): HiddenRow {
        val row = LinearLayout(context).apply {
            visibility = View.INVISIBLE
            alpha = 0f
        }
        val container = EngineRowIgnoringContainer(context)
        val wifi = EngineSlotWifiView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
            layout(0, 0, 63, 63)
        }
        val mobile = EngineSlotMobileView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
            layout(0, 0, 63, 63)
        }
        val battery = HostBatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
            layout(0, 0, 64, 53)
        }
        container.addView(wifi)
        container.addView(mobile)
        row.addView(container)
        row.addView(battery)
        row.layout(0, 0, 300, 63)
        return HiddenRow(row, container, wifi, mobile, battery)
    }

    /** Shows the row and lets the container measure: 199 -> 108 when both slots are ignored. */
    private fun showRow(shape: HiddenRow) {
        shape.row.visibility = View.VISIBLE
        shape.row.alpha = 1f
        shape.row.forceLayout()
        shape.row.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        shape.row.layout(0, 0, 300, 63)
        shape.container.measure(
            View.MeasureSpec.makeMeasureSpec(199, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        shape.container.layout(0, 0, shape.container.measuredWidth, 63)
        shape.wifi.layout(0, 0, 63, 63)
        shape.mobile.layout(0, 0, 63, 63)
    }

    @Test
    fun `a hidden row at birth applies wifi and mobile slots`() {
        val engine = build(prover = { true })
        enterIos()
        val shape = hiddenRow()

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, shape.row, shape.battery))

        val log = L.recentText()
        assertTrue("the row proof must be emitted: $log", log.contains("v3 hide row:"))
        assertTrue(
            "a hidden row proves the applied slots with width 0: $log",
            log.contains("applied=yes containerWidth=0")
        )
        assertTrue(shape.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertFalse("airplane is never added", shape.container.mIgnoredSlots.contains("airplane"))
        assertEquals("ignored_slots", engine.snapshot().hideRoutes["wifi"])
        assertEquals("ignored_slots", engine.snapshot().hideRoutes["mobile"])
        assertSame(shape.container, engine.attachedRowContainerForTest())
        println("R31i hidden-row: " + log.lineSequence().filter { it.contains("v3 hide row:") }.joinToString(" | "))
        // The row is hidden, so no leaf is touched; the width is still pending.
        assertEquals(View.VISIBLE, shape.wifi.visibility)
        assertEquals(View.VISIBLE, shape.mobile.visibility)
        assertEquals(0, shape.container.width)
    }

    @Test
    fun `a shown row proves the measured width excludes the slots`() {
        val engine = build(prover = { true })
        enterIos()
        val shape = hiddenRow()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, shape.row, shape.battery))

        showRow(shape)
        L.clearRecentForTest()
        engine.rehideLatePieces()

        val log = L.recentText()
        assertTrue("the visible pass must log the real width: $log", log.contains("v3 hide row:"))
        assertTrue("199 -> 108 excludes the ignored slots: $log", log.contains("containerWidth=108"))
        assertEquals("the leaves are GONE as the immediate safety net", View.GONE, shape.wifi.visibility)
        assertEquals(View.GONE, shape.mobile.visibility)
        assertTrue(shape.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        println("R31i shown-row: " + log.lineSequence().filter { it.contains("v3 hide row:") }.joinToString(" | "))
    }

    @Test
    fun `twenty open and close cycles keep the slots without a re-host`() {
        val engine = build(prover = { true })
        enterIos()
        val shape = hiddenRow()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, shape.row, shape.battery))
        val host = engine.attachedHostForTest()
        val creations = engine.snapshot().creations

        repeat(20) { cycle ->
            showRow(shape)
            engine.rehideLatePieces()
            assertTrue("cycle $cycle: wifi slot stays", "wifi" in shape.container.mIgnoredSlots)
            assertTrue("cycle $cycle: mobile slot stays", "mobile" in shape.container.mIgnoredSlots)
            assertEquals("cycle $cycle: wifi stays hidden", View.GONE, shape.wifi.visibility)
            assertEquals("cycle $cycle: mobile stays hidden", View.GONE, shape.mobile.visibility)

            shape.row.visibility = View.INVISIBLE
            shape.row.alpha = 0f
            engine.rehideLatePieces()
            assertTrue("cycle $cycle hidden: wifi slot stays", "wifi" in shape.container.mIgnoredSlots)
            assertTrue("cycle $cycle hidden: mobile slot stays", "mobile" in shape.container.mIgnoredSlots)
        }

        assertSame("the host is never replaced", host, engine.attachedHostForTest())
        assertEquals("no block is created", creations, engine.snapshot().creations)
        assertSame("the same row container is kept", shape.container, engine.attachedRowContainerForTest())
        assertEquals("the container excludes the slots", 108, shape.container.width)
    }

    @Test
    fun `a vendor reset re-adds both slots without re-hosting and releases only ours`() {
        val engine = build(prover = { true })
        enterIos()
        val shape = hiddenRow()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, shape.row, shape.battery))
        val host = engine.attachedHostForTest()
        val creates = engine.snapshot().creations

        // The vendor clears the same container without replacing the view.
        shape.container.mIgnoredSlots.clear()
        shape.container.mIgnoredSlots.add("alarm_clock")

        L.clearRecentForTest()
        engine.rehideLatePieces()

        assertTrue("wifi is re-added", "wifi" in shape.container.mIgnoredSlots)
        assertTrue("mobile is re-added", "mobile" in shape.container.mIgnoredSlots)
        assertTrue("the vendor slot is never claimed", "alarm_clock" in shape.container.mIgnoredSlots)
        assertTrue(L.recentText(), L.recentText().contains("v3 hide row:"))
        assertTrue(L.recentText(), L.recentText().contains("applied=yes"))
        assertSame("the host is not re-created", host, engine.attachedHostForTest())
        assertEquals("no re-host made a block", creates, engine.snapshot().creations)
        println("R31i vendor-reset: " + L.recentText().lineSequence().filter { it.contains("v3 hide row:") }.joinToString(" | "))

        engine.stop()
        assertEquals("release removes only our slots", listOf("alarm_clock"), shape.container.mIgnoredSlots)
        assertEquals("the stock row is restored", View.VISIBLE, shape.wifi.visibility)
        assertEquals(View.VISIBLE, shape.mobile.visibility)
    }

    @Test
    fun `the QS quick qs row applies slots while hidden and excludes them when shown`() {
        val engine = build(prover = { true })
        enterIos()
        val quickId = 0x7f0a0b64
        val vctx = FixedResourcesContext(
            context,
            NamedResources(context.resources, mapOf(quickId to "quick_qs_status_icons"))
        )
        val row = ConstraintLayout(vctx).apply {
            id = quickId
            visibility = View.INVISIBLE
            alpha = 0f
        }
        val container = EngineRowIgnoringContainer(vctx)
        val wifi = EngineSlotWifiView(vctx).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
            layout(0, 0, 63, 63)
        }
        val mobile = EngineSlotMobileView(vctx).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
            layout(0, 0, 63, 63)
        }
        val battery = HostBatteryMeterView(vctx).apply {
            layoutParams = ConstraintLayout.LayoutParams(64, 53)
            layout(0, 0, 64, 53)
        }
        container.addView(wifi)
        container.addView(mobile)
        row.addView(container)
        row.addView(battery)
        row.layout(0, 0, 294, 63)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val birth = L.recentText()
        assertTrue("the QS row identity is named: $birth", birth.contains("row=ConstraintLayout#quick_qs_status_icons"))
        assertTrue("the QS row applies at birth: $birth", birth.contains("applied=yes containerWidth=0"))
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))

        row.visibility = View.VISIBLE
        row.alpha = 1f
        row.forceLayout()
        row.measure(
            View.MeasureSpec.makeMeasureSpec(294, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, 294, 63)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(199, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, container.measuredWidth, 63)
        wifi.layout(0, 0, 63, 63)
        mobile.layout(0, 0, 63, 63)
        L.clearRecentForTest()
        engine.rehideLatePieces()
        val shown = L.recentText()
        assertTrue("the shown QS row logs the width: $shown", shown.contains("containerWidth=108"))
        println("R31i qs-row: birth=" + birth.lineSequence().filter { it.contains("v3 hide row:") }.joinToString(" | ") + " shown=" + shown.lineSequence().filter { it.contains("v3 hide row:") }.joinToString(" | "))
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobile.visibility)
    }

    @Test
    fun `the shade simple header container row applies slots at birth`() {
        val engine = build(prover = { true })
        enterIos()
        val quickId = 0x7f0a0b64
        val headerContainerId = 0x7f0a05e7
        val vctx = FixedResourcesContext(
            context,
            NamedResources(
                context.resources,
                mapOf(quickId to "quick_qs_status_icons", headerContainerId to "header_container")
            )
        )
        val window = FrameLayout(vctx)
        val headerContainer = FrameLayout(vctx).apply { id = headerContainerId }
        val row = ConstraintLayout(vctx).apply {
            id = quickId
            visibility = View.INVISIBLE
            alpha = 0f
        }
        val container = EngineRowIgnoringContainer(vctx)
        val wifi = EngineSlotWifiView(vctx).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
            layout(0, 0, 63, 63)
        }
        val mobile = EngineSlotMobileView(vctx).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
            layout(0, 0, 63, 63)
        }
        val battery = HostBatteryMeterView(vctx).apply {
            layoutParams = ConstraintLayout.LayoutParams(64, 53)
            layout(0, 0, 64, 53)
        }
        container.addView(wifi)
        container.addView(mobile)
        row.addView(container)
        row.addView(battery)
        headerContainer.addView(row)
        window.addView(headerContainer)
        window.layout(0, 0, 1132, 101)
        row.layout(0, 0, 294, 101)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.SHADE, window, battery))
        val log = L.recentText()
        assertTrue("the shade row identity is named: $log", log.contains("row=ConstraintLayout#quick_qs_status_icons"))
        assertTrue("the shade row applies at birth: $log", log.contains("applied=yes containerWidth=0"))
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertSame(container, engine.attachedRowContainerForTest())
        println("R31i shade-row: birth=" + log.lineSequence().filter { it.contains("v3 hide row:") }.joinToString(" | "))

        row.visibility = View.VISIBLE
        row.alpha = 1f
        row.forceLayout()
        row.measure(
            View.MeasureSpec.makeMeasureSpec(294, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(101, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, 294, 101)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(199, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(101, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, container.measuredWidth, 101)
        wifi.layout(0, 0, 63, 63)
        mobile.layout(0, 0, 63, 63)
        L.clearRecentForTest()
        engine.rehideLatePieces()
        assertTrue(
            "the shown shade row logs the width: ${L.recentText()}",
            L.recentText().contains("containerWidth=108")
        )
        println("R31i shade-row shown: " + L.recentText().lineSequence().filter { it.contains("v3 hide row:") }.joinToString(" | "))
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobile.visibility)
    }

    @Test
    fun `a tracked gone wifi and mobile become ignored slots on a later pass`() {
        val pending = ArrayDeque<Runnable>()
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true }, proofPost = { _, runnable -> pending += runnable })
        enterIos()
        val row = LinearLayout(context)
        val plain = FrameLayout(context)
        val wifi = EngineSlotWifiView(context)
        val mobile = EngineSlotMobileView(context)
        val battery = HostBatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        wifi.layoutParams = FrameLayout.LayoutParams(63, 63)
        mobile.layoutParams = FrameLayout.LayoutParams(63, 63)
        battery.layoutParams = LinearLayout.LayoutParams(64, 53)
        plain.addView(wifi)
        plain.addView(mobile)
        row.addView(plain)
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 300, 63)
        plain.layout(0, 0, 190, 63)
        wifi.layout(0, 0, 63, 63)
        mobile.layout(0, 0, 63, 63)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobile.visibility)
        // The queued host proof runs after the rehide pass; the host must be at the block size or that
        // proof correctly rolls the surface back (host_unproven), masking the ignored-slot result.
        val spec = IosV3HostGate.spec(battery) ?: throw AssertionError("battery must be the host")
        applyHostLayout(battery, stockWidth = 64, stockHeight = 53, blockW = spec.width, blockH = spec.height)

        row.removeView(plain)
        plain.removeView(wifi)
        plain.removeView(mobile)
        val container = EngineIgnoringStatusIconContainer(context)
        row.addView(container, 0)
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)

        engine.rehideLatePieces()
        runPending(pending)

        val snapshot = engine.snapshot()
        assertEquals(
            "routes=${snapshot.hideRoutes} reason=${snapshot.reason} failures=${snapshot.hideFailures}",
            "ignored_slots",
            snapshot.hideRoutes["wifi"]
        )
        assertEquals("ignored_slots", snapshot.hideRoutes["mobile"])
        assertEquals(108, container.width)
        assertFalse(container.mIgnoredSlots.contains("airplane"))
    }

    @Test
    fun `a failed ignored slot apply is a named failure and fails the verdict`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val container = EngineImmutableIgnoredContainer(context)
        val wifi = EngineSlotWifiView(context)
        val battery = HostBatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        wifi.layoutParams = FrameLayout.LayoutParams(63, 63)
        battery.layoutParams = LinearLayout.LayoutParams(64, 53)
        container.addView(wifi)
        row.addView(container)
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 300, 63)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        wifi.layout(0, 0, 63, 63)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        assertTrue(L.recentText(), L.recentText().contains("verdict=failed"))
        assertTrue(
            engine.snapshot().hideFailures.toString(),
            engine.snapshot().hideFailures.contains("wifi:ignored_slots_unavailable")
        )
        assertEquals(View.GONE, wifi.visibility)
    }

    @Test
    fun `data without an owned blacklist slot fails the proof`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val battery = HostBatteryMeterView(context)
        row.addView(icons)
        row.addView(battery)
        row.layout(0, 0, 105, 53)
        icons.layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val snapshot = engine.snapshot()
        assertTrue(
            "the failed blacklist slot stays in the proof: ${snapshot.hideFailures}",
            snapshot.hideFailures.contains("data:blacklist_no_slot")
        )
        assertFalse("a named hide failure is never a proven verdict", snapshot.proof == "ok")
    }

    @Test
    fun `blacklist stays inactive when the hide controller is unavailable`() {
        val engine = build(hide = FakeHide(available = false), prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val battery = HostBatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(icons)
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 125, 53)
        icons.layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        assertFalse(engine.snapshot().hideActive)
        assertTrue(
            engine.snapshot().hideFailures.any { it.contains("blacklist_unavailable") }
        )
    }

    @Test
    fun `noteUnavailable writes the one shot attach refusal line`() {
        val engine = build()
        enterIos()
        assertTrue(engine.start())
        L.clearRecentForTest()
        engine.noteUnavailable("no_battery_row")
        assertTrue(
            L.recentText(),
            L.recentText().contains("v3 attach: none surface=home reason=no_battery_row")
        )
    }

    @Test
    fun `the proof carries the beta flag and the creation count`() {
        val engine = build(prover = { true }, beta = { true })
        enterIos()
        val row = LinearLayout(context)
        val battery = HostBatteryMeterView(context)
        row.addView(battery)
        row.layout(0, 0, 64, 53)
        battery.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val log = L.recentText()
        assertTrue(log, log.contains(" beta=on "))
        assertTrue(log, log.contains("creations=1"))
        assertTrue(log, log.contains("verdict="))
    }

    @Test
    fun `repeated attach on the same root keeps one renderer and one host`() {
        val engine = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))
        val renderer = engine.rendererForTest()!!
        val creations = engine.snapshot().creations
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, host))

        assertSame(renderer, engine.rendererForTest())
        assertEquals(creations, engine.snapshot().creations)
        assertEquals(1, countHosts(row))
        assertEquals(0, countBlocks(row))
    }

    @Test
    fun `the mode adapter starts the engine and entering duo stops it with an empty registry`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway)
        ModeKeyController.resetForTest()
        var registryRef: ActiveRegistry? = null
        ModeKeyController.register(Mode.IOS, object : ModeFactory {
            override fun create(registry: ActiveRegistry): ModeRuntime {
                registryRef = registry
                return IosV3ModeRuntime(engine, registry)
            }
        })

        val proof = ModeKeyController.enter(Mode.IOS)

        assertTrue(proof.built)
        assertTrue(engine.snapshot().active)
        assertEquals(listOf("ios-engine"), registryRef!!.live())
        assertEquals(1, gateway.startCount)

        val off = ModeKeyController.enter(Mode.DUO)

        assertTrue(off.stopped)
        assertFalse(engine.snapshot().active)
        assertTrue(registryRef!!.empty)
        assertEquals(0, engine.listenerCountForTest())
        assertEquals(1, gateway.stopCount)
    }

    @Test
    fun `the mode adapter double stop is safe`() {
        val engine = build()
        val registry = ActiveRegistry()
        val runtime = IosV3ModeRuntime(engine, registry)
        enterIos()
        runtime.start()
        assertTrue(engine.snapshot().active)
        runtime.stop()
        runtime.stop()
        assertFalse(engine.snapshot().active)
        assertTrue(registry.empty)
    }

    @Test
    fun `a throwing hide controller on stop still clears active and the listener`() {
        val gateway = FakeGateway(raw())
        val throwing = object : IosV3HideController {
            override val available: Boolean = true
            override fun activate(plan: IosV3HidePlan) = Unit
            override fun deactivate() = throw IllegalStateException("deactivate boom")
        }
        val engine = build(gateway, hide = throwing)
        enterIos()
        engine.start()
        engine.stop()
        assertFalse(engine.snapshot().active)
        assertEquals(0, engine.listenerCountForTest())
        assertEquals(1, gateway.stopCount)
    }

    /**
     * R41 merge (d-iOS): a vendor_fight failure is terminal for that engine's surface. The host is
     * dropped and the stock row restored, and every later attach/bind is refused with `vendor_fight`;
     * a second engine on another surface is unaffected.
     *
     * The hider's own fight detection/`hide:vendor_fight` emission lives in IosV3HideRoute (not edited
     * here); this drives the engine's failure callback directly, which is the exact path that callback
     * calls in production.
     */
    @Test
    fun `a vendor fight detaches and latches that engine and a second engine is unaffected`() {
        val first = build(prover = { true })
        enterIos()
        val host = HostBatteryMeterView(context)
        val row = hostRow(host)
        assertTrue(first.start())
        IosV3HostGate.markInstalledForTest()
        assertEquals(AttachResult.Attached, first.attach(IosV3Surface.HOME, row, host))
        assertTrue(first.snapshot().attached)
        assertTrue(IosV3HostGate.isHost(host))

        first.onHiderProofFailure("hide:vendor_fight")

        val after = first.snapshot()
        assertFalse("the fought surface is detached", after.attached)
        assertEquals("vendor_fight", after.reason)
        assertFalse("the host is unregistered", IosV3HostGate.isHost(host))
        assertEquals("the stock battery stays visible", View.VISIBLE, host.visibility)
        assertEquals("no host is left in the row", 0, countHosts(row))
        assertEquals(
            "a re-attach is refused for the engine's life",
            AttachResult.Refused("vendor_fight"),
            first.attach(IosV3Surface.HOME, row, host)
        )
        assertFalse(
            "a bind pass is refused too",
            first.applyLayout(row, IosV3Placement.NONE, IosV3LayoutConfig())
        )
        first.stop()

        val second = build(prover = { true })
        enterIos()
        val host2 = HostBatteryMeterView(context)
        val row2 = hostRow(host2)
        assertTrue(second.start())
        IosV3HostGate.markInstalledForTest()
        assertEquals(
            "another engine/surface is unaffected",
            AttachResult.Attached,
            second.attach(IosV3Surface.HOME, row2, host2)
        )
        assertTrue(second.snapshot().attached)
        second.stop()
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
}
