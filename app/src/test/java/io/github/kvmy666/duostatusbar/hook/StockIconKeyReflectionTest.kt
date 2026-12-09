package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.diag.IosSlotInventory
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R43-C: the stock-icon walk must not resolve reflective slot accessors per view.
 *
 * The measured SystemUI ANRs are all the same main-thread work: `StockIconKey` and
 * `IosSlotInventory` repeated `getMethod`/`getDeclaredField` misses per view, thousands of times a
 * walk. A 1,200-view tree of one class with no slot API must resolve that class once, so the probe
 * counter (`reflection=`) stays bounded instead of growing with the view count.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StockIconKeyReflectionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class FakeInstaller : DuoProbe.ProbeHookInstaller {
        override fun install(loader: ClassLoader): Int = 1
        override fun uninstall() {}
    }

    /** A plain vendor-like icon view: no `getSlot`, no `getSlotTag`, no declared `mSlot`. */
    class PlainSlotlessView(context: Context) : View(context)

    @Before
    fun setUp() {
        DuoProbe.resetForTest()
        L.clearRecentForTest()
        DuoProbe.setInstallerForTest { FakeInstaller() }
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 1)
        DuoProbe.apply(context)
        L.clearRecentForTest()
    }

    @After
    fun tearDown() {
        DuoProbe.resetForTest()
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 0)
    }

    private fun tree(): FrameLayout {
        val root = FrameLayout(context)
        repeat(1200) { root.addView(PlainSlotlessView(context)) }
        return root
    }

    /** One walk of both inventories under the probe, returning the measured reflection count. */
    private fun measureOnce(): Int {
        var clockCalls = 0
        DuoProbe.setNanoClockForTest { if (clockCalls++ == 0) 0L else 9_000_000L }
        L.clearRecentForTest()
        val root = tree()
        DuoProbe.timeHandler("r43-inventory") {
            StockIconKey.inventory(root)
            IosSlotInventory.scan("shade", root)
        }
        val line = L.recentText().lineSequence()
            .firstOrNull { it.contains("handler=r43-inventory") }
            ?: throw AssertionError("no slow-handler line:\n${L.recentText()}")
        return Regex("reflection=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw AssertionError("no reflection= token in: $line")
    }

    @Test
    fun `one class resolution bounds the reflection for 1200 identical views`() {
        val n = measureOnce()
        assertTrue("reflection=$n must be bounded (<=64)", n <= 64)
    }

    @Test
    fun `the bounded count is deterministic across 100 walks`() {
        val counts = (1..100).map { measureOnce() }
        assertTrue("counts=$counts must all be bounded", counts.all { it <= 64 })
    }
}
