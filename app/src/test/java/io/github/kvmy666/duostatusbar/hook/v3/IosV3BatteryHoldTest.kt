package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R31 fix 1: hold the adopted battery node **and its whole subtree**.
 *
 * Phone evidence: `phone-v3c/sysui-dump.txt:22246` shows keyguard `StatBatteryMeterView#battery` at
 * 0x0 while its child `battery_icon_view` is VISIBLE at `3,-25-85,26` (`:22252`). A parent-only 0x0
 * hold is therefore incomplete: the child must become INVISIBLE and draw-suppressed too.
 *
 * The draw gate is identity-only; its set logic is tested here without Xposed.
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

    /** Runs `post` inline so a test can replay the early post before the first layout pass. */
    private class PostImmediatelyView(context: Context) : FrameLayout(context) {
        override fun post(action: Runnable): Boolean {
            action.run()
            return true
        }
    }

    /**
     * R31 follow-up: the queued `post` can run before the first layout after the hold, when the node
     * still measures the stock 86x56. That early probe must NOT report `not_zero`; the proof is only
     * evaluated on the first real layout change.
     */
    @Test
    fun `awaitProof waits for the first layout instead of failing on the early post`() {
        val node = PostImmediatelyView(context).apply {
            layoutParams = ViewGroup.LayoutParams(86, 56)
        }
        val child = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(10, 10)
        }
        node.addView(child)
        node.layout(0, 0, 86, 56)
        child.layout(0, 0, 10, 10)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()

        hold.hold(node)
        assertEquals("the pre-layout node keeps the stock width", 86, node.width)
        assertEquals(56, node.height)

        var calls = 0
        var nodeZero = false
        var visible = -1
        hold.awaitProof(node) { zero, descendants ->
            calls++
            nodeZero = zero
            visible = descendants
        }

        // The overridden post ran the early probe inline before any layout: no callback, no failure.
        assertEquals("an early post before layout must not report a failure", 0, calls)

        // First real layout pass: the node is 0x0 and the held child is already INVISIBLE.
        node.layout(0, 0, 0, 0)

        assertEquals("the first layout proves exactly once", 1, calls)
        assertTrue(nodeZero)
        assertEquals(0, visible)

        hold.release(node)
    }

    /**
     * The measured keyguard shape: a 0x0 node with a VISIBLE child drawing outside it at
     * `3,-25-85,26` (`sysui-dump.txt:22246,:22252`).
     */
    private fun keyguardBatteryWithOutsideChild(): Pair<FrameLayout, ImageView> {
        val node = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(86, 63)
        }
        val child = ImageView(context).apply {
            layoutParams = ViewGroup.LayoutParams(82, 51)
        }
        node.addView(child)
        node.layout(0, 37, 0, 37)
        child.layout(3, -25, 85, 26)
        return node to child
    }

    @Test
    fun `hold zeroes the node makes the subtree invisible and restores exactly`() {
        val view = battery()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()

        hold.hold(view)

        assertEquals("the hold sets width to zero", 0, view.layoutParams.width)
        assertEquals("the hold sets height to zero", 0, view.layoutParams.height)
        assertEquals("the held node is INVISIBLE, never GONE", View.INVISIBLE, view.visibility)
        assertEquals("the hold must never write GONE", 0, view.goneWrites)

        // Simulate the real one-layout-pass proof.
        measureAndLayout(view, 0, 0)
        assertEquals(0, view.width)
        assertEquals(0, view.height)
        assertTrue(hold.proven(view))

        // A vendor restore (size + visibility) is re-zeroed once by the listener.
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
        IosV3DrawGate.clear()

        hold.hold(first)
        hold.hold(second)
        assertEquals(2, hold.heldCount())
        assertEquals(0, first.layoutParams.width)
        assertEquals(0, second.layoutParams.width)
        assertEquals(View.INVISIBLE, first.visibility)
        assertEquals(View.INVISIBLE, second.visibility)

        hold.releaseAll()
        assertEquals(86, first.layoutParams.width)
        assertEquals(63, first.layoutParams.height)
        assertEquals(64, second.layoutParams.width)
        assertEquals(53, second.layoutParams.height)
        assertEquals(View.VISIBLE, first.visibility)
        assertEquals(View.VISIBLE, second.visibility)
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

    // A battery whose layout params are already 0x0 needs no reassignment and no layout request; the
    // hold still records it, hides the subtree and attaches the re-apply listener.
    @Test
    fun `holding an already zero sized battery does not request a layout`() {
        val view = battery()
        view.layoutParams = ViewGroup.LayoutParams(0, 0)
        val before = view.layoutRequests
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()

        hold.hold(view)
        assertEquals("an already 0x0 view must not request a layout", before, view.layoutRequests)
        assertEquals(1, hold.heldCount())
        assertEquals(View.INVISIBLE, view.visibility)

        hold.hold(view)
        assertEquals("a second hold is a recorded no-op", before, view.layoutRequests)
        assertEquals(1, hold.heldCount())

        measureAndLayout(view, 0, 0)
        assertEquals("a zero layout must not request another one", before, view.layoutRequests)
    }

    @Test
    fun `the 0x0 keyguard node with its outside child proves no visible descendant`() {
        val (node, child) = keyguardBatteryWithOutsideChild()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()

        hold.hold(node)

        assertEquals("the node stays alive at 0x0", 0, node.layoutParams.width)
        assertEquals(0, node.layoutParams.height)
        assertEquals(View.INVISIBLE, node.visibility)
        assertEquals(
            "the child that drew at 3,-25-85,26 is INVISIBLE",
            View.INVISIBLE,
            child.visibility
        )
        assertEquals(0, hold.visibleDescendants(node))
        assertTrue(hold.proven(node))

        hold.release(node)

        assertEquals("release restores the child exactly", View.VISIBLE, child.visibility)
        assertEquals(82, child.layoutParams.width)
        assertEquals(51, child.layoutParams.height)
        assertEquals(3, child.left)
        assertEquals(-25, child.top)
        assertEquals(85, child.right)
        assertEquals(26, child.bottom)
        assertFalse(IosV3DrawGate.shouldSkip(child))
    }

    /**
     * R31 review fix 2: the hold is live. A vendor/Compose battery that adds a child after the hold is
     * adopted on the next proof, not left visible and undraw-gated while the proof still says proven.
     */
    @Test
    fun `a child added after the hold is held gated and restored`() {
        val node = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(86, 63)
        }
        val first = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(10, 10)
        }
        node.addView(first)
        node.layout(0, 0, 0, 0)
        first.layout(0, 0, 10, 10)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()

        hold.hold(node)
        node.layout(0, 0, 0, 0)

        val late = ImageView(context).apply {
            layoutParams = ViewGroup.LayoutParams(82, 51)
        }
        node.addView(late)
        late.layout(3, -25, 85, 26)
        assertEquals("the late child starts visible", View.VISIBLE, late.visibility)
        assertFalse("the late child is not gated before the proof", IosV3DrawGate.shouldSkip(late))

        assertTrue("the proof path adopts the live child", hold.proven(node))
        assertEquals("the late child is hidden by the proof", View.INVISIBLE, late.visibility)
        assertTrue("the late child is draw-gated", IosV3DrawGate.shouldSkip(late))
        assertEquals(0, hold.visibleDescendants(node))

        hold.release(node)
        assertEquals("release restores the late child to VISIBLE", View.VISIBLE, late.visibility)
        assertEquals(82, late.layoutParams.width)
        assertEquals(51, late.layoutParams.height)
        assertFalse(IosV3DrawGate.shouldSkip(late))
    }

    @Test
    fun `a vendor restoring the child makes the proof fail`() {
        val (node, child) = keyguardBatteryWithOutsideChild()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()

        hold.hold(node)
        child.visibility = View.VISIBLE

        assertEquals(1, hold.visibleDescendants(node))
        assertFalse(hold.proven(node))
        assertTrue("the node itself still measures 0x0", node.width == 0 && node.height == 0)

        hold.release(node)
    }

    @Test
    fun `awaitProof calls once with the node zero state and visible descendants`() {
        val (node, child) = keyguardBatteryWithOutsideChild()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        hold.hold(node)
        node.layout(0, 0, 0, 0)

        var calls = 0
        var nodeZero = false
        var visible = -1
        hold.awaitProof(node) { zero, descendants ->
            calls++
            nodeZero = zero
            visible = descendants
        }

        assertEquals("an already-proven node proves immediately", 1, calls)
        assertTrue(nodeZero)
        assertEquals(0, visible)

        // A later layout change must not call again, even after the vendor restores the child.
        child.visibility = View.VISIBLE
        node.layout(1, 1, 1, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("the proof callback never repeats", 1, calls)

        hold.release(node)
    }

    @Test
    fun `awaitProof reports a restored node as not zero`() {
        val view = battery()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        hold.hold(view)

        var calls = 0
        var nodeZero = true
        hold.awaitProof(view) { zero, _ ->
            calls++
            nodeZero = zero
        }
        // Simulate a vendor parent that keeps the stock size despite the 0x0 params.
        measureAndLayout(view, 86, 63)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, calls)
        assertFalse(nodeZero)
        hold.release(view)
    }

    @Test
    fun `the draw gate skips exactly the registered identities and clears`() {
        val first = View(context)
        val second = View(context)
        IosV3DrawGate.clear()

        IosV3DrawGate.register(listOf(first, second))
        assertTrue(IosV3DrawGate.shouldSkip(first))
        assertTrue(IosV3DrawGate.shouldSkip(second))
        assertFalse(IosV3DrawGate.shouldSkip(View(context)))

        IosV3DrawGate.unregister(listOf(first))
        assertFalse(IosV3DrawGate.shouldSkip(first))
        assertTrue(IosV3DrawGate.shouldSkip(second))

        IosV3DrawGate.clear()
        assertFalse(IosV3DrawGate.shouldSkip(second))
    }

    // R31 review fix 5: shouldSkip reads a lock-free snapshot copied on every register/unregister/clear.
    @Test
    fun `the draw gate snapshot follows register unregister and clear`() {
        val first = View(context)
        val second = View(context)
        IosV3DrawGate.clear()
        assertFalse(IosV3DrawGate.shouldSkip(first))

        IosV3DrawGate.register(listOf(first))
        assertTrue(IosV3DrawGate.shouldSkip(first))
        assertFalse("an unregistered identity stays out of the snapshot", IosV3DrawGate.shouldSkip(second))

        IosV3DrawGate.register(listOf(second))
        assertTrue(IosV3DrawGate.shouldSkip(first))
        assertTrue(IosV3DrawGate.shouldSkip(second))

        IosV3DrawGate.unregister(listOf(first))
        assertFalse(IosV3DrawGate.shouldSkip(first))
        assertTrue("another surface's identity survives the unregister", IosV3DrawGate.shouldSkip(second))

        IosV3DrawGate.clear()
        assertFalse(IosV3DrawGate.shouldSkip(second))
    }

    @Test
    fun `hold registers every subtree identity and release unregisters them`() {
        val (node, child) = keyguardBatteryWithOutsideChild()
        val grandChild = View(context)
        node.addView(grandChild)
        grandChild.layout(0, 0, 10, 10)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()

        hold.hold(node)
        assertTrue("the node identity is gated", IosV3DrawGate.shouldSkip(node))
        assertTrue("the outside child identity is gated", IosV3DrawGate.shouldSkip(child))
        assertTrue("the grandchild identity is gated", IosV3DrawGate.shouldSkip(grandChild))

        hold.release(node)
        assertFalse(IosV3DrawGate.shouldSkip(node))
        assertFalse(IosV3DrawGate.shouldSkip(child))
        assertFalse(IosV3DrawGate.shouldSkip(grandChild))
        hold.releaseAll()
        IosV3DrawGate.clear()
    }
}
