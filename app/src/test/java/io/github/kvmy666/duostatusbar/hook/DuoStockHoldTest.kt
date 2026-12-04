package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import java.lang.ref.WeakReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R32: Duo's stock battery hold, from birth, at the subtree + layout + draw level.
 *
 * The hold must never collapse the battery slot (unlike the v3 0x0 hold) because the ring's own
 * layout is computed next to the battery. These tests pin the four required facts without a device:
 * keyguard birth hold, home/fake-copy pixels absent, vendor re-show re-assert, the 4-surface ring
 * freeze, and the master-key release.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoStockHoldTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A vendor battery whose tree can draw a stock child outside its own box. */
    private class StockBattery(context: Context) : FrameLayout(context) {
        override fun draw(canvas: Canvas) {
            if (DuoStockHold.shouldSuppressDraw(this)) return
            super.draw(canvas)
        }

        override fun dispatchDraw(canvas: Canvas) {
            if (DuoStockHold.shouldSuppressDraw(this)) return
            super.dispatchDraw(canvas)
        }

        /** Public bridge so the test can exercise the WILL_NOT_DRAW hardware path directly. */
        fun dispatchForTest(canvas: Canvas) = dispatchDraw(canvas)
    }

    /** The stock battery's child (`battery_icon_view`); paints the whole canvas red when it runs. */
    private class RedFill(context: Context) : View(context) {
        override fun draw(canvas: Canvas) {
            if (DuoStockHold.shouldSuppressDraw(this)) return
            canvas.drawColor(STOCK_RED)
            super.draw(canvas)
        }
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

    private fun batteryWithOutsideChild(width: Int = 86, height: Int = 63): Pair<StockBattery, RedFill> {
        val battery = StockBattery(context)
        val child = RedFill(context)
        battery.addView(child, FrameLayout.LayoutParams(width - 4, height - 12))
        battery.clipChildren = false
        battery.layoutParams = ViewGroup.LayoutParams(width, height)
        battery.measure(exactly(width), exactly(height))
        battery.layout(0, 0, width, height)
        child.layout(-20, -20, width - 4, height - 12)
        return battery to child
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    /** A row that lays the battery and a ring (the Rive slot) side by side, like the real end row. */
    private fun rowWithRing(battery: View, ringSize: Int = 50): Pair<LinearLayout, View> {
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.END
        val ring = View(context)
        row.addView(battery)
        row.addView(ring, LinearLayout.LayoutParams(ringSize, ringSize))
        row.measure(exactly(400), exactly(120))
        row.layout(0, 0, 400, 120)
        return row to ring
    }

    private fun viewport(width: Int, height: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

    private fun stockPixels(view: View, width: Int = 400, height: Int = 120): Int {
        val bitmap = viewport(width, height)
        view.draw(Canvas(bitmap))
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == STOCK_RED) count++
            }
        }
        bitmap.recycle()
        return count
    }

    @Test
    fun `keyguard battery is held at birth and its ring keeps the same bounds`() {
        val (battery, child) = batteryWithOutsideChild()
        val (row, ring) = rowWithRing(battery)
        val ringBefore = intArrayOf(ring.left, ring.top, ring.right, ring.bottom)
        val owner = Any()

        DuoStockHold.hold(battery, owner)

        assertEquals("the keyguard battery starts held (never GONE)", View.INVISIBLE, battery.visibility)
        assertEquals("the outside child is held too", View.INVISIBLE, child.visibility)
        assertEquals("the node is draw-suppressed", true, DuoStockHold.shouldSuppressDraw(battery))
        assertEquals("the outside child is draw-suppressed", true, DuoStockHold.shouldSuppressDraw(child))
        assertEquals(
            "the captured stock slot is pinned",
            listOf(86, 63),
            DuoStockHold.pinnedSize(battery)?.toList()
        )

        row.requestLayout()
        row.measure(exactly(400), exactly(120))
        row.layout(0, 0, 400, 120)

        assertEquals(
            "the ring bounds are frozen by the stock slot",
            ringBefore.toList(),
            listOf(ring.left, ring.top, ring.right, ring.bottom)
        )
        println(
            "R32 keyguard ring freeze: before=${ringBefore.toList()} " +
                "after=${listOf(ring.left, ring.top, ring.right, ring.bottom)} battery=86x63"
        )
        assertEquals("the held battery keeps its stock width", 86, battery.width)
        assertEquals("the held battery keeps its stock height", 63, battery.height)
        assertEquals("the held keyguard battery paints no stock pixels", 0, stockPixels(row))
        assertEquals("the ring is never part of the hold", false, DuoStockHold.shouldSuppressDraw(ring))
    }

    @Test
    fun `a vendor re-show cannot paint the stock battery on any of the four surfaces`() {
        val surfaces = listOf("home", "keyguard", "qs", "shade")
        for (surface in surfaces) {
            val (battery, child) = batteryWithOutsideChild()
            val (row, ring) = rowWithRing(battery)
            val ringBefore = intArrayOf(ring.left, ring.top, ring.right, ring.bottom)
            val owner = "owner:$surface"

            val before = stockPixels(row)
            DuoStockHold.hold(battery, owner)
            // The vendor re-shows the node and its outside child after the hold: neither the
            // visibility write nor a fresh draw may put stock pixels back.
            battery.visibility = View.VISIBLE
            child.visibility = View.VISIBLE

            val after = stockPixels(row)
            println("R32 surface=$surface pixels before=$before after=$after ${ringBefore.toList()}")
            assertEquals("$surface: stock pixels existed before the hold", true, before > 0)
            assertEquals("$surface: no stock pixels remain", 0, after)
            assertEquals("$surface: the re-shown battery is still draw-gated", true,
                DuoStockHold.shouldSuppressDraw(battery))
            assertEquals("$surface: the re-shown child is still draw-gated", true,
                DuoStockHold.shouldSuppressDraw(child))
            assertEquals(
                "$surface: the ring bounds are unchanged",
                ringBefore.toList(),
                listOf(ring.left, ring.top, ring.right, ring.bottom)
            )
        }
    }

    @Test
    fun `vendor re-show is re-asserted by the hold refresh`() {
        val (battery, child) = batteryWithOutsideChild()
        val owner = Any()

        DuoStockHold.hold(battery, owner)
        child.visibility = View.VISIBLE
        assertEquals("the vendor re-show actually changed the child", View.VISIBLE, child.visibility)

        DuoStockHold.hold(battery, owner)

        assertEquals("the refresh re-hides the node", View.INVISIBLE, battery.visibility)
        assertEquals("the refresh re-hides the child", View.INVISIBLE, child.visibility)
        assertEquals("the refresh keeps exactly one hold", 1, DuoStockHold.heldCount())
    }

    @Test
    fun `the layout listener re-applies after a vendor re-show`() {
        val (battery, child) = batteryWithOutsideChild()
        val (row, _) = rowWithRing(battery)
        val owner = Any()
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        activity.setContentView(row)

        DuoStockHold.hold(battery, owner)
        child.visibility = View.VISIBLE
        // A real vendor restore also changes the laid-out box; that is what the listener sees.
        child.layout(0, 0, 30, 10)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the scheduled re-apply hides the child again", View.INVISIBLE, child.visibility)
    }

    @Test
    fun `owners are reference counted so a dropped surface cannot release another`() {
        val (battery, _) = batteryWithOutsideChild()
        val slotA = Any()
        val slotB = Any()

        DuoStockHold.hold(battery, slotA)
        DuoStockHold.hold(battery, slotB)
        assertEquals(1, DuoStockHold.heldCount())

        DuoStockHold.release(battery, slotA)
        assertTrue("slot B still owns the hold", DuoStockHold.holds(battery, slotB))
        assertEquals(View.INVISIBLE, battery.visibility)

        DuoStockHold.release(battery, slotB)
        assertFalse(DuoStockHold.holds(battery))
        assertEquals("the last release restores the stock view", View.VISIBLE, battery.visibility)
        assertEquals(0, DuoStockHold.heldCount())
    }

    @Test
    fun `master key release restores every surface and its pixels`() {
        val batteries = (0 until 4).map { batteryWithOutsideChild() }
        batteries.forEachIndexed { index, (battery, child) ->
            DuoStockHold.hold(battery, "surface:$index")
            battery.visibility = View.VISIBLE
            child.visibility = View.VISIBLE
            assertEquals(0, stockPixels(battery))
        }

        DuoStockHold.releaseAll()

        assertEquals(0, DuoStockHold.heldCount())
        for ((battery, child) in batteries) {
            assertNotEquals("a released battery is not left INVISIBLE", View.INVISIBLE, battery.visibility)
            assertFalse(DuoStockHold.shouldSuppressDraw(battery))
            assertFalse(DuoStockHold.shouldSuppressDraw(child))
            assertTrue("the stock child draws again", stockPixels(battery) > 0)
        }
    }

    @Test
    fun `a late child is adopted by the next refresh and released exactly`() {
        val battery = StockBattery(context)
        battery.layoutParams = ViewGroup.LayoutParams(86, 63)
        battery.measure(exactly(86), exactly(63))
        battery.layout(0, 0, 86, 63)
        val owner = Any()
        DuoStockHold.hold(battery, owner)

        val late = RedFill(context)
        late.layoutParams = FrameLayout.LayoutParams(40, 20)
        battery.addView(late)
        late.layout(2, 2, 42, 22)
        assertEquals("the late child starts stock", View.VISIBLE, late.visibility)

        DuoStockHold.hold(battery, owner)

        assertEquals("the refresh adopts the late child", View.INVISIBLE, late.visibility)
        assertTrue(DuoStockHold.shouldSuppressDraw(late))

        DuoStockHold.release(battery, owner)
        assertEquals("release restores the late child exactly", View.VISIBLE, late.visibility)
        assertFalse(DuoStockHold.shouldSuppressDraw(late))
    }

    @Test
    fun `the WILL_NOT_DRAW dispatchDraw path is suppressed too`() {
        val (battery, child) = batteryWithOutsideChild()
        val owner = Any()
        DuoStockHold.hold(battery, owner)
        // A WILL_NOT_DRAW ViewGroup is reached by the hardware renderer through dispatchDraw, not
        // View.draw; the gate must still stop the outside child.
        battery.setWillNotDraw(true)
        battery.visibility = View.VISIBLE
        child.visibility = View.VISIBLE

        val bitmap = viewport(86, 63)
        battery.dispatchForTest(Canvas(bitmap))
        var red = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == STOCK_RED) red++
            }
        }
        bitmap.recycle()

        assertEquals("dispatchDraw must paint no stock pixels", 0, red)
    }

    @Test
    fun `the layout hold keeps the stock slot even if the vendor collapses it`() {
        // Mirrors the production measure/layout hooks: pin the captured stock size. This is what keeps
        // the ring's sibling layout identical to 131 instead of the v3 0x0 collapse.
        class PinnedBattery(context: Context) : View(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val size = DuoStockHold.pinnedSize(this)
                if (size != null) {
                    setMeasuredDimension(size[0], size[1])
                } else {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }

            override fun layout(left: Int, top: Int, right: Int, bottom: Int) {
                val size = DuoStockHold.pinnedSize(this)
                if (size != null) {
                    super.layout(left, top, left + size[0], top + size[1])
                } else {
                    super.layout(left, top, right, bottom)
                }
            }
        }

        val battery = PinnedBattery(context)
        battery.layoutParams = ViewGroup.LayoutParams(86, 63)
        battery.measure(exactly(86), exactly(63))
        battery.layout(0, 0, 86, 63)
        val owner = Any()
        DuoStockHold.hold(battery, owner)

        // A vendor "collapse" request must not shrink the slot the ring was measured against.
        battery.measure(exactly(1), exactly(1))
        assertEquals("the measured size is pinned to stock", 86, battery.measuredWidth)
        assertEquals(63, battery.measuredHeight)
        battery.layout(0, 0, 0, 0)
        assertEquals("the laid-out width is pinned to stock", 86, battery.width)
        assertEquals("the laid-out height is pinned to stock", 63, battery.height)
    }

    @Test
    fun `a dropped root is not retained by the hold`() {
        // The hold map is weak-keyed. Everything the value reaches (the root field it used to carry,
        // the recorded originals and the layout listener) must not turn that weak key into a strong
        // one. The locals that created the surface live only inside this helper, so the only possible
        // remaining path to the root is DuoStockHold itself.
        val (rootRef, childRef) = holdThenDropSurface()
        assertEquals("the freshly held surface is registered", 1, DuoStockHold.heldCount())

        awaitCollected(rootRef, "the hold must not retain a dropped root")
        awaitCollected(childRef, "the hold must not retain a dropped subtree view")
        assertEquals("a collected root leaves no hold entry", 0, DuoStockHold.heldCount())
    }

    @Test
    fun `releaseOwner clears the draw and size snapshots and a re-hold works`() {
        val (battery, child) = batteryWithOutsideChild()
        val owner = Any()

        DuoStockHold.hold(battery, owner)
        assertTrue(DuoStockHold.shouldSuppressDraw(battery))
        assertEquals(listOf(86, 63), DuoStockHold.pinnedSize(battery)?.toList())

        DuoStockHold.releaseOwner(owner)

        assertEquals("the release drops the only entry", 0, DuoStockHold.heldCount())
        assertFalse("the root is no longer draw-gated", DuoStockHold.shouldSuppressDraw(battery))
        assertFalse("the child is no longer draw-gated", DuoStockHold.shouldSuppressDraw(child))
        assertNull("the pinned size is gone", DuoStockHold.pinnedSize(battery))

        DuoStockHold.hold(battery, owner)
        assertEquals("a re-hold re-registers the same surface", 1, DuoStockHold.heldCount())
        assertTrue(DuoStockHold.shouldSuppressDraw(battery))
        assertTrue(DuoStockHold.shouldSuppressDraw(child))
        assertEquals(listOf(86, 63), DuoStockHold.pinnedSize(battery)?.toList())
    }

    /**
     * Builds a held root and returns only weakly-referenced handles, so the caller cannot keep the
     * surface alive by accident. The owner is a plain [Any] that references nothing.
     */
    private fun holdThenDropSurface(): Pair<WeakReference<FrameLayout>, WeakReference<View>> {
        val root = FrameLayout(context)
        val child = View(context)
        root.addView(child, FrameLayout.LayoutParams(40, 20))
        root.layoutParams = ViewGroup.LayoutParams(86, 63)
        root.measure(exactly(86), exactly(63))
        root.layout(0, 0, 86, 63)
        DuoStockHold.hold(root, Any())
        assertEquals("the helper surface starts held", 1, DuoStockHold.heldCount())
        assertTrue(DuoStockHold.shouldSuppressDraw(root))
        return WeakReference(root) to WeakReference(child)
    }

    /** Bounded GC loop: no flaky "sleep a bit and hope"; it fails loudly if retention remains. */
    private fun awaitCollected(ref: WeakReference<*>, message: String) {
        var attempts = 0
        while (ref.get() != null && attempts < 100) {
            attempts++
            System.gc()
            System.runFinalization()
            // A small allocation makes a no-op/cached System.gc less likely to be skipped.
            repeat(64) { Any().hashCode() }
            Thread.sleep(2)
        }
        assertNull("$message (attempts=$attempts)", ref.get())
    }

    private companion object {
        const val STOCK_RED = 0xFFFF0000.toInt()
    }
}
