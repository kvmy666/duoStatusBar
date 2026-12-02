package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R30 fix 2: hold the adopted battery at 0x0 instead of GONE.
 *
 * Evidence: the battery is outside the icon container on every UI and the keyguard battery re-appeared
 * (`.pm/brainstorm/2026-12-01-ios-v3-block.md` Q2/Q8; `.pm/R30.md` fix 2). Controllers keep updating a
 * VISIBLE 0x0 view, and `IosV3SizeSource` reads the stock box before the hide pass (fix 3), so the view
 * must stay alive and merely measure zero.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3BatteryHoldTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Counts every visibility write so the test can prove the hold never sets GONE. */
    private class BatterySpy(context: Context) : View(context) {
        var visibilityWrites: Int = 0
        var goneWrites: Int = 0
        var layoutRequests: Int = 0

        override fun setVisibility(visibility: Int) {
            visibilityWrites++
            if (visibility == View.GONE) goneWrites++
            super.setVisibility(visibility)
        }

        override fun requestLayout() {
            layoutRequests++
            super.requestLayout()
        }
    }

    private fun battery(width: Int = 86, height: Int = 63): BatterySpy = BatterySpy(context).apply {
        layoutParams = ViewGroup.LayoutParams(width, height)
        layout(0, 0, width, height)
    }

    private fun measureAndLayout(view: View, width: Int, height: Int) {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        view.measure(widthSpec, heightSpec)
        view.layout(0, 0, width, height)
    }

    @Test
    fun `hold zeroes the layout params without GONE and restores the exact size`() {
        val view = battery()
        val hold = IosV3BatteryHold()

        hold.hold(view)

        assertEquals("the hold sets width to zero", 0, view.layoutParams.width)
        assertEquals("the hold sets height to zero", 0, view.layoutParams.height)
        assertEquals("the battery stays VISIBLE for its controllers", View.VISIBLE, view.visibility)
        assertEquals("the hold must never write GONE", 0, view.goneWrites)

        // Simulate the real one-layout-pass proof: a VISIBLE 0x0 view measures and draws nothing.
        measureAndLayout(view, 0, 0)
        assertEquals(0, view.width)
        assertEquals(0, view.height)

        // A vendor restore (visibility + real dimensions) must be re-zeroed once by the listener.
        view.layoutParams = ViewGroup.LayoutParams(86, 63)
        view.visibility = View.VISIBLE
        measureAndLayout(view, 86, 63)
        assertEquals("the listener re-zeroes a vendor restore", 0, view.layoutParams.width)
        assertEquals(0, view.layoutParams.height)
        assertEquals("the listener never writes GONE", 0, view.goneWrites)

        hold.release(view)

        assertEquals("release restores the original width", 86, view.layoutParams.width)
        assertEquals("release restores the original height", 63, view.layoutParams.height)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(0, hold.heldCount())
    }

    @Test
    fun `release all restores every held battery and is idempotent`() {
        val first = battery(86, 63)
        val second = battery(64, 53)
        val hold = IosV3BatteryHold()

        hold.hold(first)
        hold.hold(second)
        assertEquals(2, hold.heldCount())
        assertEquals(0, first.layoutParams.width)
        assertEquals(0, second.layoutParams.width)

        hold.releaseAll()
        assertEquals(86, first.layoutParams.width)
        assertEquals(63, first.layoutParams.height)
        assertEquals(64, second.layoutParams.width)
        assertEquals(53, second.layoutParams.height)
        assertEquals(0, hold.heldCount())

        // Idempotent: a second release neither throws nor changes the restored size.
        hold.releaseAll()
        hold.release(first)
        assertEquals(86, first.layoutParams.width)
        assertEquals(0, hold.heldCount())
        assertFalse(first.visibility == View.GONE)
    }

    @Test
    fun `a view without layout params is left alone`() {
        val view = View(context)
        val hold = IosV3BatteryHold()

        hold.hold(view)

        assertEquals(0, hold.heldCount())
        assertEquals(View.VISIBLE, view.visibility)
    }

    // R30 addendum 2: a battery whose layout params are already 0x0 needs no reassignment and no layout
    // request; the hold still records it exactly once and attaches the re-zero listener.
    @Test
    fun `holding an already zero sized battery does not request a layout`() {
        val view = battery()
        view.layoutParams = ViewGroup.LayoutParams(0, 0)
        val before = view.layoutRequests
        val hold = IosV3BatteryHold()

        hold.hold(view)
        assertEquals("an already 0x0 view must not request a layout", before, view.layoutRequests)
        assertEquals(1, hold.heldCount())

        hold.hold(view)
        assertEquals("a second hold is a recorded no-op", before, view.layoutRequests)
        assertEquals(1, hold.heldCount())

        // A zero layout must also return before any work; the listener stays for a vendor restore.
        measureAndLayout(view, 0, 0)
        assertEquals("a zero layout must not request another one", before, view.layoutRequests)
        assertEquals(View.VISIBLE, view.visibility)
    }
}
