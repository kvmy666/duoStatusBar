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

        override fun setVisibility(visibility: Int) {
            visibilityWrites++
            if (visibility == View.GONE) goneWrites++
            super.setVisibility(visibility)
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
    fun `hold never rewrites layout params and restores visibility exactly`() {
        val view = battery()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hold(view)

        // R31b: 0 in a ConstraintLayout is MATCH_CONSTRAINT, so a params write could never be 0x0
        // (the failed QS hold logged widthBefore=86 heightBefore=56, phone-r31/m.txt:8175). The hold
        // must leave the original params untouched.
        assertEquals("the hold must not rewrite width", 86, view.layoutParams.width)
        assertEquals("the hold must not rewrite height", 63, view.layoutParams.height)
        assertEquals("the held node is INVISIBLE, never GONE", View.INVISIBLE, view.visibility)
        assertEquals("the hold must never write GONE", 0, view.goneWrites)
        assertTrue("the node is measure-gated", IosV3MeasureGate.shouldZero(view))

        // The Xposed measure gate pins the next measurement to 0x0; Robolectric has no hook, so the
        // test simulates the one measured pass the gate would produce.
        measureAndLayout(view, 0, 0)
        assertEquals(0, view.width)
        assertEquals(0, view.height)
        assertTrue(hold.proven(view))

        hold.release(view)

        assertEquals("release keeps the untouched width", 86, view.layoutParams.width)
        assertEquals("release keeps the untouched height", 63, view.layoutParams.height)
        assertEquals(View.VISIBLE, view.visibility)
        assertFalse(IosV3MeasureGate.shouldZero(view))
        assertEquals(0, hold.heldCount())
    }

    @Test
    fun `release all restores every held battery and is idempotent`() {
        val first = battery(86, 63)
        val second = battery(64, 53)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hold(first)
        hold.hold(second)
        assertEquals(2, hold.heldCount())
        assertEquals("the first battery keeps its width", 86, first.layoutParams.width)
        assertEquals("the second battery keeps its width", 64, second.layoutParams.width)
        assertEquals(View.INVISIBLE, first.visibility)
        assertEquals(View.INVISIBLE, second.visibility)
        assertTrue(IosV3MeasureGate.shouldZero(first))
        assertTrue(IosV3MeasureGate.shouldZero(second))

        hold.releaseAll()
        assertEquals(86, first.layoutParams.width)
        assertEquals(63, first.layoutParams.height)
        assertEquals(64, second.layoutParams.width)
        assertEquals(53, second.layoutParams.height)
        assertEquals(View.VISIBLE, first.visibility)
        assertEquals(View.VISIBLE, second.visibility)
        assertFalse(IosV3MeasureGate.shouldZero(first))
        assertFalse(IosV3MeasureGate.shouldZero(second))
        assertEquals(0, hold.heldCount())

        // Idempotent: a second release neither throws nor changes the untouched size.
        hold.releaseAll()
        hold.release(first)
        assertEquals(86, first.layoutParams.width)
        assertEquals(0, hold.heldCount())
        assertFalse(first.visibility == View.GONE)
    }

    @Test
    fun `a view without layout params is still held`() {
        val view = View(context)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hold(view)

        // R31b: the hold no longer needs layout params; the measure gate is the size owner.
        assertEquals(1, hold.heldCount())
        assertEquals(View.INVISIBLE, view.visibility)
        assertTrue(IosV3MeasureGate.shouldZero(view))

        hold.release(view)
        assertEquals(0, hold.heldCount())
        assertEquals(View.VISIBLE, view.visibility)
        assertFalse(IosV3MeasureGate.shouldZero(view))
    }

    // A battery whose layout params are already 0x0 keeps them; the hold still records it, hides the
    // subtree, gates it and attaches the re-apply listener.
    @Test
    fun `holding an already zero sized battery preserves its params`() {
        val view = battery()
        view.layoutParams = ViewGroup.LayoutParams(0, 0)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hold(view)
        assertEquals(0, view.layoutParams.width)
        assertEquals(0, view.layoutParams.height)
        assertEquals(1, hold.heldCount())
        assertEquals(View.INVISIBLE, view.visibility)
        assertTrue(IosV3MeasureGate.shouldZero(view))

        hold.hold(view)
        assertEquals("a second hold is a recorded no-op", 1, hold.heldCount())

        hold.release(view)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(0, hold.heldCount())
    }

    @Test
    fun `the 0x0 keyguard node with its outside child proves no visible descendant`() {
        val (node, child) = keyguardBatteryWithOutsideChild()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hold(node)

        // R31b: the node was laid out 0x0 already, so the hold must leave its params alone.
        assertEquals("the hold must not rewrite the node width", 86, node.layoutParams.width)
        assertEquals(63, node.layoutParams.height)
        assertEquals(View.INVISIBLE, node.visibility)
        assertEquals(
            "the child that drew at 3,-25-85,26 is INVISIBLE",
            View.INVISIBLE,
            child.visibility
        )
        assertTrue("the node identity is measure-gated", IosV3MeasureGate.shouldZero(node))
        assertTrue("the outside child identity is measure-gated", IosV3MeasureGate.shouldZero(child))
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
        assertFalse(IosV3MeasureGate.shouldZero(node))
        assertFalse(IosV3MeasureGate.shouldZero(child))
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
        IosV3MeasureGate.clear()

        hold.hold(node)
        node.layout(0, 0, 0, 0)
        assertTrue("the node is measure-gated from the hold", IosV3MeasureGate.shouldZero(node))

        val late = ImageView(context).apply {
            layoutParams = ViewGroup.LayoutParams(82, 51)
        }
        node.addView(late)
        late.layout(3, -25, 85, 26)
        assertEquals("the late child starts visible", View.VISIBLE, late.visibility)
        assertFalse("the late child is not gated before the proof", IosV3DrawGate.shouldSkip(late))
        assertFalse("the late child is not measure-gated before the proof", IosV3MeasureGate.shouldZero(late))

        assertTrue("the proof path adopts the live child", hold.proven(node))
        assertEquals("the late child is hidden by the proof", View.INVISIBLE, late.visibility)
        assertTrue("the late child is draw-gated", IosV3DrawGate.shouldSkip(late))
        assertTrue("the late child is measure-gated", IosV3MeasureGate.shouldZero(late))
        assertEquals(0, hold.visibleDescendants(node))

        hold.release(node)
        assertEquals("release restores the late child to VISIBLE", View.VISIBLE, late.visibility)
        assertEquals(82, late.layoutParams.width)
        assertEquals(51, late.layoutParams.height)
        assertFalse(IosV3DrawGate.shouldSkip(late))
        assertFalse(IosV3MeasureGate.shouldZero(late))
    }

    @Test
    fun `a vendor restoring the child makes the proof fail`() {
        val (node, child) = keyguardBatteryWithOutsideChild()
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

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
        IosV3MeasureGate.clear()

        hold.hold(node)
        assertTrue("the node identity is gated", IosV3DrawGate.shouldSkip(node))
        assertTrue("the outside child identity is gated", IosV3DrawGate.shouldSkip(child))
        assertTrue("the grandchild identity is gated", IosV3DrawGate.shouldSkip(grandChild))
        assertTrue("the node identity is measure-gated", IosV3MeasureGate.shouldZero(node))
        assertTrue("the outside child identity is measure-gated", IosV3MeasureGate.shouldZero(child))
        assertTrue("the grandchild identity is measure-gated", IosV3MeasureGate.shouldZero(grandChild))

        hold.release(node)
        assertFalse(IosV3DrawGate.shouldSkip(node))
        assertFalse(IosV3DrawGate.shouldSkip(child))
        assertFalse(IosV3DrawGate.shouldSkip(grandChild))
        assertFalse(IosV3MeasureGate.shouldZero(node))
        assertFalse(IosV3MeasureGate.shouldZero(child))
        assertFalse(IosV3MeasureGate.shouldZero(grandChild))
        hold.releaseAll()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
    }

    // R31b: the measure gate uses the same identity-only snapshot policy as the draw gate. The Xposed
    // hook cannot run under Robolectric, so the policy and the install flag are what is asserted here.
    @Test
    fun `the measure gate zeroes exactly the held identities and release unregisters them`() {
        val (node, child) = keyguardBatteryWithOutsideChild()
        val other = View(context)
        val hold = IosV3BatteryHold()
        IosV3MeasureGate.clear()

        assertFalse(IosV3MeasureGate.shouldZero(node))
        hold.hold(node)
        assertTrue("the held node is zeroed by the measure gate", IosV3MeasureGate.shouldZero(node))
        assertTrue("the held child is zeroed by the measure gate", IosV3MeasureGate.shouldZero(child))
        assertFalse("an unheld identity is not zeroed", IosV3MeasureGate.shouldZero(other))

        hold.release(node)
        assertFalse(IosV3MeasureGate.shouldZero(node))
        assertFalse(IosV3MeasureGate.shouldZero(child))
        // The snapshot survives an unregister of another identity.
        IosV3MeasureGate.register(listOf(other))
        assertTrue(IosV3MeasureGate.shouldZero(other))
        IosV3MeasureGate.clear()
        assertFalse(IosV3MeasureGate.shouldZero(other))
    }

    @Test
    fun `markInstalledForTest reports the policy and clear resets it`() {
        IosV3MeasureGate.clear()
        assertFalse(IosV3MeasureGate.installedForTest())

        IosV3MeasureGate.markInstalledForTest()
        assertTrue(IosV3MeasureGate.installedForTest())

        IosV3MeasureGate.clear()
        assertFalse(IosV3MeasureGate.installedForTest())
    }

    // A fake-held view exercises the policy without Xposed: it is zeroed by identity only while the
    // hold owns it, and the release unregisters it exactly.
    @Test
    fun `a fake held view is measure-gated only while held`() {
        val fake = View(context)
        IosV3MeasureGate.clear()
        IosV3MeasureGate.markInstalledForTest()

        IosV3MeasureGate.register(listOf(fake))
        assertTrue(IosV3MeasureGate.shouldZero(fake))
        assertTrue(IosV3MeasureGate.installedForTest())

        IosV3MeasureGate.unregister(listOf(fake))
        assertFalse(IosV3MeasureGate.shouldZero(fake))

        IosV3MeasureGate.clear()
        assertFalse(IosV3MeasureGate.installedForTest())
    }

    /**
     * R31c fix 1: the measure and layout hooks share one identity set on [IosV3MeasureGate]. A release
     * must remove the identity from both gates, otherwise a later layout pass could still be zeroed.
     */
    @Test
    fun `release unregisters the shared identity from both gates`() {
        val view = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(86, 56)
            layout(0, 0, 86, 56)
        }
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hold(view)
        assertTrue("the hold registers the draw gate", IosV3DrawGate.shouldSkip(view))
        // The production measure and layout hooks both call this one shouldZero predicate; there is no
        // separate layout set, so this single identity is what both hooks consult.
        assertTrue(
            "the hold registers the shared measure+layout identity",
            IosV3MeasureGate.shouldZero(view)
        )

        hold.release(view)
        assertFalse("release unregisters the draw gate", IosV3DrawGate.shouldSkip(view))
        assertFalse(
            "release unregisters the shared measure+layout identity",
            IosV3MeasureGate.shouldZero(view)
        )
        assertEquals(0, hold.heldCount())
        IosV3MeasureGate.clear()
    }

    /**
     * R31c fix 1: the gate policy is identity-only, so a view with a fixed dp size (the phone's measured
     * 86x56 QS battery) is covered exactly like a `MATCH_CONSTRAINT` node. The layout hook also reads
     * this same predicate, and the hold still never touches the fixed params.
     */
    @Test
    fun `the gate policy covers a fixed-size view`() {
        val fixed = battery(80, 56)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        IosV3MeasureGate.markInstalledForTest()

        hold.hold(fixed)
        assertTrue("a held fixed-size view is on the measure+layout set", IosV3MeasureGate.shouldZero(fixed))
        assertTrue("a held fixed-size view is on the draw set", IosV3DrawGate.shouldSkip(fixed))
        assertEquals("the hold keeps the fixed width", 80, fixed.layoutParams.width)
        assertEquals("the hold keeps the fixed height", 56, fixed.layoutParams.height)
        assertTrue("the installed policy is visible to the test", IosV3MeasureGate.installedForTest())

        // Mirrors the production measure hook: for a held identity it writes 0x0 and skips the original
        // measure, so the predicted size is 0x0 even though the fixed params still say 80x56. The layout
        // hook reads this same predicate and lays the view out at (l, t, l, t).
        val predictedWidth = if (IosV3MeasureGate.shouldZero(fixed)) 0 else fixed.layoutParams.width
        val predictedHeight = if (IosV3MeasureGate.shouldZero(fixed)) 0 else fixed.layoutParams.height
        assertEquals("a held fixed-size view is predicted 0x0 wide", 0, predictedWidth)
        assertEquals("a held fixed-size view is predicted 0x0 tall", 0, predictedHeight)

        hold.release(fixed)
        assertFalse(IosV3MeasureGate.shouldZero(fixed))
        assertFalse(IosV3DrawGate.shouldSkip(fixed))
        assertEquals(0, hold.heldCount())
        IosV3MeasureGate.clear()
    }

    // ---- R31g host mode ---------------------------------------------------------------------------

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    /**
     * R31g: the adopted battery is the host. Its own visibility and measured size stay the stock
     * values (the host gate replaces measure/draw); only the descendants are hidden. The host is not in
     * the 0x0 measure/draw gates, and every restored visibility is exact.
     */
    @Test
    fun `host children mode hides only descendants and leaves the host stock`() {
        val host = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(500, 82)
            layout(0, 0, 500, 82)
        }
        val child = BatterySpy(context).apply {
            layoutParams = ViewGroup.LayoutParams(40, 40)
        }
        val goneChild = BatterySpy(context).apply {
            layoutParams = ViewGroup.LayoutParams(10, 10)
            visibility = View.GONE
            // The intentional construction-time GONE is not a write made by the hold.
            goneWrites = 0
        }
        host.addView(child)
        host.addView(goneChild)
        child.layout(3, 3, 43, 43)
        goneChild.layout(0, 0, 10, 10)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hostChildren(host)

        assertEquals("the host keeps its stock visibility", View.VISIBLE, host.visibility)
        assertEquals("a visible descendant is hidden", View.INVISIBLE, child.visibility)
        assertEquals("a GONE descendant is made INVISIBLE", View.INVISIBLE, goneChild.visibility)
        assertEquals("host mode never writes GONE", 0, child.goneWrites)
        assertEquals(0, goneChild.goneWrites)
        assertFalse("the host is not in the 0x0 measure gate", IosV3MeasureGate.shouldZero(host))
        assertFalse("the host is not in the 0x0 draw gate", IosV3DrawGate.shouldSkip(host))
        assertFalse(
            "host mode does not measure-gate descendants",
            IosV3MeasureGate.shouldZero(child)
        )
        assertTrue("descendants are draw-gated", IosV3DrawGate.shouldSkip(child))
        assertTrue(IosV3DrawGate.shouldSkip(goneChild))

        hold.release(host)
        assertEquals("the host visibility is untouched on release", View.VISIBLE, host.visibility)
        assertEquals("the visible child is restored exactly", View.VISIBLE, child.visibility)
        assertEquals("the GONE child is restored exactly", View.GONE, goneChild.visibility)
        assertFalse(IosV3DrawGate.shouldSkip(child))
        assertFalse(IosV3DrawGate.shouldSkip(goneChild))
        assertEquals(0, hold.heldCount())
    }

    @Test
    fun `host mode re-hides a restored child once`() {
        val host = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(230, 41)
        }
        val child = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(10, 10)
        }
        host.addView(child)
        host.layout(0, 0, 230, 41)
        child.layout(0, 0, 10, 10)
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hostChildren(host)
        assertEquals(View.INVISIBLE, child.visibility)

        // The real re-apply fires inside a layout traversal; IosV3LayoutPass defers the mutation to the
        // next main-loop turn, exactly as the production traversal hook does.
        IosV3LayoutPass.resetForTest()
        child.visibility = View.VISIBLE
        IosV3LayoutPass.forceInPassForTest(true)
        child.layout(0, 0, 11, 10)
        IosV3LayoutPass.forceInPassForTest(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a vendor restore is answered once", View.INVISIBLE, child.visibility)

        IosV3LayoutPass.resetForTest()
        child.visibility = View.VISIBLE
        IosV3LayoutPass.forceInPassForTest(true)
        child.layout(0, 0, 12, 10)
        IosV3LayoutPass.forceInPassForTest(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("the once-guard stops a loop", View.VISIBLE, child.visibility)

        hold.release(host)
    }

    /**
     * R31g proof: the gate size, no visible descendant and the preserved stock end edge must all hold.
     * The host is laid out through [IosV3HostGate.rewriteLayout] so the stock end edge is recorded.
     */
    @Test
    fun `host proof requires the gate size no visible descendants and the stock end edge`() {
        val host = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(500, 82)
        }
        val child = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(10, 10)
        }
        host.addView(child)
        child.layout(0, 0, 10, 10)
        val renderer = IosBlockView(context)
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        IosV3HostGate.register(host, renderer, width = 230, height = 41)
        val hold = IosV3BatteryHold()
        hold.hostChildren(host)

        val edges = IosV3HostGate.rewriteLayout(host, 0, 0, 500, 82)
            ?: throw AssertionError("expected host layout edges")
        host.measure(exactly(230), exactly(41))
        host.layout(edges[0], edges[1], edges[2], edges[3])

        assertTrue("a gated, hidden, end-preserving host proves", hold.hostProven(host, 230, 41))
        assertTrue(hold.proven(host))
        assertEquals(500, host.right)

        assertFalse("a different block size fails the proof", hold.hostProven(host, 231, 41))

        // Same measured size, but the end edge is no longer the captured stock edge.
        host.layout(260, 20, 490, 61)
        assertFalse("a moved end edge fails the proof", hold.hostProven(host, 230, 41))

        host.layout(edges[0], edges[1], edges[2], edges[3])
        child.visibility = View.VISIBLE
        assertFalse("a visible descendant fails the proof", hold.hostProven(host, 230, 41))
        assertEquals("the proof adopts nothing back into visibility", View.VISIBLE, child.visibility)

        hold.release(host)
        IosV3HostGate.clear()
    }
}
