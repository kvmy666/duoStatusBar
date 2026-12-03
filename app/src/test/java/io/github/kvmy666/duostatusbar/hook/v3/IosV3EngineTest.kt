package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.BatteryManager
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** A second classic battery shape so the proof can name the row that replaced the first one. */
private class ReplacedBatteryMeterView(context: Context) : View(context)

/** A visible stock Wi-Fi leaf whose simple name carries the `wifi`/`wifiview` shape token. */
private class EngineFakeWifiView(context: Context) : FrameLayout(context) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        // A real laid-out leaf sizes its icon; keep the fake child at the leaf size without a measure pass.
        getChildAt(0)?.layout(0, 0, r - l, b - t)
    }
}

/**
 * A classic battery shape (the simple name carries the finder's `BatteryMeterView` token) that counts
 * every `setVisibility` write, so a state push can prove it never restores/re-hides our own hidden node.
 */
private class VisibilityCountingBatteryMeterView(context: Context) : View(context) {
    var visibilityWrites: Int = 0

    override fun setVisibility(visibility: Int) {
        visibilityWrites++
        super.setVisibility(visibility)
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
 * A drawable whose rasterisation always fails but whose intrinsic size is readable, so [IosV3Ink]
 * returns its `intrinsic` fallback after an earlier `alpha` measurement.
 */
private class ThrowingIntrinsicDrawable(private val intrinsic: Int) : android.graphics.drawable.Drawable() {
    override fun getIntrinsicWidth(): Int = intrinsic
    override fun getIntrinsicHeight(): Int = intrinsic
    override fun draw(canvas: Canvas) = throw IllegalStateException("no raster")

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

    @Deprecated("Deprecated in Drawable")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/** Accepts an ignored slot but re-lays out at the same width: the slot alone is not proof. */
private class EngineStubbornIgnoredContainer(context: Context) : FrameLayout(context) {
    @JvmField
    val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

    fun addIgnoredSlot(slot: String) {
        if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        layout(0, 0, 190, 63)
    }

    fun removeIgnoredSlot(slot: String) {
        if (mIgnoredSlots.remove(slot)) layout(0, 0, 190, 63)
    }
}

/**
 * R29 lane 1 engine assembly (`.pm/out-r29/contract.md` §Engine assembly).
 *
 * The engine owns one state source, one size resolver, one placement applier, the hide controller and
 * (lazily) one block view. It assembles only in [Mode.IOS]; `attach` refuses until R28 proves a vendor
 * attach point. Every fixture is a measured report value (u1129/u1130) or a documented default; no
 * device behaviour is claimed here.
 *
 * UNVERIFIED: attach points (`attach` refuses), blacklist honour, keyguard/shade surfaces and the
 * composed block's iPhone parity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3EngineTest {

    private val direct = Executor { it.run() }
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var engine: IosV3Engine? = null

    @After
    fun tearDown() {
        engine?.stop()
        engine = null
        ModeKeyController.resetForTest()
        // R31b fix 2: the hold registers identities with the process-wide gates; clear both so a
        // leftover identity can never leak into the next test.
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
        sizeOwnerProvider: () -> IosV3Size? = { null },
        sizeOwnerSink: (IosV3Size, IosV3Surface) -> Unit = { _, _ -> }
    ): IosV3Engine {
        var hideCreated = 0
        val engine = IosV3Engine(
            context = context,
            systemUiPackage = "com.android.systemui",
            surface = surface,
            gatewayFactory = { gateway },
            hideFactory = { hideCreated++; hide },
            surfaceProver = prover,
            stockHeightProvider = { stockHeight },
            percentInside = percentInside,
            lowThreshold = lowThreshold,
            userListProvider = userListProvider,
            familyProvider = familyProvider,
            capabilityGate = capabilityGate,
            beta = beta,
            proofPost = proofPost,
            sizeOwnerProvider = sizeOwnerProvider,
            sizeOwnerSink = sizeOwnerSink
        )
        engine.stateExecutor = direct
        this.engine = engine
        return engine
    }

    /**
     * A fake stock Wi-Fi leaf with [inkPx] of opaque rows inside a [boxPx] tall drawable. The drawn
     * ink, not the box, is the iPhone v3 size on the owner's phone (`phone-v3b/m.txt:397` logs 63,
     * the box; the brief/V2 size is ~35).
     */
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
    fun `a pushed state draws metrics and names both sims in the description`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway)
        enterIos()

        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))
        assertTrue(engine.start())

        val view = parent.getChildAt(0) as IosBlockView
        gateway.raw = raw(level = 80, charging = true)
        gateway.trigger()
        val description = view.contentDescription?.toString() ?: ""
        assertTrue(description.contains("SIM 1"))
        assertTrue(description.contains("SIM 2"))
        assertTrue(description.contains("80 percent"))
        assertEquals(IosV3SizeSource.STOCK_INK, engine.snapshot().sizeSource)
        assertEquals(3, engine.snapshot().pieces)
        assertTrue(engine.snapshot().attached)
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
        val result = engine.attach(IosV3Surface.HOME, parent, anchor = null)

        assertEquals(AttachResult.Refused("not_active"), result)
        assertEquals(0, parent.childCount)
    }

    @Test
    fun `attach re-checks the capability gate when the family turns off`() {
        var allowed = true
        val engine = build(capabilityGate = { allowed })
        enterIos()
        assertTrue(engine.start())
        allowed = false
        val parent = FrameLayout(context)

        val result = engine.attach(IosV3Surface.HOME, parent, anchor = null)

        assertEquals(AttachResult.Refused("capability_off"), result)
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
    fun `attach hides the classic battery, proves ok after layout, and stop restores it`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        // R30 fix 3: the size must come from this Wi-Fi drawable's 35 px ink, not the 53 px box
        // (`phone-v3b/m.txt:397` logged the box as 63; `sysui-dump.txt:37346` is the box).
        val wifi = fakeWifi(inkPx = 35, boxPx = 63)
        val battery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(icons)
        row.addView(wifi)
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 125, 53)
        icons.layout(0, 0, 53, 53)
        wifi.layout(0, 0, 20, 63)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        val index = row.indexOfChild(battery) + 1
        val block = row.getChildAt(index) as IosBlockView
        assertEquals(1, (0 until row.childCount).count { row.getChildAt(it) is IosBlockView })
        // R31 fix 1 / R31b fix 2: the battery subtree is held INVISIBLE; the measure gate owns the 0x0
        // size, so the stock layout params are never rewritten. wifi/data keep the view hide.
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the hold keeps the stock width", 64, battery.layoutParams.width)
        assertEquals("the hold keeps the stock height", 53, battery.layoutParams.height)
        assertTrue("the held battery is measure-gated", IosV3MeasureGate.shouldZero(battery))
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, data.visibility)

        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)
        gateway.raw = raw(level = 79)
        gateway.trigger()

        val log = L.recentText()
        assertTrue(log, log.contains("v3 attach:"))
        assertTrue(log, log.contains("verdict=ok"))
        assertTrue(log, log.contains("tint=seed"))
        assertTrue(
            log,
            log.contains(
                "v3 size: owner=home source=STOCK_INK inkPx=35 boxPx=53 reusedBy=home surface=home"
            )
        )
        assertTrue(
            log,
            log.contains("hide=battery:hold,wifi:view,mobile:blacklist,data:view")
        )
        assertTrue(
            log,
            log.contains(
                "hideReason=battery:battery_hold,wifi:visible_leaf," +
                    "mobile:blacklist_complement,data:visible_leaf"
            )
        )

        engine.stop()

        assertEquals(View.VISIBLE, battery.visibility)
        assertEquals("stop keeps the stock battery width", 64, battery.layoutParams.width)
        assertFalse("stop releases the measure gate", IosV3MeasureGate.shouldZero(battery))
        assertEquals(View.VISIBLE, wifi.visibility)
        assertEquals(View.VISIBLE, data.visibility)
        assertNull(block.parent)
        assertEquals(4, row.childCount)
    }

    // R30 fix 2: the first attach happens before the block's first layout, so its proof is pending
    // (unproven work is never failed and never success). The next measured proof is `ok`.
    @Test
    fun `the first proof is pending and the measured proof is ok`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        assertEquals(
            "an unmeasured block is pending, not failed and not ok",
            "pending:unmeasured",
            engine.snapshot().proof
        )
        assertFalse(L.recentText().contains("verdict=failed:unmeasured"))

        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)
        gateway.raw = raw(level = 79)
        gateway.trigger()

        assertEquals("the settled measured proof", "ok", engine.snapshot().proof)
        assertTrue(L.recentText(), L.recentText().contains("verdict=ok"))
        engine.stop()
    }

    // R30 review fix 3: a rebind may fall back to intrinsic/view/leaf ink. A non-alpha fallback must not
    // overwrite the alpha-measured stock ink the resolver keeps using.
    @Test
    fun `a non-alpha ink rebind never overwrites the measured alpha ink`() {
        val engine = build()
        enterIos()
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        val alphaWifi = fakeWifi(inkPx = 35, boxPx = 63)
        row.addView(alphaWifi)
        row.addView(battery)
        row.layout(0, 0, 125, 63)
        alphaWifi.layout(0, 0, 20, 63)
        battery.layout(0, 0, 64, 53)

        engine.remeasureStockInk(row, battery)
        assertEquals(35, engine.measuredStockInkForTest())

        // The row rebind replaces the rasterisable leaf with one that only exposes intrinsic=63.
        row.removeView(alphaWifi)
        val fallbackWifi = EngineFakeWifiView(context).apply {
            addView(ImageView(context).apply { setImageDrawable(ThrowingIntrinsicDrawable(63)) })
            layout(0, 0, 20, 63)
        }
        row.addView(fallbackWifi)
        fallbackWifi.layout(0, 0, 20, 63)
        engine.remeasureStockInk(row, battery)
        assertEquals(
            "an intrinsic fallback must not overwrite the good alpha ink",
            35,
            engine.measuredStockInkForTest()
        )

        // A failed/missing measurement keeps the cache.
        row.removeView(fallbackWifi)
        engine.remeasureStockInk(row, battery)
        assertEquals("a missing measurement keeps the last good ink", 35, engine.measuredStockInkForTest())
    }

    @Test
    fun `attach follows the Compose battery host and hides it`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val compose = ComposeView(context).apply {
            layoutParams = LinearLayout.LayoutParams(80, 34)
        }
        row.addView(icons)
        row.addView(compose)
        row.layout(0, 0, 200, 58)
        icons.layout(0, 0, 83, 53)
        compose.layout(0, 0, 80, 34)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, compose))

        val block = row.getChildAt(row.indexOfChild(compose) + 1)
        assertTrue(block is IosBlockView)
        // R31 fix 1 / R31b fix 2: the Compose battery host is held INVISIBLE; the measure gate owns
        // the 0x0 size and the host's layout params stay untouched.
        assertEquals(View.INVISIBLE, compose.visibility)
        assertEquals(80, compose.layoutParams.width)
        assertEquals(34, compose.layoutParams.height)
        assertTrue("the Compose host is measure-gated", IosV3MeasureGate.shouldZero(compose))

        engine.stop()
        assertEquals(View.VISIBLE, compose.visibility)
        assertEquals(80, compose.layoutParams.width)
        assertFalse("stop releases the measure gate", IosV3MeasureGate.shouldZero(compose))
        assertEquals(2, row.childCount)
    }

    // R30 fix 4.2: the adopted classic anchor stays the node on the same row; a newly born visible
    // sibling must not steal the block or the hide pass.
    @Test
    fun `a compose battery born after a gone classic stub does not replace the anchor`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val classic = BatteryMeterView(context)
        row.addView(icons)
        row.addView(classic)
        row.layout(0, 0, 105, 53)
        icons.layout(0, 0, 53, 53)
        classic.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, classic))
        val block = row.getChildAt(row.indexOfChild(classic) + 1) as IosBlockView

        classic.visibility = View.GONE
        val compose = ComposeView(context)
        row.addView(compose)
        compose.layout(0, 0, 80, 34)
        gateway.raw = raw(level = 79)
        gateway.trigger()

        assertEquals(row.indexOfChild(classic) + 1, row.indexOfChild(block))
        assertEquals(1, (0 until row.childCount).count { row.getChildAt(it) is IosBlockView })
        assertEquals(View.VISIBLE, compose.visibility)
        engine.stop()
    }

    // A state push must not write visibility on our held battery: the lifecycle keeps the stored node,
    // the hold keeps it INVISIBLE and measure-gated, and no visibility write happens.
    @Test
    fun `a state push keeps our held battery gated and writes no visibility`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val battery = VisibilityCountingBatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(icons)
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 125, 53)
        icons.layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)
        // Default LinearLayout params: the hold must leave exactly this instance untouched.
        val widthBefore = battery.layoutParams.width
        val heightBefore = battery.layoutParams.height

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the hold keeps the stock width", widthBefore, battery.layoutParams.width)
        assertEquals("the hold keeps the stock height", heightBefore, battery.layoutParams.height)
        assertTrue("the held battery is measure-gated", IosV3MeasureGate.shouldZero(battery))

        battery.visibilityWrites = 0
        gateway.raw = raw(level = 79)
        // Clear before the push so the assertion can only see the proof this push emits, not the old
        // attach line that already carried verdict=ok.
        L.clearRecentForTest()
        gateway.trigger()

        assertEquals(0, battery.visibilityWrites)
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals(widthBefore, battery.layoutParams.width)
        assertTrue("the push keeps the identity gate", IosV3MeasureGate.shouldZero(battery))
        assertEquals(row.indexOfChild(battery) + 1, row.indexOfChild(block))
        assertEquals(row, block.parent)
        val log = L.recentText()
        assertTrue(log, log.contains("v3 attach:"))
        // R31 review fix 4: the invisible anchor is our own hold, so the state push stays on the
        // unchanged fast path and reuses the adopt proof instead of re-running the row check.
        assertTrue(log, log.contains("reason=attached"))
        assertTrue(log, log.contains("verdict=ok"))
        assertFalse(log, log.contains("verify:"))
        engine.stop()
        assertFalse("stop releases the measure gate", IosV3MeasureGate.shouldZero(battery))
    }

    // A vendor row replacement: verify adopts row B, and the engine must rebind the node, watchers and
    // hide pass to the new block before it proves, otherwise the new stock battery stays visible.
    @Test
    fun `a replaced battery row rebinds the block hides the new battery and names it`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val root = FrameLayout(context)
        val rowA = LinearLayout(context)
        val batteryA = BatteryMeterView(context)
        val dataA = View(context).apply { tag = "mobile_type" }
        rowA.addView(batteryA)
        rowA.addView(dataA)
        root.addView(rowA)
        root.layout(0, 0, 300, 100)
        rowA.layout(0, 0, 125, 53)
        batteryA.layout(0, 0, 64, 53)
        dataA.layout(0, 0, 8, 8)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, root, batteryA))
        val oldBlock = rowA.getChildAt(rowA.indexOfChild(batteryA) + 1) as IosBlockView

        // Replace row A with row B in the same root; the old battery is gone with its row.
        root.removeView(rowA)
        val rowB = LinearLayout(context)
        val batteryB = ReplacedBatteryMeterView(context)
        val dataB = View(context).apply { tag = "mobile_type" }
        rowB.addView(batteryB)
        rowB.addView(dataB)
        root.addView(rowB)
        rowB.layout(0, 0, 125, 53)
        batteryB.layout(0, 0, 64, 53)
        dataB.layout(0, 0, 8, 8)
        val batteryBWidth = batteryB.layoutParams.width
        val batteryBHeight = batteryB.layoutParams.height

        L.clearRecentForTest()
        gateway.raw = raw(level = 79)
        gateway.trigger() // verify sees row B, removes the old block and adopts row B

        val blocks = mutableListOf<IosBlockView>()
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child is IosBlockView) blocks += child
            if (child is LinearLayout) {
                for (i in 0 until child.childCount) {
                    (child.getChildAt(i) as? IosBlockView)?.let { blocks += it }
                }
            }
        }
        assertEquals(1, blocks.size)
        val newBlock = blocks.single()
        assertEquals(rowB, newBlock.parent)
        assertEquals(rowB.indexOfChild(batteryB) + 1, rowB.indexOfChild(newBlock))
        assertNull(oldBlock.parent)
        assertEquals(View.INVISIBLE, batteryB.visibility)
        assertEquals("the new row's battery keeps its width", batteryBWidth, batteryB.layoutParams.width)
        assertEquals("the new row's battery keeps its height", batteryBHeight, batteryB.layoutParams.height)
        assertTrue("the new row's battery is measure-gated", IosV3MeasureGate.shouldZero(batteryB))

        newBlock.layout(0, 0, newBlock.layoutParams.width, newBlock.layoutParams.height)
        gateway.raw = raw(level = 78)
        gateway.trigger()

        val log = L.recentText()
        assertTrue(log, log.contains("battery=ReplacedBatteryMeterView"))
        assertTrue(log, log.contains("verdict=ok"))
        engine.stop()
        assertFalse("stop releases the new row's gate", IosV3MeasureGate.shouldZero(batteryB))
    }

    // A row change where the old row survives (its ancestor hidden) must not restore the old stock
    // battery: both batteries stay held, measure-gated and exactly one block remains (C9).
    @Test
    fun `a surviving old row does not restore its stock battery on a row change`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val root = FrameLayout(context)
        val rowA = LinearLayout(context)
        val batteryA = BatteryMeterView(context)
        rowA.addView(batteryA)
        root.addView(rowA)
        root.layout(0, 0, 300, 100)
        rowA.layout(0, 0, 125, 53)
        batteryA.layout(0, 0, 64, 53)
        val batteryAWidth = batteryA.layoutParams.width
        val batteryAHeight = batteryA.layoutParams.height

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, root, batteryA))
        assertEquals(View.INVISIBLE, batteryA.visibility)
        assertEquals("the hold keeps the old battery width", batteryAWidth, batteryA.layoutParams.width)
        assertEquals("the hold keeps the old battery height", batteryAHeight, batteryA.layoutParams.height)
        assertTrue(IosV3MeasureGate.shouldZero(batteryA))

        // Row A still exists but is hidden, so the visible finder picks row B.
        rowA.visibility = View.GONE
        val rowB = LinearLayout(context)
        val batteryB = BatteryMeterView(context)
        rowB.addView(batteryB)
        root.addView(rowB)
        rowB.layout(0, 0, 125, 53)
        batteryB.layout(0, 0, 64, 53)
        val batteryBWidth = batteryB.layoutParams.width
        val batteryBHeight = batteryB.layoutParams.height

        gateway.raw = raw(level = 79)
        gateway.trigger()

        assertEquals(View.INVISIBLE, batteryA.visibility)
        assertEquals(batteryAWidth, batteryA.layoutParams.width)
        assertTrue("the old row's battery stays gated", IosV3MeasureGate.shouldZero(batteryA))
        assertEquals(View.INVISIBLE, batteryB.visibility)
        assertEquals("the new row's battery keeps its width", batteryBWidth, batteryB.layoutParams.width)
        assertEquals("the new row's battery keeps its height", batteryBHeight, batteryB.layoutParams.height)
        assertTrue("the new row's battery is measure-gated", IosV3MeasureGate.shouldZero(batteryB))
        val blocks = mutableListOf<IosBlockView>()
        collectBlocks(root, blocks)
        assertEquals(1, blocks.size)
        assertEquals(rowB, blocks.single().parent)
        engine.stop()
        assertFalse("stop releases the old row's gate", IosV3MeasureGate.shouldZero(batteryA))
        assertFalse("stop releases the new row's gate", IosV3MeasureGate.shouldZero(batteryB))
    }

    // A detached block must not make attach report the idempotent Attached while the stock battery
    // stays hidden: the engine re-attaches and inserts a fresh block.
    @Test
    fun `attaching again after the block was detached inserts a new block`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        row.addView(battery)
        row.layout(0, 0, 64, 53)
        battery.layout(0, 0, 64, 53)
        val widthBefore = battery.layoutParams.width
        val heightBefore = battery.layoutParams.height

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val first = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        row.removeView(first)
        assertNull(first.parent)

        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        val blocks = (0 until row.childCount).map { row.getChildAt(it) }
            .filterIsInstance<IosBlockView>()
        assertEquals(1, blocks.size)
        assertNotSame(first, blocks.single())
        assertSame(row, blocks.single().parent)
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the re-attach keeps the stock width", widthBefore, battery.layoutParams.width)
        assertEquals("the re-attach keeps the stock height", heightBefore, battery.layoutParams.height)
        assertTrue(IosV3MeasureGate.shouldZero(battery))
        assertTrue(engine.snapshot().attached)
        engine.stop()
        assertFalse("stop releases the measure gate", IosV3MeasureGate.shouldZero(battery))
    }

    // data is the data-type leaf and is not an IOS_OWNED blacklist slot: a BLACKLIST complement for it
    // must be a named failure, never a recorded success.
    @Test
    fun `data without an owned blacklist slot fails the proof`() {
        val gateway = FakeGateway(raw())
        val hide = FakeHide()
        val engine = build(gateway, hide, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val battery = BatteryMeterView(context)
        row.addView(icons)
        row.addView(battery)
        row.layout(0, 0, 105, 53)
        icons.layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)
        L.clearRecentForTest()
        gateway.raw = raw(level = 79)
        gateway.trigger()

        val snapshot = engine.snapshot()
        assertTrue(
            "the failed blacklist slot stays in the proof: ${snapshot.hideFailures}",
            snapshot.hideFailures.contains("data:blacklist_no_slot")
        )
        assertFalse("a named hide failure is never a proven verdict", snapshot.proof == "ok")
    }

    // The in-memory complement can only hide when the augmenter actually installed its hook.
    @Test
    fun `blacklist stays inactive when the hide controller is unavailable`() {
        val gateway = FakeGateway(raw())
        val hide = FakeHide(available = false)
        val engine = build(gateway, hide, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val battery = BatteryMeterView(context)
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
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)
        L.clearRecentForTest()
        gateway.raw = raw(level = 79)
        gateway.trigger()

        assertFalse(engine.snapshot().hideActive)
        assertEquals(0, hide.activateCount)
        val snapshot = engine.snapshot()
        assertTrue(
            "the unavailable blacklist stays in the proof: ${snapshot.hideFailures}",
            snapshot.hideFailures.any { it.contains("blacklist_unavailable") }
        )
        assertFalse("a named hide failure is never a proven verdict", snapshot.proof == "ok")
    }

    // Re-attaching is idempotent on the same surface/root; on a different root the old block must go
    // before the new find, so a later refusal leaves stock intact and no block behind.
    @Test
    fun `a refused re-attach removes the old block and restores the stock battery`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        row.addView(battery)
        row.layout(0, 0, 64, 53)
        battery.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView

        // Same surface + same root is an idempotent Attached, never a second block.
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        assertEquals(1, (0 until row.childCount).count { row.getChildAt(it) is IosBlockView })

        val empty = FrameLayout(context)
        assertEquals(
            AttachResult.Refused("no_battery_node"),
            engine.attach(IosV3Surface.HOME, empty, anchor = null)
        )

        assertNull(block.parent)
        assertEquals(View.VISIBLE, battery.visibility)
        assertEquals(0, empty.childCount)
        assertFalse(engine.snapshot().attached)
    }

    // A transient verify miss must fail the proof; it must not be rebuilt from the last good proof.
    @Test
    fun `a transient verify none fails the proof instead of rebuilding ok`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val root = FrameLayout(context)
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(battery)
        row.addView(data)
        root.addView(row)
        root.layout(0, 0, 200, 100)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, root, battery))
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)

        row.removeView(battery)
        L.clearRecentForTest()
        gateway.raw = raw(level = 79)
        gateway.trigger()

        val log = L.recentText()
        assertTrue(log, log.contains("verify:no_battery_node"))
        assertTrue(log, log.contains("failed:verify:no_battery_node"))
        assertFalse(log, log.contains("verdict=ok"))
        assertTrue(engine.snapshot().active)
        assertTrue(engine.snapshot().attached)
    }

    @Test
    fun `attachForTest adds one child, sizes once, and replaces without leaking`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway)
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        // A negative X grows the end margin on an end-aligned row (X is screen-right positive).
        assertEquals(AttachResult.Attached, engine.attachForTest(parent, placement = IosV3Placement(-2f, 1f)))
        assertEquals(1, parent.childCount)
        val first = parent.getChildAt(0) as IosBlockView

        val density = context.resources.displayMetrics.density
        val projected = IosV3StateProjector.project(raw(), IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD)
        val metrics = IosBlockGeometry.measure(projected, 44f, density, IosV3LayoutConfig(), percentInside = false)
        assertEquals(metrics.drawWidth, first.layoutParams.width)
        assertEquals(metrics.drawHeight, first.layoutParams.height)
        val margin = (first.layoutParams as android.view.ViewGroup.MarginLayoutParams).rightMargin
        assertEquals(IosV3PlacementModel.endMarginPx(0, -2f, density), margin)
        assertEquals(IosV3PlacementModel.translationYPx(1f, density), first.translationY, 0.01f)

        assertEquals(AttachResult.Attached, engine.attachForTest(parent))
        assertEquals(1, parent.childCount)
        assertNotSame(first, parent.getChildAt(0))
        assertNull(first.parent)
        assertEquals(0, first.contentDescription?.length ?: 0)
    }

    @Test
    fun `stop clears listeners restores hide tears the view down and is idempotent`() {
        val gateway = FakeGateway(raw())
        val hide = FakeHide()
        val engine = build(gateway, hide, prover = { true })
        enterIos()

        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        engine.attachForTest(parent)
        val view = parent.getChildAt(0) as IosBlockView
        engine.start()
        assertEquals(1, engine.listenerCountForTest())
        assertEquals(1, hide.activateCount)

        engine.stop()

        assertEquals(0, engine.listenerCountForTest())
        assertEquals(1, hide.deactivateCount)
        assertEquals(0, parent.childCount)
        assertNull(view.contentDescription)
        assertFalse(engine.snapshot().active)

        engine.stop()
        assertEquals(1, hide.deactivateCount)
        assertEquals(1, gateway.stopCount)
    }

    @Test
    fun `hide is not activated without proof and activates the union without airplane with proof`() {
        val unprovenGateway = FakeGateway(raw())
        val unprovenHide = FakeHide()
        val unproven = build(unprovenGateway, unprovenHide, prover = { false })
        enterIos()
        unproven.start()
        assertEquals(0, unprovenHide.activateCount)
        assertFalse(unproven.snapshot().hideActive)
        unproven.stop()
        assertEquals(1, unprovenHide.deactivateCount)

        val provenGateway = FakeGateway(raw())
        val provenHide = FakeHide()
        val proven = build(provenGateway, provenHide, prover = { true })
        enterIos()
        proven.start()

        assertEquals(1, provenHide.activateCount)
        val plan = provenHide.lastPlan!!
        assertTrue(plan.active)
        assertTrue(plan.owned.containsAll(listOf("battery", "wifi", "mobile")))
        assertFalse(plan.owned.contains("airplane"))
        assertFalse(plan.augmented().split(",").contains("airplane"))
        assertTrue(proven.snapshot().hideActive)
        assertTrue(proven.snapshot().hideAvailable)
    }

    @Test
    fun `a null user list never activates hide even when the surface is proven`() {
        val hide = FakeHide()
        val engine = build(hide = hide, prover = { true }, userListProvider = { null })
        enterIos()

        engine.start()

        assertEquals(0, hide.activateCount)
        assertFalse(engine.snapshot().hideActive)

        val wiredHide = FakeHide()
        val wired = build(
            hide = wiredHide,
            prover = { true },
            userListProvider = { setOf("alarm_clock") }
        )
        enterIos()

        wired.start()

        assertEquals(1, wiredHide.activateCount)
        assertEquals(setOf("alarm_clock"), wiredHide.lastPlan!!.userList)
        assertTrue(wired.snapshot().hideActive)
    }

    @Test
    fun `percentInside false draws the digits outside and true moves them inside`() {
        val outside = build(percentInside = false)
        enterIos()
        val outsideParent = LinearLayout(context)
        outside.attachForTest(outsideParent)
        outside.start()
        val outsideDesc = (outsideParent.getChildAt(0) as IosBlockView).contentDescription.toString()
        assertTrue(outsideDesc.contains("80 percent"))
        assertFalse(outsideDesc.contains("Battery 80 percent"))
        outside.stop()

        val inside = build(percentInside = true)
        enterIos()
        val insideParent = LinearLayout(context)
        inside.attachForTest(insideParent)
        inside.start()
        val insideDesc = (insideParent.getChildAt(0) as IosBlockView).contentDescription.toString()
        assertTrue(insideDesc.contains("Battery 80 percent"))
        inside.stop()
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

    @Test
    fun `applyLayout moves margins and scale without recreating the block`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val icons = StatusIconContainer(context)
        val battery = BatteryMeterView(context)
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
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        val beforeWidth = block.layoutParams.width
        val beforeEnd =
            (block.layoutParams as android.view.ViewGroup.MarginLayoutParams).marginEnd

        val changed = engine.applyLayout(
            row,
            IosV3Placement(-10f, 0f),
            IosV3LayoutConfig(simple = true, blockScale = 1.5f)
        )

        assertTrue(changed)
        assertSame(block, row.getChildAt(row.indexOfChild(battery) + 1))
        assertTrue("scale must grow the block", block.layoutParams.width > beforeWidth)
        val afterEnd =
            (block.layoutParams as android.view.ViewGroup.MarginLayoutParams).marginEnd
        assertTrue("x dp must move the end margin", afterEnd > beforeEnd)
        assertEquals(1, (0 until row.childCount).count { row.getChildAt(it) is IosBlockView })
    }

    // R29: the runtime calls applyLayout on every attach pass. Once this exact placement/config is
    // applied to a block that is still in the hierarchy, the call must be a no-op success.
    @Test
    fun `applyLayout with the same placement and config is a no-op success`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        val placement = IosV3Placement(10f, 0f)
        val config = IosV3LayoutConfig(simple = true, blockScale = 1.2f)
        assertEquals(
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, row, battery, placement, config)
        )
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        val params = block.layoutParams as android.view.ViewGroup.MarginLayoutParams
        val endBefore = params.marginEnd
        val widthBefore = params.width

        assertTrue(engine.applyLayout(row, placement, config))

        assertSame("the same block must stay attached", block, row.getChildAt(row.indexOfChild(battery) + 1))
        assertEquals(1, (0 until row.childCount).count { row.getChildAt(it) is IosBlockView })
        assertSame("no layout params were re-created", params, block.layoutParams)
        assertEquals("the end margin is unchanged", endBefore, params.marginEnd)
        assertEquals("the width is unchanged", widthBefore, params.width)
        engine.stop()
    }

    // R29: a changed placement must still leave the fast path and move the same block.
    @Test
    fun `applyLayout with a changed placement moves the same block`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        val config = IosV3LayoutConfig()
        assertEquals(
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, row, battery, IosV3Placement.NONE, config)
        )
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        val params = block.layoutParams as android.view.ViewGroup.MarginLayoutParams
        val endBefore = params.marginEnd

        assertTrue(engine.applyLayout(row, IosV3Placement(-12f, 0f), config))

        assertSame(block, row.getChildAt(row.indexOfChild(battery) + 1))
        assertTrue("the changed x must move the end margin", params.marginEnd > endBefore)
        engine.stop()
    }

    // R29: a vendor row rebind creates a new block; the fast path must not hide the placement from it.
    @Test
    fun `a new block after a row rebind gets the placement applied`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true })
        enterIos()
        val root = FrameLayout(context)
        val rowA = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val batteryA = BatteryMeterView(context)
        rowA.addView(batteryA)
        root.addView(rowA)
        root.layout(0, 0, 300, 100)
        rowA.layout(0, 0, 125, 53)
        batteryA.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        val placement = IosV3Placement(-12f, 0f)
        val config = IosV3LayoutConfig()
        assertEquals(
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, root, batteryA, placement, config)
        )

        // Vendor replaces the row; the state verify adopts row B and creates a new block.
        root.removeView(rowA)
        val rowB = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val batteryB = ReplacedBatteryMeterView(context)
        rowB.addView(batteryB)
        root.addView(rowB)
        rowB.layout(0, 0, 125, 53)
        batteryB.layout(0, 0, 64, 53)
        gateway.raw = raw(level = 79)
        gateway.trigger()

        val blocks = mutableListOf<IosBlockView>()
        collectBlocks(root, blocks)
        assertEquals(1, blocks.size)
        val newBlock = blocks.single()
        val params = newBlock.layoutParams as android.view.ViewGroup.MarginLayoutParams
        assertEquals("the rebind has not applied a placement yet", 0, params.marginEnd)

        assertTrue(engine.applyLayout(root, placement, config))

        assertTrue(
            "the placement must reach the new block",
            params.marginEnd > 0
        )
        engine.stop()
    }

    // A replaced surface root must not look like an in-place update: applyLayout returns false so the
    // runtime re-attaches, and attach moves the single block from A to B.
    @Test
    fun `applyLayout refuses a replaced surface root and attach moves the block to it`() {
        val engine = build(prover = { true })
        enterIos()

        val rootA = FrameLayout(context)
        val rowA = LinearLayout(context)
        val batteryA = BatteryMeterView(context)
        rowA.addView(batteryA)
        rootA.addView(rowA)
        rootA.layout(0, 0, 300, 100)
        rowA.layout(0, 0, 125, 53)
        batteryA.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, rootA, batteryA))
        val blocksA = mutableListOf<IosBlockView>()
        collectBlocks(rootA, blocksA)
        assertEquals(1, blocksA.size)

        val rootB = FrameLayout(context)
        val rowB = LinearLayout(context)
        val batteryB = BatteryMeterView(context)
        rowB.addView(batteryB)
        rootB.addView(rowB)
        rootB.layout(0, 0, 300, 100)
        rowB.layout(0, 0, 125, 53)
        batteryB.layout(0, 0, 64, 53)

        assertFalse(engine.applyLayout(rootB, IosV3Placement.NONE, IosV3LayoutConfig()))
        val stillOnA = mutableListOf<IosBlockView>()
        collectBlocks(rootA, stillOnA)
        assertEquals("a refused applyLayout leaves the old root untouched", 1, stillOnA.size)

        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, rootB, batteryB))

        val leftA = mutableListOf<IosBlockView>()
        collectBlocks(rootA, leftA)
        assertTrue("the old root no longer contains a block", leftA.isEmpty())
        val movedB = mutableListOf<IosBlockView>()
        collectBlocks(rootB, movedB)
        assertEquals("exactly one block exists, on the new root", 1, movedB.size)
        engine.stop()
    }

    @Test
    fun `attach proves ignored slots for wifi and mobile and holds the battery`() {
        // R30 fix 1+2: wifi/mobile route through the container's own mIgnoredSlots; the battery is held
        // INVISIBLE by the measure gate (never GONE) so its controllers keep updating. Evidence: oos16
        // StatusIconContainer.onMeasure L278 and updateStates L415-416, and the 190 vs 108 px dump.
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val container = EngineIgnoringStatusIconContainer(context)
        val wifi = EngineSlotWifiView(context)
        val mobile = EngineSlotMobileView(context)
        val battery = BatteryMeterView(context)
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
        val wSpec = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        container.measure(wSpec, hSpec)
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
            log.contains("hide=battery:hold,wifi:ignored_slots,mobile:ignored_slots,data:view")
        )
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the hold keeps the stock width", 64, battery.layoutParams.width)
        assertEquals("the hold keeps the stock height", 53, battery.layoutParams.height)
        assertTrue("the held battery is measure-gated", IosV3MeasureGate.shouldZero(battery))
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertTrue(container.mIgnoredSlots.contains("alarm_clock"))
        assertEquals("the ignored slots shrink the container", 108, container.width)
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobile.visibility)
        assertTrue(engine.snapshot().hideFailures.isEmpty())

        engine.stop()

        assertEquals("stop keeps the stock battery width", 64, battery.layoutParams.width)
        assertEquals("stop keeps the stock battery height", 53, battery.layoutParams.height)
        assertFalse("stop releases the measure gate", IosV3MeasureGate.shouldZero(battery))
        assertEquals(View.VISIBLE, battery.visibility)
        assertEquals(View.VISIBLE, wifi.visibility)
        assertEquals(View.VISIBLE, mobile.visibility)
        assertEquals("stop restores only our slots", listOf("alarm_clock"), container.mIgnoredSlots)
        assertEquals("stop restores the stock width", 190, container.width)
    }

    @Test
    fun `a tracked gone wifi and mobile become ignored slots on a later pass`() {
        // R30 fix 1: the first pass can route wifi/mobile as VIEW and leave them GONE. The rehide pass
        // only sees visible leaves, so the engine must add the tracked GONE leaves' slots to the
        // container's ignore list and report `ignored_slots` for both instead of leaving home wide.
        val pending = ArrayDeque<Runnable>()
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true }, proofPost = { _, runnable -> pending += runnable })
        enterIos()
        val row = LinearLayout(context)
        val plain = FrameLayout(context)
        val wifi = EngineSlotWifiView(context)
        val mobile = EngineSlotMobileView(context)
        val battery = BatteryMeterView(context)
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
        val wSpec = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        plain.measure(wSpec, hSpec)
        plain.layout(0, 0, 190, 63)
        wifi.layout(0, 0, 63, 63)
        mobile.layout(0, 0, 63, 63)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobile.visibility)
        assertEquals("view", engine.snapshot().hideRoutes["wifi"])
        assertEquals("view", engine.snapshot().hideRoutes["mobile"])
        // The held battery proves its 0x0 only after a layout pass; do it before the queued proof runs.
        battery.layout(0, 0, 0, 0)

        // The vendor replaces the plain wrapper with the real icon container; our GONE leaves move in.
        row.removeView(plain)
        plain.removeView(wifi)
        plain.removeView(mobile)
        val container = EngineIgnoringStatusIconContainer(context)
        row.addView(container, 0)
        container.addView(wifi)
        container.addView(mobile)
        container.measure(wSpec, hSpec)
        container.layout(0, 0, 190, 63)

        L.clearRecentForTest()
        engine.rehideLatePieces()
        while (pending.isNotEmpty()) pending.removeFirst().run()

        val snapshot = engine.snapshot()
        assertEquals("ignored_slots", snapshot.hideRoutes["wifi"])
        assertEquals("ignored_slots", snapshot.hideRoutes["mobile"])
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertFalse("airplane is never added", container.mIgnoredSlots.contains("airplane"))
        assertTrue("a pre-existing vendor slot stays", container.mIgnoredSlots.contains("alarm_clock"))
        assertEquals("the tracked GONE leaves release their width", 108, container.width)
        assertTrue("a proven upgrade is not a failure: ${snapshot.hideFailures}", snapshot.hideFailures.isEmpty())

        val log = L.recentText()
        assertTrue(
            "the second pass ends with both slots ignored: $log",
            log.contains("hide=battery:hold,wifi:ignored_slots,mobile:ignored_slots")
        )
        assertTrue(
            "the width proof names both facts: $log",
            log.contains("route=ignored_slots state=proven reason=ignored_slots") &&
                log.contains("widthBefore=190 widthAfter=108")
        )

        engine.stop()
        assertEquals("stop releases only our slots", listOf("alarm_clock"), container.mIgnoredSlots)
        assertEquals("stop restores the stock width", 190, container.width)
        assertEquals(View.VISIBLE, wifi.visibility)
        assertEquals(View.VISIBLE, mobile.visibility)
    }

    @Test
    fun `a failed ignored slot apply is a named failure and fails the verdict`() {
        // The container advertises the ignore-list field but cannot accept a slot: the hide must fall
        // back to the view route, record `ignored_slots_unavailable`, and the verdict must fail.
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val container = EngineImmutableIgnoredContainer(context)
        val wifi = EngineSlotWifiView(context)
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        wifi.layoutParams = FrameLayout.LayoutParams(63, 63)
        battery.layoutParams = LinearLayout.LayoutParams(64, 53)
        container.addView(wifi)
        row.addView(container)
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 300, 63)
        val wSpec = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        container.measure(wSpec, hSpec)
        container.layout(0, 0, 190, 63)
        wifi.layout(0, 0, 63, 63)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        val log = L.recentText()
        assertTrue(log, log.contains("verdict=failed"))
        assertTrue(
            engine.snapshot().hideFailures.toString(),
            engine.snapshot().hideFailures.contains("wifi:ignored_slots_unavailable")
        )
        // The immediate safety hide still applied even though the ignore list failed.
        assertEquals(View.GONE, wifi.visibility)
    }

    @Test
    fun `an ignored slot that does not shrink the container fails the verdict`() {
        // R30 review fix 1: the container accepted wifi but its measured width stayed 190. The slot is in
        // the list yet the layout never released the space, so the post-layout proof must fail the verdict.
        val pending = ArrayDeque<Runnable>()
        val engine = build(prover = { true }, proofPost = { _, runnable -> pending += runnable })
        enterIos()
        val row = LinearLayout(context)
        val container = EngineStubbornIgnoredContainer(context)
        val wifi = EngineSlotWifiView(context)
        val battery = BatteryMeterView(context)
        wifi.layoutParams = FrameLayout.LayoutParams(63, 63)
        battery.layoutParams = LinearLayout.LayoutParams(64, 53)
        container.addView(wifi)
        row.addView(container)
        row.addView(battery)
        row.layout(0, 0, 300, 63)
        container.layout(0, 0, 190, 63)
        wifi.layout(0, 0, 63, 63)
        battery.layout(0, 0, 64, 53)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)

        while (pending.isNotEmpty()) pending.removeFirst().run()

        val log = L.recentText()
        assertTrue(log, log.contains("state=failed reason=width_unchanged"))
        assertTrue(
            engine.snapshot().hideFailures.toString(),
            engine.snapshot().hideFailures.contains("wifi:width_unchanged")
        )
        assertTrue(
            "the width non-shrink must fail the proof: ${engine.snapshot().proof}",
            engine.snapshot().proof.startsWith("failed")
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
        val gateway = FakeGateway(raw())
        val engine = build(gateway, prover = { true }, beta = { true })
        enterIos()
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        val log = L.recentText()
        assertTrue(log, log.contains(" beta=on "))
        assertTrue(log, log.contains("creations=1"))
        assertTrue(log, log.contains("verdict="))
    }

    // R31f: the row proof is emitted on the device path with the stock-end delta, and a second Same
    // attach must not re-log the attach line.
    @Test
    fun `the row proof names the end delta and a same attach does not duplicate the attach line`() {
        val gateway = FakeGateway(raw())
        val pending = ArrayDeque<Runnable>()
        val engine = build(
            gateway,
            prover = { true },
            proofPost = { _, runnable -> pending += runnable }
        )
        enterIos()
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        block.layout(0, 0, block.layoutParams.width, block.layoutParams.height)
        while (pending.isNotEmpty()) pending.removeFirst().run()

        val first = L.recentText()
        assertTrue(first, first.contains("v3 row:"))
        assertTrue(first, first.contains("endEdgeDelta="))
        val attachCount = count(first, "v3 attach:")

        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        while (pending.isNotEmpty()) pending.removeFirst().run()

        val second = L.recentText()
        assertEquals(
            "an unchanged Same attach must not duplicate the attach line",
            attachCount,
            count(second, "v3 attach:")
        )
        engine.stop()
    }

    @Test
    fun `repeated attach on the same root keeps exactly one block`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        assertEquals(1, (0 until row.childCount).count { row.getChildAt(it) is IosBlockView })
    }

    @Test
    fun `the low threshold reaches the state source`() {
        val gateway = FakeGateway(raw(level = 40, charging = false))
        val engine = build(gateway, lowThreshold = 50)
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        val block = parent.getChildAt(0) as IosBlockView
        assertTrue(
            "a level at 40 with threshold 50 must read low: ${block.contentDescription}",
            block.contentDescription?.toString()?.contains(", low") == true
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

    // R31 fix 5: a non-home surface reuses the home owner's 38 px instead of its own 70 px.
    @Test
    fun `keyguard reuses the home owner size over its own 70px`() {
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
        val engine = build(
            stockHeight = 38,
            sizeOwnerSink = { size, _ -> published = size }
        )
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        assertEquals(38, published?.inkPx)
        assertEquals("home", published?.ownerSurface)
        assertEquals("home", published?.reusedBy)
        assertTrue(
            L.recentText(),
            L.recentText().contains(
                "v3 size: owner=home source=STOCK_INK inkPx=38 boxPx=0 reusedBy=home surface=home"
            )
        )
    }

    @Test
    fun `attach refuses size_none when only the 70px dimension is available`() {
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
        assertEquals(
            AttachResult.Refused("size_none"),
            engine.attach(IosV3Surface.HOME, row, battery)
        )

        assertEquals("no block is created", 1, row.childCount)
        assertEquals(View.VISIBLE, battery.visibility)
        assertEquals(64, battery.layoutParams.width)
        assertEquals(53, battery.layoutParams.height)
        assertFalse(engine.snapshot().attached)
        val log = L.recentText()
        assertTrue(log, log.contains("v3 attach: none surface=home reason=size_none"))
        assertFalse("the 70 px fallback must never be used", log.contains("inkPx=70"))
    }

    @Test
    fun `a proven battery subtree hold logs the exact line and keeps the block`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val wifi = fakeWifi(inkPx = 38, boxPx = 63)
        val battery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row.addView(icons)
        row.addView(wifi)
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        icons.layout(0, 0, 53, 53)
        wifi.layout(0, 0, 20, 63)
        battery.layout(0, 0, 64, 53)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        assertTrue("the held battery is measure-gated", IosV3MeasureGate.shouldZero(battery))
        // Apply the 0x0 measured size and trigger a real layout-pass proof (unit-test views have no
        // window, so the production measure gate cannot run; this models its 0x0 measured pass).
        battery.layout(0, 0, 0, 0)

        val log = L.recentText()
        assertTrue(
            log,
            log.contains(
                "v3 hide: surface=home piece=battery route=hold state=proven reason=0x0 " +
                    "visibleDescendants=0 widthBefore=64 heightBefore=53 container=BatteryMeterView"
            )
        )
        assertTrue("a proven hold keeps the surface", engine.snapshot().attached)
        val blocks = mutableListOf<IosBlockView>()
        collectBlocks(row, blocks)
        assertEquals(1, blocks.size)
        assertNotNull(blocks.single().parent)
        engine.stop()
        assertFalse("stop releases the measure gate", IosV3MeasureGate.shouldZero(battery))
    }

    @Test
    fun `a failed battery subtree proof rolls the surface back and leaves no block`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val wifi = fakeWifi(inkPx = 38, boxPx = 63)
        val battery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row.addView(wifi)
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        wifi.layout(0, 0, 20, 63)
        battery.layout(0, 0, 64, 53)

        L.clearRecentForTest()
        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        // The vendor keeps the stock box nonzero despite the hold: the proof must fail and roll back.
        battery.layout(0, 0, 86, 63)

        val blocks = mutableListOf<IosBlockView>()
        collectBlocks(row, blocks)
        assertTrue("a failed hold must leave no block", blocks.isEmpty())
        assertFalse(engine.snapshot().attached)
        assertEquals("hold_unproven", engine.snapshot().reason)
        assertEquals("the stock battery is restored whole", View.VISIBLE, battery.visibility)
        assertEquals(64, battery.layoutParams.width)
        assertEquals(53, battery.layoutParams.height)
        assertFalse("the rollback releases the measure gate", IosV3MeasureGate.shouldZero(battery))
        assertTrue(
            L.recentText(),
            L.recentText().contains(
                "v3 hide: surface=home piece=battery route=hold state=failed reason=not_zero " +
                    "visibleDescendants=0"
            )
        )
    }

    // R31b review major: the exact crash path (`ProofWaiter` -> `onBatteryHoldFailed` ->
    // `detachAttachment` inside `View.layout`). The ProofWaiter is one-shot and removes itself on the
    // first layout callback, so this test deliberately keeps the attach-time waiter pending: proving a
    // 0x0 layout first would consume it and leave no failure listener for the deferred path. The
    // failure below is `nodeZero=false` with `visibleDescendants=0`, i.e. the node size, not a child.
    @Test
    fun `the hold-failure teardown is deferred while the parent is in layout`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val wifi = fakeWifi(inkPx = 38, boxPx = 63)
        val battery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row.addView(wifi)
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        wifi.layout(0, 0, 20, 63)
        battery.layout(0, 0, 64, 53)
        val params = battery.layoutParams

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))
        val block = row.getChildAt(row.indexOfChild(battery) + 1) as IosBlockView
        assertNotNull("the block is present after attach", block.parent)
        assertTrue("the surface is attached while the hold proof is pending", engine.snapshot().attached)
        assertTrue("the pending hold is measure-gated", IosV3MeasureGate.shouldZero(battery))

        L.clearRecentForTest()
        IosV3LayoutPass.forceInPassForTest(true)
        try {
            // The live ProofWaiter fires from this layout callback with the node still nonzero.
            battery.layout(0, 0, 86, 63)

            assertSame("the block must survive inside the layout pass", row, block.parent)
            val during = engine.snapshot()
            assertTrue("teardown is deferred until the pass ends", during.attached)
            assertEquals("hold_unproven", during.reason)
            assertTrue(
                "the failed hold is recorded: ${during.hideFailures}",
                during.hideFailures.contains("battery:hold_unproven")
            )
            assertTrue(
                "the failure must be nodeZero=false, not a visible child: ${L.recentText()}",
                L.recentText().contains(
                    "v3 hide: surface=home piece=battery route=hold state=failed reason=not_zero " +
                        "visibleDescendants=0"
                )
            )
        } finally {
            // Leave the traversal flag false before the queued teardown is allowed to run.
            IosV3LayoutPass.forceInPassForTest(false)
        }

        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertNull("the queued teardown removes the block after the pass", block.parent)
        assertEquals(View.VISIBLE, battery.visibility)
        assertSame("the teardown never replaces the stock params", params, battery.layoutParams)
        assertEquals("the stock width is restored", 64, battery.layoutParams.width)
        assertEquals("the stock height is restored", 53, battery.layoutParams.height)
        assertFalse("the teardown releases the measure gate", IosV3MeasureGate.shouldZero(battery))
        val after = engine.snapshot()
        assertFalse("the surface rolls back after the deferred teardown", after.attached)
        assertEquals("hold_unproven", after.reason)
    }

    // R31b fix 2 regression: the hold must not encode the 0x0 size in the parent's LayoutParams. On a
    // plain LinearLayout the stock params instance stays the same and only the measure-gate identity
    // owns the 0x0 measured size. (A real ConstraintLayout fixture is owned by the harness agent; this
    // locks the generic LinearLayout contract.)
    @Test
    fun `a LinearLayout battery keeps its params instance and is only measure-gated`() {
        val engine = build(prover = { true })
        enterIos()
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row.addView(battery)
        row.layout(0, 0, 125, 53)
        battery.layout(0, 0, 64, 53)
        val params = battery.layoutParams

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row, battery))

        assertSame("the hold never re-creates the row params", params, battery.layoutParams)
        assertEquals("the row params keep the stock width", 64, params.width)
        assertEquals("the row params keep the stock height", 53, params.height)
        assertEquals(View.INVISIBLE, battery.visibility)
        assertTrue("the identity gate owns the 0x0 size", IosV3MeasureGate.shouldZero(battery))

        engine.stop()
        assertSame("stop keeps the same params instance", params, battery.layoutParams)
        assertEquals(64, params.width)
        assertEquals(53, params.height)
        assertFalse("stop releases the measure gate", IosV3MeasureGate.shouldZero(battery))
    }

    // R31c fix 2: a QS row re-inflates under a new parent with the same class/id shape. The old
    // instance latch (`holdFailedRoot`) missed every new instance and re-held it 21 times in 10 minutes
    // (`phone-r31b/m.txt:5876,5901,5922`). The shape latch must refuse the new instance before any
    // hold, detach or block creation.
    @Test
    fun `a re-inflated row of the same shape is refused after a failed hold`() {
        val engine = build(prover = { true })
        enterIos()
        val row1 = LinearLayout(context)
        val wifi1 = fakeWifi(inkPx = 38, boxPx = 63)
        val battery1 = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row1.addView(wifi1)
        row1.addView(battery1)
        row1.layout(0, 0, 125, 53)
        wifi1.layout(0, 0, 20, 63)
        battery1.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(AttachResult.Attached, engine.attach(IosV3Surface.HOME, row1, battery1))
        val creations = engine.snapshot().creations
        L.clearRecentForTest()
        // The vendor keeps the stock box: the hold fails and the instance + shape latch are set.
        battery1.layout(0, 0, 86, 63)
        assertFalse(engine.snapshot().attached)
        assertEquals("hold_unproven", engine.snapshot().reason)

        // A different instance, a different parent, the same shape.
        val row2 = LinearLayout(context)
        val wifi2 = fakeWifi(inkPx = 38, boxPx = 63)
        val battery2 = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        row2.addView(wifi2)
        row2.addView(battery2)
        row2.layout(0, 0, 125, 53)
        wifi2.layout(0, 0, 20, 63)
        battery2.layout(0, 0, 64, 53)

        assertEquals(
            "the same shape must be refused without a new attach",
            AttachResult.Refused("hold_unproven"),
            engine.attach(IosV3Surface.HOME, row2, battery2)
        )
        assertEquals("no block is created for the refused shape", creations, engine.snapshot().creations)
        assertEquals("the refused row is never held", View.VISIBLE, battery2.visibility)
        val blocks = mutableListOf<IosBlockView>()
        collectBlocks(row2, blocks)
        assertTrue("the refused row has no block", blocks.isEmpty())
        assertTrue(
            "the shape latch is visible in the report: ${L.recentText()}",
            L.recentText().contains("v3 hold latch: shape=HOME|LinearLayout#-|BatteryMeterView#- state=set")
        )
    }

    // R31c fix 2: a genuinely different shape clears the latch and is tried; its successful pass then
    // clears the shape latch, so the original shape is attachable again.
    @Test
    fun `a different shape is tried and a successful hold clears the shape latch`() {
        val engine = build(prover = { true })
        enterIos()
        val rejectedRow = LinearLayout(context)
        val rejectedWifi = fakeWifi(inkPx = 38, boxPx = 63)
        val rejectedBattery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        rejectedRow.addView(rejectedWifi)
        rejectedRow.addView(rejectedBattery)
        rejectedRow.layout(0, 0, 125, 53)
        rejectedWifi.layout(0, 0, 20, 63)
        rejectedBattery.layout(0, 0, 64, 53)

        assertTrue(engine.start())
        assertEquals(
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, rejectedRow, rejectedBattery)
        )
        rejectedBattery.layout(0, 0, 86, 63)
        assertFalse(engine.snapshot().attached)
        assertEquals("hold_unproven", engine.snapshot().reason)

        // A different row class is a different shape: it must clear the latch and attach.
        val otherRow = ConstraintLayout(context)
        val otherBattery = BatteryMeterView(context).apply {
            layoutParams = android.view.ViewGroup.MarginLayoutParams(64, 53)
        }
        otherRow.addView(otherBattery)
        otherRow.layout(0, 0, 125, 53)
        otherBattery.layout(0, 0, 64, 53)
        assertEquals(
            "a different shape is still tried",
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, otherRow, otherBattery)
        )
        assertTrue(engine.snapshot().attached)

        // The successful hold cleared the latch: the original shape can now be tried again.
        val retriedRow = LinearLayout(context)
        val retriedWifi = fakeWifi(inkPx = 38, boxPx = 63)
        val retriedBattery = BatteryMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        retriedRow.addView(retriedWifi)
        retriedRow.addView(retriedBattery)
        retriedRow.layout(0, 0, 125, 53)
        retriedWifi.layout(0, 0, 20, 63)
        retriedBattery.layout(0, 0, 64, 53)
        assertEquals(
            "the successful hold cleared the shape latch",
            AttachResult.Attached,
            engine.attach(IosV3Surface.HOME, retriedRow, retriedBattery)
        )
        assertTrue(engine.snapshot().attached)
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

    private fun collectBlocks(view: View, out: MutableList<IosBlockView>) {
        if (view is IosBlockView) out += view
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) collectBlocks(view.getChildAt(index), out)
        }
    }
}
