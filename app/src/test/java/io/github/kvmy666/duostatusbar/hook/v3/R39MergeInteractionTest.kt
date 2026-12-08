package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R39-MERGE interaction checks:
 *  (a) an extra QS engine created by the runtime after the hotfix reaping still receives the KG clock
 *      size owner through buildEngine (single construction site), so a no-ink/no-clock row attaches
 *      with source=CLOCK instead of refusing size_none;
 *  (b) the hotfix GONE-row filter never strands a keyguard row: GONE at birth -> no host; once VISIBLE
 *      it attaches exactly once and the host is not re-created on later passes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R39MergeInteractionTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null

    @Before
    fun setUp() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        ModeKeyController.resetForTest()
        IosV3Status.reset()
        IosV3Status.beta = false
    }

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        IosV3HostGate.clear()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        ModeKeyController.resetForTest()
        IosV3BirthWatcher.resetForTest()
        L.clearRecentForTest()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun enterIosKey() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        assertTrue(ModeKeyController.enter(Mode.IOS).built)
    }

    private fun startRuntime(
        roots: Map<IosV3Surface, ViewGroup?>,
        clockId: Int = 0,
        keyguardLocked: Boolean = false
    ): IosV3Runtime {
        enterIosKey()
        val runtime = IosV3Runtime(
            context = context,
            registry = ActiveRegistry(),
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> roots[surface] },
            settings = { ModuleSettings.DEFAULT.copy(iosMode = true) },
            beta = { true },
            clockId = clockId,
            keyguardLockedProvider = { keyguardLocked }
        )
        this.runtime = runtime
        runtime.start()
        return runtime
    }

    /** A row shape the stock finder accepts, with no stock Wi-Fi/mobile ink and no clock. */
    private fun bareRow(): LinearLayout {
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        row.addView(StatusIconContainer(context))
        row.addView(BatteryMeterView(context))
        row.addView(View(context).apply { tag = "mobile_type" })
        row.layout(0, 0, 125, 53)
        row.getChildAt(0).layout(0, 0, 53, 53)
        row.getChildAt(1).layout(0, 0, 64, 53)
        row.getChildAt(2).layout(0, 0, 8, 8)
        return row
    }

    /** A row with a clock but no stock ink: it can publish a CLOCK owner, never STOCK_INK. */
    private fun clockRow(clockId: Int): LinearLayout {
        val row = bareRow()
        val clock = TextView(context).apply {
            id = clockId
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 40f)
        }
        row.addView(clock)
        clock.layout(0, 0, 64, 53)
        return row
    }

    private class RuntimeWifiView(context: Context) : FrameLayout(context)

    private fun stockWifi(inkPx: Int = 38, boxPx: Int = 63): RuntimeWifiView {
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

    /** A normal measured row (stock ink present), used where the size source is not under test. */
    private fun inkRow(inkPx: Int = 38, boxPx: Int = 63): LinearLayout {
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(StatusIconContainer(context))
        row.addView(battery)
        row.addView(data)
        row.addView(stockWifi(inkPx, boxPx))
        row.layout(0, 0, 125, 53)
        row.getChildAt(0).layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)
        row.getChildAt(3).layout(0, 0, 20, boxPx)
        return row
    }

    private fun layout(row: ViewGroup) {
        row.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(53, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, 300, 53)
    }

    @Test
    fun `an extra QS engine reuses the shared clock size owner after the merge`() {
        val clockId = 0x7f0f1234
        val home = clockRow(clockId)
        layout(home)
        val first = bareRow()
        val second = bareRow()
        val third = bareRow()
        val window = FrameLayout(context).apply {
            addView(first)
            addView(second)
            addView(third)
        }
        layout(first)
        layout(second)
        layout(third)

        val runtime = startRuntime(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            ),
            clockId = clockId
        )
        idle()
        repeat(3) {
            runtime.attachPass()
            idle()
        }

        assertEquals("two canonical rows plus one extra", 1, runtime.extraEngineCountForTest())
        val extra = runtime.engineForRowForTest(third)
        assertNotNull("the third row must be served by an extra engine", extra)
        assertNotSame(
            "the extra engine must not be the canonical QS engine",
            runtime.engineForTest(IosV3Surface.QS),
            extra
        )
        assertTrue(
            "the extra engine must attach from the shared clock, not size_none: ${extra!!.snapshot()}",
            extra.snapshot().attached
        )
        assertEquals(
            "the extra engine must report the reused CLOCK source: ${extra.snapshot()}",
            IosV3SizeSource.CLOCK,
            extra.snapshot().sizeSource
        )
        assertEquals("the third row owns exactly one host", 1, runtime.hostCreationsForTest(third))

        repeat(5) {
            runtime.attachPass()
            idle()
        }
        assertEquals("the extra engine stays one", 1, runtime.extraEngineCountForTest())
        assertEquals("the third row keeps one host", 1, runtime.hostCreationsForTest(third))
        assertEquals("the third host is never re-created", 0, runtime.reattachesForTest(third))
    }

    @Test
    fun `a keyguard row GONE at birth attaches once when it becomes visible`() {
        val home = inkRow()
        layout(home)
        val keyguardRoot = AttachedFrameLayout(context)
        val keyguardRow = inkRow().apply { visibility = View.GONE }
        keyguardRoot.addView(keyguardRow)
        layout(keyguardRow)

        val runtime = startRuntime(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to keyguardRoot,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to null
            ),
            keyguardLocked = true
        )
        idle()
        val engine = runtime.engineForTest(IosV3Surface.KEYGUARD)
        assertNotNull(engine)
        assertFalse("a GONE keyguard row must not attach", engine!!.snapshot().attached)
        assertEquals("a GONE keyguard row must create no host", 0, runtime.hostCreationsForTest(keyguardRow))

        repeat(3) {
            runtime.attachPass()
            idle()
        }
        assertEquals("repeated passes while GONE still create no host", 0, runtime.hostCreationsForTest(keyguardRow))

        keyguardRow.visibility = View.VISIBLE
        runtime.attachPass()
        idle()
        assertTrue("the visible keyguard row must attach", engine.snapshot().attached)
        assertEquals("exactly one host after it becomes visible", 1, runtime.hostCreationsForTest(keyguardRow))

        repeat(10) {
            runtime.attachPass()
            idle()
        }
        assertEquals("the keyguard host must never be re-created", 1, runtime.hostCreationsForTest(keyguardRow))
        assertEquals("a stable keyguard row must not reattach", 0, runtime.reattachesForTest(keyguardRow))
    }
}
