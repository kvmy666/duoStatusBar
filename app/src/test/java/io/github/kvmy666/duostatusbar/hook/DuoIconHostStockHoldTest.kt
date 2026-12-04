package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R32 integration seam: the Duo host resolves the keyguard battery structurally and holds it at
 * attach, before any `isReady`/box/visibility decision. The primitives are covered by
 * [DuoStockHoldTest]; this proves the host calls them on the row it was handed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostStockHoldTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Named so [ContainerFinder]'s structural role probe sees a battery view. */
    private class FakeStatBatteryMeterView(context: Context) : FrameLayout(context)

    private class ChildIconView(context: Context) : View(context)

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

    /** A keyguard-like row: the strip is INVISIBLE but laid out, the battery sits inside it. */
    private fun keyguardRow(): Triple<FrameLayout, FakeStatBatteryMeterView, ChildIconView> {
        val strip = FrameLayout(context)
        strip.visibility = View.INVISIBLE
        val battery = FakeStatBatteryMeterView(context)
        val child = ChildIconView(context)
        battery.addView(child, FrameLayout.LayoutParams(82, 51))
        strip.addView(battery, FrameLayout.LayoutParams(86, 94))
        strip.measure(exactly(400), exactly(120))
        strip.layout(0, 0, 400, 120)
        battery.measure(exactly(86), exactly(94))
        battery.layout(0, 0, 86, 94)
        child.layout(2, 2, 84, 53)
        return Triple(strip, battery, child)
    }

    @Test
    fun `the keyguard battery is held at birth even with the row invisible`() {
        val host = DuoIconHost(context)
        val (strip, battery, child) = keyguardRow()

        val held = host.holdStockBatteryForTest("keyguard bar", strip)

        assertSame("the structural battery host is the one held", battery, held)
        assertTrue("the host keeps the hold", DuoStockHold.holds(battery))
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the child that can draw outside the box is held too", View.INVISIBLE, child.visibility)

        host.teardown()
    }

    @Test
    fun `a vendor re-show is re-asserted by the host hold path`() {
        val host = DuoIconHost(context)
        val (strip, battery, child) = keyguardRow()
        host.holdStockBatteryForTest("keyguard bar", strip)

        battery.visibility = View.VISIBLE
        child.visibility = View.VISIBLE
        host.holdStockBatteryForTest("keyguard bar", strip)

        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals(View.INVISIBLE, child.visibility)

        host.teardown()
    }

    @Test
    fun `teardown is the master-key release`() {
        val host = DuoIconHost(context)
        val (strip, battery, child) = keyguardRow()
        host.holdStockBatteryForTest("keyguard bar", strip)
        assertTrue(DuoStockHold.holds(battery))

        host.teardown()

        assertFalse("teardown releases the hold", DuoStockHold.holds(battery))
        assertFalse(DuoStockHold.shouldSuppressDraw(battery))
        assertFalse(DuoStockHold.shouldSuppressDraw(child))
        assertEquals("the strip's own INVISIBLE state is untouched", View.INVISIBLE, strip.visibility)
    }

    @Test
    fun `the Duo view is never resolved as the stock battery`() {
        val host = DuoIconHost(context)
        val strip = FrameLayout(context)
        val duoLike = View(context)
        duoLike.id = View.generateViewId()
        strip.addView(duoLike, FrameLayout.LayoutParams(114, 114))
        strip.measure(exactly(400), exactly(120))
        strip.layout(0, 0, 400, 120)

        val held = host.holdStockBatteryForTest("keyguard bar", strip)

        assertEquals("no battery on this row means no hold", null, held)
        assertEquals(0, DuoStockHold.heldCount())

        host.teardown()
    }

    @Test
    fun `releasing one surface does not unhold another surface's battery`() {
        val host = DuoIconHost(context)
        val (stripA, batteryA, _) = keyguardRow()
        val (stripB, batteryB, _) = keyguardRow()
        assertSame(batteryA, host.holdStockBatteryForTest("keyguard bar", stripA))
        assertSame(batteryB, host.holdStockBatteryForTest("shade header", stripB))

        host.teardown()

        assertFalse(DuoStockHold.holds(batteryA))
        assertFalse(DuoStockHold.holds(batteryB))
    }
}
