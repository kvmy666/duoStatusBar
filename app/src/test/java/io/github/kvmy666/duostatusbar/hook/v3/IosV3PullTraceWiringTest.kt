package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.buildDiagnosticDump
import io.github.kvmy666.duostatusbar.hook.v3.trace.PullTrace
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R31 merge: the runtime records one [PullTrace.frame] per panel callback from the real engine state
 * while the developer switch is on, and costs only the switch read when it is off. The line must reach
 * lane B's report dump.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3PullTraceWiringTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null
    private var registry: ActiveRegistry? = null

    @Before
    fun setUp() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
    }

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        registry = null
        PullTrace.resetForTest()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        ModeKeyController.resetForTest()
        L.clearRecentForTest()
    }

    private fun settings(beta: Boolean = true): ModuleSettings =
        ModuleSettings.DEFAULT.copy(iosMode = true, iosV3Beta = beta)

    /** A stock Wi-Fi ink source: R31 refuses to attach when no stock ink is measurable. */
    private class RuntimeWifiView(context: Context) : FrameLayout(context)

    private class QsRoot(context: Context) : FrameLayout(context)

    private fun stockWifi(inkPx: Int = 38, boxPx: Int = 63): RuntimeWifiView {
        // R32b: the size owner accepts only drawn alpha ink, so draw the band the icon would show
        // (a blank bitmap only produced an intrinsic fallback, which must no longer size the block).
        val bitmap = Bitmap.createBitmap(1, boxPx, Bitmap.Config.ARGB_8888)
        val top = (boxPx - inkPx) / 2
        for (y in top until (top + inkPx).coerceAtMost(boxPx)) {
            bitmap.setPixel(0, y, android.graphics.Color.WHITE)
        }
        val image = ImageView(context).apply {
            setImageDrawable(BitmapDrawable(context.resources, bitmap))
            layoutParams = FrameLayout.LayoutParams(20, boxPx)
            layout(0, 0, 20, boxPx)
        }
        return RuntimeWifiView(context).apply {
            addView(image)
            layoutParams = LinearLayout.LayoutParams(20, boxPx)
            measure(
                View.MeasureSpec.makeMeasureSpec(20, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(boxPx, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 20, boxPx)
        }
    }

    private fun row(): LinearLayout {
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(StatusIconContainer(context))
        row.addView(battery)
        row.addView(data)
        // Appended last so `getChildAt(1)` stays the battery, as the runtime test assumes.
        val wifi = stockWifi()
        row.addView(wifi)
        row.layout(0, 0, 125, 53)
        row.getChildAt(0).layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)
        // A direct layout keeps the stock ink measurable even before a real measure pass.
        wifi.layout(0, 0, 20, 63)
        return row
    }

    /** The engine's own `start()` requires Mode.IOS; direct-runtime tests must enter the key first. */
    private fun enterIosKey() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : io.github.kvmy666.duostatusbar.hook.ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        assertTrue(ModeKeyController.enter(Mode.IOS).built)
    }

    /** Starts a runtime whose only live surface is a QS root over one real battery row. */
    private fun startQs(beta: Boolean = true): IosV3Runtime {
        val qsRoot = QsRoot(context)
        val qsRow = row()
        qsRoot.addView(qsRow)
        val freshRegistry = ActiveRegistry()
        registry = freshRegistry
        val rt = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> if (surface == IosV3Surface.QS) qsRoot else null },
            settings = { settings(beta) },
            beta = { beta },
            clockId = 0
        )
        runtime = rt
        enterIosKey()
        rt.start()
        return rt
    }

    @Test
    fun `off costs nothing and records no frame`() {
        PullTrace.resetForTest()
        val rt = startQs(beta = true)

        rt.tracePull("qs", 0.25f)
        rt.tracePull("qs", 0.25f)

        assertEquals(0, PullTrace.sizeForTest())
        assertTrue(PullTrace.dumpLines().isEmpty())
        assertFalse("the off path must not log a trace line", L.recentText().contains("v3 trace:"))
    }

    @Test
    fun `edge records one frame per transition from the visible block`() {
        PullTrace.resetForTest()
        val rt = startQs()

        assertTrue(
            "the QS block must be attached before tracing",
            rt.engineForTest(IosV3Surface.QS)!!.snapshot().attached
        )

        // Off is the common case: the edge path must add nothing.
        rt.tracePullEdge(true)
        rt.tracePullEdge(false)
        assertEquals(0, PullTrace.sizeForTest())
        assertTrue(PullTrace.dumpLines().isEmpty())

        PullTrace.enabled = true
        rt.tracePullEdge(true)

        val expanded = PullTrace.dumpLines().single()
        assertTrue(expanded, expanded.contains("surface=qs"))
        assertTrue(expanded, expanded.contains("fraction=1.000"))
        assertTrue(expanded, expanded.contains("block=visible"))
        assertTrue(expanded, expanded.contains("creations=1"))

        rt.tracePullEdge(false)

        val lines = PullTrace.dumpLines()
        assertEquals(2, lines.size)
        assertTrue(lines[1], lines[1].contains("surface=qs"))
        assertTrue(lines[1], lines[1].contains("fraction=0.000"))
    }

    @Test
    fun `on records exactly one frame from the attached engine`() {
        PullTrace.resetForTest()
        PullTrace.enabled = true
        val rt = startQs()

        assertTrue(
            "the QS block must be attached before tracing",
            rt.engineForTest(IosV3Surface.QS)!!.snapshot().attached
        )

        rt.tracePull("qs", 0.5f)

        val line = PullTrace.dumpLines().single()
        assertTrue(line, line.contains("surface=qs"))
        assertTrue(line, line.contains("fraction=0.500"))
        assertTrue(line, line.contains("block=visible"))
        assertTrue(line, line.contains("creations=1"))
        assertTrue(line, line.contains("heldVisible=0"))
        assertTrue(line, line.contains("reasserts=0"))
        val bounds = line.substringAfter("bounds=").substringBefore(" heldVisible=")
        assertFalse("bounds must be a real l,t-r,b value: $line", bounds == "-")
        assertTrue(
            "bounds must be l,t-r,b: $bounds",
            bounds.matches(Regex("-?\\d+,-?\\d+-?-?\\d+,-?\\d+"))
        )
    }

    @Test
    fun `the retained frame is flushed into the diagnostic dump`() {
        PullTrace.resetForTest()
        PullTrace.enabled = true
        val rt = startQs()

        rt.tracePull("qs", 0.5f)
        val lines = PullTrace.dumpLines()
        assertEquals(1, lines.size)

        val dump = buildDiagnosticDump("tree", "log", lines)

        assertTrue(dump.contains("=== v3 pull trace (1 frames) ==="))
        assertTrue(dump.contains(lines.single()))
    }
}
