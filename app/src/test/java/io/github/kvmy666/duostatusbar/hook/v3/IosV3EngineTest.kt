package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Color
import android.os.BatteryManager
import android.telephony.TelephonyManager
import android.view.Gravity
import android.widget.FrameLayout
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
class IosV3EngineTest {

    private val direct = Executor { it.run() }
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var engine: IosV3Engine? = null

    @After
    fun tearDown() {
        engine?.stop()
        engine = null
        ModeKeyController.resetForTest()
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
        percentInside: Boolean = false
    ): IosV3Engine {
        var hideCreated = 0
        val engine = IosV3Engine(
            context = context,
            systemUiPackage = "com.android.systemui",
            surface = IosV3Surface.HOME,
            gatewayFactory = { gateway },
            hideFactory = { hideCreated++; hide },
            surfaceProver = prover,
            stockHeightProvider = { 44 },
            percentInside = percentInside,
            userListProvider = userListProvider
        )
        engine.stateExecutor = direct
        this.engine = engine
        return engine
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
        assertEquals(IosV3SizeSource.STOCK_ICON, engine.snapshot().sizeSource)
        assertEquals(3, engine.snapshot().pieces)
        assertTrue(engine.snapshot().attached)
    }

    @Test
    fun `attach refuses an unverified vendor attach point and touches no parent`() {
        val engine = build()
        enterIos()
        engine.start()
        val parent = FrameLayout(context)
        val before = parent.childCount

        val result = engine.attach(IosV3Surface.HOME, parent, anchor = null)

        assertTrue(result is AttachResult.Refused)
        assertEquals("attach_point_unverified", (result as AttachResult.Refused).reason)
        assertEquals(before, parent.childCount)
        assertEquals(0, parent.childCount)
    }

    @Test
    fun `attachForTest adds one child, sizes once, and replaces without leaking`() {
        val gateway = FakeGateway(raw())
        val engine = build(gateway)
        enterIos()
        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }

        assertEquals(AttachResult.Attached, engine.attachForTest(parent, placement = IosV3Placement(2f, 1f)))
        assertEquals(1, parent.childCount)
        val first = parent.getChildAt(0) as IosBlockView

        val density = context.resources.displayMetrics.density
        val projected = IosV3StateProjector.project(raw(), IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD)
        val metrics = IosBlockGeometry.measure(projected, 44f, density, IosV3LayoutConfig(), percentInside = false)
        assertEquals(metrics.drawWidth, first.layoutParams.width)
        assertEquals(metrics.drawHeight, first.layoutParams.height)
        val margin = (first.layoutParams as android.view.ViewGroup.MarginLayoutParams).rightMargin
        assertEquals(IosV3PlacementModel.marginPx(0, 2f, density), margin)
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
