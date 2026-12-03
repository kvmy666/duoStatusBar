package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.os.BatteryManager
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.view.Gravity
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.IosBatteryReading
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import io.github.kvmy666.duostatusbar.hook.WifiSample
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The process-global raw merge that keeps every surface's block on one signal/Wi-Fi/battery set.
 *
 * Evidence (`report/x2/diagnostics-dump.txt`, `test1.mp4` 13.4 s): the QS block is born after the
 * home block already shows signal + Wi-Fi, but its own gateway can read empty sims / no Wi-Fi. These
 * tests prove the merge fills only genuinely missing reads, keeps a real Wi-Fi-off read, and that a
 * QS block's first state carries all pieces.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3SharedStateTest {

    private val direct = Executor { it.run() }
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val engines = mutableListOf<IosV3Engine>()

    @Before
    fun setUp() {
        IosV3SharedState.resetForTest()
        ModeKeyController.resetForTest()
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        engines.clear()
    }

    @After
    fun tearDown() {
        for (engine in engines) runCatching { engine.stop() }
        engines.clear()
        IosV3SharedState.resetForTest()
        ModeKeyController.resetForTest()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        IosV3HostGate.clear()
        IosV3LayoutPass.resetForTest()
    }

    private fun wifi(on: Boolean = true, validated: Boolean = true, dots: Int = 3): WifiSample =
        WifiSample(
            rssi = if (on) -55 else -127,
            calc5 = if (on) 4 else 0,
            stockBars = if (on) 3 else 0,
            dots = if (on) dots else 0,
            on = on,
            active = on,
            validated = validated,
            source = if (on) "connectionInfo" else "off"
        )

    private fun sim(slot: Int = 1): IosV3RawSim = IosV3RawSim(
        slot = slot,
        subId = 100 + slot,
        level = 4,
        service = IosV3Service.IN_SERVICE,
        dataSub = slot == 1
    )

    private fun raw(
        level: Int? = 77,
        sims: List<IosV3RawSim> = listOf(sim()),
        wifi: WifiSample? = wifi(),
        displayOverride: Int = 0,
        dataNetworkType: Int = TelephonyManager.NETWORK_TYPE_LTE,
        nrConnected: Boolean = false,
        simsComplete: Boolean = true
    ): IosV3Raw = IosV3Raw(
        battery = level?.let {
            IosBatteryReading(
                it,
                plugged = true,
                status = BatteryManager.BATTERY_STATUS_CHARGING
            )
        },
        powerSave = false,
        airplane = false,
        sims = sims,
        wifi = wifi,
        displayOverride = displayOverride,
        dataNetworkType = dataNetworkType,
        nrConnected = nrConnected,
        dataEnabled = true,
        tint = 0xFF000000.toInt(),
        simsComplete = simsComplete
    )

    private fun mask(raw: IosV3Raw, surface: IosV3Surface = IosV3Surface.HOME): String =
        IosV3StateProjector.project(raw, surface, 20).piecesMask()

    @Test
    fun `an incomplete QS read with empty sims wifi and battery inherits the home state`() {
        val home = raw()
        IosV3SharedState.merge(home)

        val merged = IosV3SharedState.merge(
            raw(level = null, sims = emptyList(), wifi = null, simsComplete = false)
        )

        assertEquals(1, merged.sims.size)
        assertEquals(77, merged.battery?.level)
        assertEquals(3, merged.wifi?.dots)
        assertTrue("the carried rows make the merged read complete", merged.simsComplete)
        assertEquals("sig,wifi,bat", mask(merged, IosV3Surface.QS))
    }

    @Test
    fun `a complete empty read clears a removed SIM and the label fields`() {
        val nrAdvanced = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
        IosV3SharedState.merge(raw(displayOverride = nrAdvanced, nrConnected = true))

        val removed = IosV3SharedState.merge(
            raw(
                sims = emptyList(),
                displayOverride = 0,
                dataNetworkType = TelephonyManager.NETWORK_TYPE_UNKNOWN,
                nrConnected = false,
                simsComplete = true
            )
        )

        assertTrue("a complete empty read is a real SIM removal", removed.sims.isEmpty())
        assertEquals(0, removed.displayOverride)
        assertEquals(0, removed.dataNetworkType)
        assertEquals(false, removed.nrConnected)
        assertTrue("a complete empty read stays complete", removed.simsComplete)
        assertEquals("wifi,bat", mask(removed))
    }

    @Test
    fun `a complete 5G to LTE read clears the carried NR flag`() {
        val nrAdvanced = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
        IosV3SharedState.merge(raw(displayOverride = nrAdvanced, nrConnected = true))

        val lte = IosV3SharedState.merge(
            raw(
                displayOverride = 0,
                dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE,
                nrConnected = false,
                simsComplete = true
            )
        )

        assertEquals(false, lte.nrConnected)
        assertEquals(0, lte.displayOverride)
        assertEquals("4G", IosV3StateProjector.dataLabel(lte))
    }

    @Test
    fun `a genuine Wi-Fi off sample replaces the last sample`() {
        IosV3SharedState.merge(raw())

        val off = IosV3SharedState.merge(
            raw(
                level = null,
                sims = emptyList(),
                wifi = wifi(on = false, validated = false),
                simsComplete = false
            )
        )

        assertEquals("sig,bat", mask(off))
        assertEquals(IosV3WifiState.OFF, IosV3StateProjector.wifi(off.wifi).state)
    }

    @Test
    fun `a null battery read does not become zero`() {
        IosV3SharedState.merge(raw(level = 77))

        val merged = IosV3SharedState.merge(raw(level = null))

        assertEquals(77, merged.battery?.level)
    }

    @Test
    fun `reset clears every remembered read`() {
        IosV3SharedState.merge(raw())

        IosV3SharedState.resetForTest()
        val after = IosV3SharedState.merge(
            raw(level = null, sims = emptyList(), wifi = null)
        )

        assertNull(after.battery)
        assertTrue(after.sims.isEmpty())
        assertNull(after.wifi)
    }

    @Test
    fun `incomplete reads still carry display network and NR`() {
        val nrAdvanced = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
        IosV3SharedState.merge(raw(displayOverride = nrAdvanced, nrConnected = true))

        val merged = IosV3SharedState.merge(
            raw(
                level = null,
                sims = emptyList(),
                wifi = null,
                displayOverride = 0,
                dataNetworkType = TelephonyManager.NETWORK_TYPE_UNKNOWN,
                nrConnected = false,
                simsComplete = false
            )
        )

        assertEquals(nrAdvanced, merged.displayOverride)
        assertEquals(TelephonyManager.NETWORK_TYPE_LTE, merged.dataNetworkType)
        assertEquals(true, merged.nrConnected)
    }

    @Test
    fun `the source snapshot merges the shared read before projection`() {
        IosV3SharedState.merge(raw())
        val source = IosV3StateSource(
            FakeGateway(raw(level = null, sims = emptyList(), wifi = null, simsComplete = false)),
            IosV3Surface.QS,
            20,
            direct
        )

        val state = source.snapshot()

        assertEquals(IosV3Surface.QS, state.surface)
        assertEquals(1, state.sims.size)
        assertEquals(77, state.battery.level)
        assertEquals(IosV3WifiState.VALIDATED, state.wifi.state)
        assertEquals("sig,wifi,bat", state.piecesMask())
    }

    @Test
    fun `attachForTest records the state used by the block for the trace`() {
        IosV3SharedState.merge(raw())
        val engine = buildEngine(
            IosV3Surface.QS,
            FakeGateway(raw(level = null, sims = emptyList(), wifi = null, simsComplete = false))
        )

        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        assertEquals(AttachResult.Attached, engine.attachForTest(parent))

        assertEquals("sig,wifi,bat", engine.traceSnapshot().pieces)
    }

    @Test
    fun `a QS block born after home draws all pieces on its first state`() {
        enterIos()
        val home = buildEngine(IosV3Surface.HOME, FakeGateway(raw()))
        val qs = buildEngine(
            IosV3Surface.QS,
            FakeGateway(raw(level = null, sims = emptyList(), wifi = null, simsComplete = false))
        )

        assertTrue(home.start())
        assertTrue(qs.start())

        val parent = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        assertEquals(AttachResult.Attached, qs.attachForTest(parent))

        val block = qs.rendererForTest()!!
        val description = block.contentDescription?.toString() ?: ""
        assertTrue(description, description.contains("SIM 1"))
        assertTrue(description, description.contains("Wi-Fi 3 of 3 bars"))
        assertTrue(description, description.contains("77 percent"))
        assertEquals("sig,wifi,bat", qs.traceSnapshot().pieces)
    }

    private fun buildEngine(surface: IosV3Surface, gateway: FakeGateway): IosV3Engine {
        val engine = IosV3Engine(
            context = context,
            systemUiPackage = "com.android.systemui",
            surface = surface,
            gatewayFactory = { gateway },
            hideFactory = { NoHide },
            stockHeightProvider = { 44 },
            familyProvider = { "aosp" },
            capabilityGate = { true }
        )
        engine.stateExecutor = direct
        engines += engine
        return engine
    }

    private fun enterIos() {
        ModeKeyController.register(Mode.IOS, object : ModeFactory {
            override fun create(registry: ActiveRegistry): ModeRuntime = object : ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        ModeKeyController.enter(Mode.IOS)
    }

    private class FakeGateway(@Volatile var raw: IosV3Raw) : IosV3Gateway {
        override fun start(onChange: () -> Unit) = onChange()

        override fun stop() = Unit

        override fun read(): IosV3Raw = raw
    }

    private object NoHide : IosV3HideController {
        override val available: Boolean = true
        override fun activate(plan: IosV3HidePlan) = Unit
        override fun deactivate() = Unit
    }
}
