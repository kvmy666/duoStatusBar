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
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import io.github.kvmy666.duostatusbar.hook.WifiSample
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R36b-P2a fresh-start replay: the OOS 16 sequence where the home row is laid out before the stock
 * Wi-Fi leaf, so the first attach cannot measure any ink and must fall back to the stock bar until the
 * leaf is laid out.
 *
 * Geometry/classes: `app/src/test/resources/replay/v3/v3b-home.txt` lines 9-17 (row `0,0-1272,141`;
 * battery `809,51-895,114` = 86x63; battery class `StatBatteryMeterView`) and line 70
 * (`StatusIconContainer#statusIcons`). Ink: `.pm/evidence/bisect/b140/B-pid27529.log` line 207, the
 * recovered 42 px home ink (`source=STOCK_INK inkPx=42 boxPx=70 reusedBy=home surface=home`).
 *
 * This test deliberately uses only the [IosV3HostGate] public seams plus [IosV3Engine]; it never
 * references [HostGateRegistry] or [HostGateRuntime], so it must compile and run unchanged at
 * `87e4900` (the byte-identical engine/gate/finder sources) as well as at HEAD.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3FreshStartTest {

    private val direct = Executor { it.run() }
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var engine: IosV3Engine? = null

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
    }

    private class NoopHide : IosV3HideController {
        override val available: Boolean = true

        override fun activate(plan: IosV3HidePlan) = Unit

        override fun deactivate() = Unit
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

    private fun raw(): IosV3Raw = IosV3Raw(
        battery = IosBatteryReading(
            80,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_CHARGING
        ),
        powerSave = false,
        airplane = false,
        sims = listOf(
            IosV3RawSim(slot = 1, subId = 101, level = 4, service = IosV3Service.IN_SERVICE, dataSub = true),
            IosV3RawSim(slot = 2, subId = 102, level = 2, service = IosV3Service.IN_SERVICE, dataSub = false)
        ),
        wifi = WifiSample(
            rssi = -55,
            calc5 = 4,
            stockBars = 3,
            dots = 3,
            on = true,
            active = true,
            validated = true,
            source = "connectionInfo"
        ),
        displayOverride = 0,
        dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE,
        nrConnected = false,
        dataEnabled = true,
        tint = Color.WHITE
    )

    private fun build(gateway: FakeGateway, hide: IosV3HideController): IosV3Engine {
        val engine = IosV3Engine(
            context = context,
            systemUiPackage = "com.android.systemui",
            surface = IosV3Surface.HOME,
            gatewayFactory = { gateway },
            hideFactory = { hide },
            surfaceProver = { true },
            stockHeightProvider = { null },
            userListProvider = { emptySet() },
            familyProvider = { "oxygenos" },
            capabilityGate = { true }
        )
        engine.stateExecutor = direct
        this.engine = engine
        return engine
    }

    /** A stock Wi-Fi leaf whose drawable is a 42 px opaque band in a 63 px box. */
    private fun freshWifi(inkPx: Int, boxPx: Int): Pair<FreshWifiView, ImageView> {
        val bitmap = Bitmap.createBitmap(20, boxPx, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val top = (boxPx - inkPx) / 2
        Canvas(bitmap).drawRect(5f, top.toFloat(), 15f, (top + inkPx).toFloat(), paint)
        val image = ImageView(context).apply {
            setImageDrawable(BitmapDrawable(context.resources, bitmap))
        }
        val leaf = FreshWifiView(context).apply { addView(image) }
        return leaf to image
    }

    @Test
    fun `fresh home start refuses the unlaid leaf and attaches on the second pass with the 42 px ink`() {
        enterIos()
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()

        val gateway = FakeGateway(raw())
        val engine = build(gateway, NoopHide())

        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val icons = FreshStatusIconContainer(context)
        val (wifi, image) = freshWifi(inkPx = 42, boxPx = 63)
        val battery = FreshBatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(icons)
        row.addView(wifi)
        row.addView(battery)
        row.addView(data)

        // OOS16 birth: the row and the battery are laid out; the stock Wi-Fi leaf is still 0x0.
        row.layout(0, 0, 200, 63)
        battery.layout(0, 0, 86, 63)
        data.layout(0, 0, 8, 8)
        assertEquals("birth leaf width", 0, wifi.width)
        assertEquals("birth leaf height", 0, wifi.height)

        L.clearRecentForTest()
        try {
            assertTrue(engine.start())

            var passes = 0
            val pass1 = engine.attach(IosV3Surface.HOME, row, battery).also { passes++ }
            assertEquals(
                "the unlaid leaf cannot produce ink: ${engine.snapshot().reason}",
                AttachResult.Refused("size_none"),
                pass1
            )
            assertFalse("the stock bar stays whole", engine.snapshot().attached)

            // The stock Wi-Fi leaf is now laid out: 42 px of opaque ink inside the 63 px box.
            wifi.layout(0, 0, 20, 63)
            image.layout(0, 0, 20, 63)

            val pass2 = engine.attach(IosV3Surface.HOME, row, battery).also { passes++ }
            assertEquals(AttachResult.Attached, pass2)
            assertEquals("exactly the two fresh-start passes", 2, passes)

            val snapshot = engine.snapshot()
            assertEquals(IosV3SizeSource.STOCK_INK, snapshot.sizeSource)
            assertEquals(42, engine.measuredStockInkForTest())
            assertTrue("the stock battery is the host", IosV3HostGate.isHost(battery))
            assertNotEquals("the stock Wi-Fi leaf is no longer visible", View.VISIBLE, wifi.visibility)
            assertTrue("the surface is attached", snapshot.attached)

            val log = L.recentText()
            assertTrue(log, log.contains("v3 size: owner=home source=STOCK_INK inkPx=42"))
        } finally {
            engine.stop()
        }
    }
}

/** A classic battery by class name; `BatteryMeterView` is the finder's classic token. */
private class FreshBatteryMeterView(context: Context) : View(context)

/** The `StatusIconContainer` shape from the fixture; carries no ignore list, like a foreign dump leaf. */
private class FreshStatusIconContainer(context: Context) : FrameLayout(context)

/** The stock Wi-Fi leaf; `WifiView` is the router's leaf token. */
private class FreshWifiView(context: Context) : FrameLayout(context)
