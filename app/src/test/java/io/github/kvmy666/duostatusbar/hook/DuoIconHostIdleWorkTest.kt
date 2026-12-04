package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R32b idle-work regression.
 *
 * The proven stall was `DuoIconHost.ensureShadeRowsBirth` walking the measured 3,125-view shade window
 * on every shade layout tick (and every panel edge) and then re-running the per-row hold/hide. An idle
 * shade must settle to zero work after the first birth scan: no second discovery, no second row hide,
 * no layout request and no alpha/renderer write while the panel state is unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostIdleWorkTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class IgnoringStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        var requestLayoutCount: Int = 0
            private set

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }

        override fun requestLayout() {
            requestLayoutCount++
            super.requestLayout()
        }
    }

    private class WifiLeaf(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "wifi"
    }

    private class MobileLeaf(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    /** Named so [io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryFinder] sees a battery leaf. */
    private class FakeStatBatteryMeterView(context: Context) : FrameLayout(context)

    private inner class Row(width: Int = 199, height: Int = 63) {
        val root = FrameLayout(context)
        val container = IgnoringStatusIconContainer(context)
        val wifi = WifiLeaf(context)
        val mobile = MobileLeaf(context)
        val battery = FakeStatBatteryMeterView(context)

        init {
            wifi.layout(0, 0, 20, 20)
            mobile.layout(0, 0, 20, 20)
            container.addView(wifi, FrameLayout.LayoutParams(20, 20))
            container.addView(mobile, FrameLayout.LayoutParams(20, 20))
            root.addView(container, FrameLayout.LayoutParams(108, 63))
            root.addView(battery, FrameLayout.LayoutParams(86, 40))
            measureAndLayout(width, height)
        }

        fun measureAndLayout(width: Int, height: Int) {
            root.measure(exactly(width), exactly(height))
            root.layout(0, 0, width, height)
            container.measure(exactly(108), exactly(63))
            container.layout(0, 0, 108, 63)
            battery.measure(exactly(86), exactly(40))
            battery.layout(0, 0, 86, 40)
        }
    }

    /** A fake shade window with [fillers] unrelated views, as the measured 3,125-view window has. */
    private fun shadeWindow(vararg rows: Row, fillers: Int = 120): FrameLayout {
        val window = FrameLayout(context)
        for (row in rows) {
            window.addView(row.root, FrameLayout.LayoutParams(1080, 63))
        }
        repeat(fillers) {
            window.addView(FrameLayout(context), FrameLayout.LayoutParams(1, 1))
        }
        window.measure(exactly(1080), exactly(2400))
        window.layout(0, 0, 1080, 2400)
        for (row in rows) row.measureAndLayout(199, 63)
        return window
    }

    @Before
    fun setUp() {
        DuoStockHold.clear()
        DuoStockHold.markInstalledForTest()
    }

    @After
    fun tearDown() {
        DuoStockHold.releaseAll()
        DuoStockHold.clear()
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    @Test
    fun `an idle shade does zero work after the first birth scan`() {
        val host = DuoIconHost(context)
        val row = Row()
        val window = shadeWindow(row)

        host.ensureShadeRowsBirthForTest(window)
        assertEquals("the first birth walks the window once", 1, host.shadeRowDiscoveryCount)
        assertEquals("the first birth applies the row hide once", 1, host.shadeRowHideApplyCount)
        assertSame("the born row is remembered", row.root, host.birthRowForTest("shade header"))
        val layoutsAfterBirth = row.container.requestLayoutCount
        assertTrue("the first hide asked the row to lay out", layoutsAfterBirth >= 1)

        // A 500 ms layout tick / panel-edge rearm is the same window and the same born row.
        repeat(20) {
            host.ensureShadeRowsBirthForTest(window)
            shadowOf(Looper.getMainLooper()).idle()
        }

        assertEquals("no re-discovery on an idle shade", 1, host.shadeRowDiscoveryCount)
        assertEquals("no re-hide on an idle shade", 1, host.shadeRowHideApplyCount)
        assertEquals(
            "no row requestLayout on an idle shade",
            layoutsAfterBirth,
            row.container.requestLayoutCount
        )
        host.teardown()
    }

    @Test
    fun `a real new row or window rescans exactly once and then settles`() {
        val host = DuoIconHost(context)
        val first = Row()
        val window = shadeWindow(first)
        host.ensureShadeRowsBirthForTest(window)
        host.resetIdleWorkCountersForTest()

        // A genuinely new header instance is a real birth: the same window is scanned once more.
        val narrow = Row(width = 9, height = 63)
        window.addView(narrow.root, FrameLayout.LayoutParams(9, 63))
        narrow.measureAndLayout(9, 63)
        val newHeader = View(context)
        host.ensureShadeRowsBirthForTest(window, marker = newHeader)
        assertEquals("the new header rescans once", 1, host.shadeRowDiscoveryCount)
        assertEquals("only the new QS row is hidden", 1, host.shadeRowHideApplyCount)

        repeat(10) {
            host.ensureShadeRowsBirthForTest(window, marker = newHeader)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals("a repeat with the same header is O(1)", 1, host.shadeRowDiscoveryCount)
        assertEquals("a repeat with the same header hides nothing", 1, host.shadeRowHideApplyCount)

        // A new window is a new life and rescans exactly once.
        val otherRow = Row()
        val otherWindow = shadeWindow(otherRow)
        host.ensureShadeRowsBirthForTest(otherWindow)
        assertEquals(2, host.shadeRowDiscoveryCount)
        assertEquals(2, host.shadeRowHideApplyCount)
        repeat(10) {
            host.ensureShadeRowsBirthForTest(otherWindow)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals("the new window is scanned only once", 2, host.shadeRowDiscoveryCount)
        assertEquals(2, host.shadeRowHideApplyCount)
        host.teardown()
    }

    @Test
    fun `a vendor reset re-applies once and then settles`() {
        val host = DuoIconHost(context)
        val row = Row()
        val window = shadeWindow(row)
        host.ensureShadeRowsBirthForTest(window)
        host.resetIdleWorkCountersForTest()

        // The vendor clears its own ignore list: this is a real reset, not an idle pass.
        row.container.mIgnoredSlots.remove("wifi")
        row.container.mIgnoredSlots.remove("mobile")
        host.hideShadeRowAtBirthForTest("shade header", row.root)
        assertEquals("a reset is answered once", 1, host.shadeRowHideApplyCount)
        assertTrue(row.container.mIgnoredSlots.contains("wifi"))
        assertTrue(row.container.mIgnoredSlots.contains("mobile"))

        // The next passes see the restored list and do nothing.
        repeat(10) {
            host.hideShadeRowAtBirthForTest("shade header", row.root)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals("the restored row is not re-hidden", 1, host.shadeRowHideApplyCount)
        host.teardown()
    }

    @Test
    fun `a layout pass with an unchanged panel writes no alpha or renderer state`() {
        val host = DuoIconHost(context)
        val ui = CountingFrameLayout(context)
        val element = CountingElement(ui)
        setPrivateElement(host, element)

        host.setPanelForTest("qs header", 1f)
        val alphaAfterPanel = ui.alphaWrites
        val renderAfterPanel = element.renderWrites
        val appliesAfterPanel = host.panelApplyWritesForTest
        assertTrue("the settling panel wrote once", appliesAfterPanel >= 1)
        assertTrue("the settling panel set the main alpha", alphaAfterPanel >= 1)
        assertTrue("the settling panel set the renderer state", renderAfterPanel >= 1)

        // The shade layout listener calls this on every tick; with the same owner/fraction it must not
        // touch a view or start/stop a renderer.
        repeat(20) {
            host.showSurfaceOwnerForTest()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals("no alpha write on an unchanged panel", alphaAfterPanel, ui.alphaWrites)
        assertEquals("no renderer write on an unchanged panel", renderAfterPanel, element.renderWrites)
        assertEquals("no panel apply on an unchanged panel", appliesAfterPanel, host.panelApplyWritesForTest)
        host.teardown()
    }

    private class CountingFrameLayout(context: Context) : FrameLayout(context) {
        var alphaWrites: Int = 0
            private set

        override fun setAlpha(value: Float) {
            alphaWrites++
            super.setAlpha(value)
        }
    }

    private class CountingElement(override val ui: View) : DuoElement {
        var renderWrites: Int = 0
            private set

        override var part: DuoPart = DuoPart.ALL
        override val rendererName: String = "Canvas"
        override val isReady: Boolean = true
        override fun start(): Boolean = true
        override fun onReady(action: () -> Unit) = action()
        override fun onFailed(action: () -> Unit) {}
        override fun render(v: DuoVisual) {}
        override fun setRenderActive(active: Boolean) {
            renderWrites++
        }
        override fun reveal(ms: Int) {}
        override fun teardown() {}
    }

    /** The live host normally creates the element inside SystemUI; the panel guard needs one here. */
    private fun setPrivateElement(host: DuoIconHost, element: DuoElement) {
        val field = DuoIconHost::class.java.getDeclaredField("element")
        field.isAccessible = true
        field.set(host, element)
    }
}
