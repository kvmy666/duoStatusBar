package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Placement model (brainstorm Q4/Q7, design §8, contract R29-L1 task B).
 *
 * X moves through the row's end margin so the siblings laid out from the end keep their gap (Q7);
 * Y is a translation so only the block moves. The applier stores the exact original margins and
 * translation and restores them on teardown. Margins are px; the settings are dp (Q4). Density is
 * pinned to 2.0 (xhdpi) so the dp->px assertions are exact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "xhdpi")
class IosPlacementTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val density: Float get() = context.resources.displayMetrics.density

    @Test
    fun `density is pinned to two`() {
        assertEquals(2f, density, 0f)
    }

    @Test
    fun `endAligned reads only end and right gravity`() {
        assertTrue(IosV3PlacementModel.endAligned(Gravity.END))
        assertTrue(IosV3PlacementModel.endAligned(Gravity.RIGHT))
        assertFalse(IosV3PlacementModel.endAligned(Gravity.START))
        assertFalse(IosV3PlacementModel.endAligned(Gravity.LEFT))
        assertFalse(IosV3PlacementModel.endAligned(Gravity.CENTER_HORIZONTAL))
        assertFalse(IosV3PlacementModel.endAligned(0))
    }

    @Test
    fun `marginPx rounds and clamps at zero`() {
        assertEquals(16, IosV3PlacementModel.marginPx(0, 8f, 2f))
        assertEquals(7, IosV3PlacementModel.marginPx(3, 2f, 2f))
        assertEquals(0, IosV3PlacementModel.marginPx(4, -8f, 2f))
        assertEquals(4, IosV3PlacementModel.marginPx(4, Float.NaN, 2f))
    }

    @Test
    fun `translationY converts dp to px`() {
        assertEquals(10f, IosV3PlacementModel.translationYPx(5f, 2f), 0f)
        assertEquals(0f, IosV3PlacementModel.translationYPx(Float.NaN, 2f), 0f)
    }

    @Test
    fun `leavesBar boundary`() {
        assertFalse(IosV3PlacementModel.leavesBar(0f, 10f, 10))
        assertTrue(IosV3PlacementModel.leavesBar(-0.5f, 10f, 10))
        assertTrue(IosV3PlacementModel.leavesBar(0f, 10.5f, 10))
        assertFalse(IosV3PlacementModel.leavesBar(-5f, 5f, 0))
    }

    @Test
    fun `gap is negative when the pieces overlap`() {
        val a = RectF(0f, 0f, 10f, 10f)
        assertEquals(5f, IosV3PlacementModel.gapPx(a, RectF(15f, 0f, 25f, 10f)), 0f)
        assertEquals(-5f, IosV3PlacementModel.gapPx(a, RectF(5f, 0f, 15f, 10f)), 0f)
        assertEquals(5f, IosV3PlacementModel.gapPx(RectF(15f, 0f, 25f, 10f), a), 0f)
    }

    @Test
    fun `a negative end margin move shifts the block and the earlier siblings together`() {
        val row = horizontal(Gravity.END)
        val a = block()
        val b = block()
        val blk = block()
        row.addView(a)
        row.addView(b)
        row.addView(blk)
        val lp = params(blk)
        lp.rightMargin = 4
        layout(row, 300, 30)
        val a0 = a.left
        val b0 = b.left
        val blk0 = blk.left

        // X is screen-right positive: a negative X grows the end margin, moving the end-packed block
        // (and its linked siblings) left by 16 px.
        val applied = applier().apply(blk, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)

        assertTrue(applied.applied)
        assertEquals(4 + 16, lp.rightMargin)
        layout(row, 300, 30)
        assertEquals(-16, a.left - a0)
        assertEquals(-16, b.left - b0)
        assertEquals(-16, blk.left - blk0)
    }

    @Test
    fun `y moves only the block`() {
        val row = horizontal(Gravity.END)
        val sibling = block()
        val blk = block()
        row.addView(sibling)
        row.addView(blk)
        layout(row, 300, 30)

        applier().apply(blk, row, IosV3Placement(0f, 5f), endAligned = true, barHeightPx = 30)

        assertEquals(10f, blk.translationY, 0f)
        assertEquals(0f, sibling.translationY, 0f)
        assertEquals(0, params(blk).rightMargin)
    }

    @Test
    fun `start aligned uses the start margin`() {
        val row = horizontal(Gravity.START)
        val blk = block()
        val sibling = block()
        row.addView(blk)
        row.addView(sibling)
        layout(row, 300, 30)
        val blk0 = blk.left
        val sibling0 = sibling.left

        applier().apply(blk, row, IosV3Placement(8f, 0f), endAligned = false, barHeightPx = 30)

        val lp = params(blk)
        assertEquals(16, lp.leftMargin)
        assertEquals(0, lp.rightMargin)
        layout(row, 300, 30)
        assertEquals(16, blk.left - blk0)
        assertEquals(16, sibling.left - sibling0)
    }

    @Test
    fun `restore returns the exact margins and translation, idempotently`() {
        val row = horizontal(Gravity.START)
        val blk = block()
        row.addView(blk)
        val lp = params(blk)
        lp.leftMargin = 3
        lp.rightMargin = 7
        lp.topMargin = 1
        lp.bottomMargin = 2
        blk.translationY = 4f
        layout(row, 300, 30)

        val applier = applier()
        applier.apply(blk, row, IosV3Placement(8f, 5f), endAligned = true, barHeightPx = 30)
        assertNotEquals(7, lp.rightMargin)
        assertEquals(10f, blk.translationY, 0f)

        applier.restore()

        assertEquals(3, lp.leftMargin)
        assertEquals(7, lp.rightMargin)
        assertEquals(1, lp.topMargin)
        assertEquals(2, lp.bottomMargin)
        assertEquals(4f, blk.translationY, 0f)

        applier.restore()
        assertEquals(7, lp.rightMargin)
        assertEquals(4f, blk.translationY, 0f)
    }

    @Test
    fun `a non margin parent is a no op and touches nothing`() {
        val blk = View(context)
        blk.layoutParams = ViewGroup.LayoutParams(20, 20)
        blk.translationY = 3f

        val applied = applier().apply(blk, FrameLayout(context), IosV3Placement(8f, 5f), true, 30)

        assertFalse(applied.applied)
        assertEquals("no_margin", applied.reason)
        assertEquals(3f, blk.translationY, 0f)
    }

    @Test
    fun `a positive x clamps the end margin at zero`() {
        val row = horizontal(Gravity.END)
        val blk = block()
        row.addView(blk)
        val lp = params(blk)
        lp.rightMargin = 4
        layout(row, 300, 30)

        // Screen-right X reduces the end margin; it can never go below zero.
        applier().apply(blk, row, IosV3Placement(8f, 0f), endAligned = true, barHeightPx = 30)

        assertEquals(0, lp.rightMargin)
    }

    @Test
    fun `current reports the applied placement`() {
        val row = horizontal(Gravity.END)
        val blk = block()
        row.addView(blk)
        layout(row, 300, 30)
        val applier = applier()
        applier.apply(blk, row, IosV3Placement(8f, 5f), endAligned = true, barHeightPx = 30)

        val current = applier.current(blk)

        assertEquals(8f, current.xDp, 0.01f)
        assertEquals(5f, current.yDp, 0.01f)
    }

    // R30 addendum 2: a proven, unchanged placement must not request another layout pass; the margin is
    // already where it was and the probe never needs the row to re-lay-out. Before the guard, apply()
    // called row.requestLayout() on every settle, which is the per-layout churn this change removes.
    @Test
    fun `a proven unchanged placement does not request another row layout`() {
        val row = CountingRow(context)
        val blk = block()
        row.addView(blk)
        layout(row, 300, 30)
        val applier = applier()
        val placement = IosV3Placement(8f, 0f)

        applier.apply(blk, row, placement, endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)
        if (!applier.isProven(blk, placement)) {
            row.requestLayout()
            layout(row, 300, 30)
        }
        assertTrue("the first apply must be proven before the cache hit is meaningful", applier.isProven(blk, placement))

        val before = row.requests
        applier.apply(blk, row, placement, endAligned = false, barHeightPx = 30)

        assertEquals("an unchanged proven placement must not relayout", before, row.requests)
    }

    @Test
    fun `a FrameLayout row is also a margin row`() {
        val row = FrameLayout(context)
        val blk = block()
        row.addView(blk)
        layout(row, 300, 30)

        val applied = applier().apply(blk, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)

        assertTrue(applied.applied)
        assertEquals(16, params(blk).rightMargin)
    }

    // R30 fix 5.2: every applied change is logged after a real layout pass, not only a one-shot
    // "left the bar" transition.
    @Test
    fun `each applied change logs its requested measured route`() {
        L.clearRecentForTest()
        val row = horizontal(Gravity.START)
        val blk = block()
        row.addView(blk)
        layout(row, 300, 30)
        val applier = applier()

        applier.apply(blk, row, IosV3Placement(8f, 0f), endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)
        val first = L.recentText()
        assertTrue(first, first.contains("v3 placement: surface=home"))
        assertTrue(first, first.contains("requested=8.0"))
        assertTrue(first, first.contains("route=margin"))

        applier.apply(blk, row, IosV3Placement(12f, 0f), endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)
        assertEquals(
            2,
            Regex("v3 placement: surface=home").findAll(L.recentText()).count()
        )
    }

    @Test
    fun `placement source has no android util log and no polling`() {
        val text = read("app/src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosPlacement.kt")
        assertFalse(text.contains("android.util.Log"))
        assertFalse(text.contains("postDelayed"))
        assertFalse(text.contains("Choreographer"))
    }

    // R30 review fix 4: a fallback that never reaches the target must undo its row translation before
    // the failure is recorded, so the row and its siblings are not left shifted.
    @Test
    fun `a fallback that never reaches the target leaves the row untranslated and fails`() {
        L.clearRecentForTest()
        val row = MarginIgnoringEndSideContentLayout(context)
        val block = FixedLocationBlock(context, fixedX = 100)
        block.layoutParams = ViewGroup.MarginLayoutParams(20, 20)
        row.addView(block)
        layout(row, 300, 30)
        val applier = applier()

        applier.apply(block, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 300, 30)
        // The fallback phase is proven by the next layout pass; force it so Robolectric dispatches the
        // listener even though the row bounds did not change.
        row.requestLayout()
        layout(row, 300, 30)

        assertEquals("a failed placement must not leave the row shifted", 0f, row.translationX, 0f)
        val log = L.recentText()
        assertTrue(log, log.contains("route=failed"))
        assertTrue(log, log.contains("reason=no_move"))
    }

    @Test
    fun `a successful row translation fallback keeps the shift until restore`() {
        val row = MarginIgnoringEndSideContentLayout(context)
        val block = block()
        row.addView(block)
        layout(row, 300, 30)
        val applier = applier()

        applier.apply(block, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 300, 30)

        assertEquals("the successful fallback stays shifted", -16f, row.translationX, 0.01f)
        applier.restore()
        assertEquals("restore returns the row exactly", 0f, row.translationX, 0f)
    }

    // R30 review fix 5: the stored listener must not capture the block strongly, or the value defeats
    // the weak key and keeps a discarded surface alive.
    @Test
    fun `the stored listener does not strongly reference the block`() {
        val row = CountingRow(context)
        val block = block()
        row.addView(block)
        layout(row, 300, 30)
        val applier = applier()
        applier.apply(block, row, IosV3Placement(8f, 0f), endAligned = false, barHeightPx = 30)

        val storedField = IosV3PlacementApplier::class.java.getDeclaredField("stored")
        storedField.isAccessible = true
        val storedMap = storedField.get(applier) as Map<*, *>
        val stored = storedMap[block] ?: throw AssertionError("no stored state for the block")
        val listenerField = stored.javaClass.getDeclaredField("listener")
        listenerField.isAccessible = true
        val listener = listenerField.get(stored) ?: throw AssertionError("no listener stored")
        val captured = listener.javaClass.declaredFields.mapNotNull { field ->
            field.isAccessible = true
            field.get(listener)
        }

        assertFalse(
            "the listener must not capture the block strongly (that defeats the weak key)",
            captured.any { it === block }
        )
    }

    @Test
    fun `exactly one listener is added and it is removed on finish and restore`() {
        val row = CountingRow(context)
        val block = block()
        row.addView(block)
        layout(row, 300, 30)
        val applier = applier()

        applier.apply(block, row, IosV3Placement(8f, 0f), endAligned = false, barHeightPx = 30)
        assertEquals(1, row.listeners)
        layout(row, 300, 30)
        assertEquals("finish removes the one-shot listener", 0, row.listeners)

        applier.apply(block, row, IosV3Placement(12f, 0f), endAligned = false, barHeightPx = 30)
        assertEquals(1, row.listeners)
        applier.restore()
        assertEquals("restore removes the pending listener", 0, row.listeners)
    }

    // R30 review fix 4: an unchanged placement the last layout already proved must keep its proof and
    // must not install another listener. Before the guard, apply() cleared `proven` and waited for a
    // layout pass that a margin path never requests, so isProven() went false forever.
    @Test
    fun `an unchanged proven placement keeps its proof and installs no listener`() {
        val row = CountingRow(context)
        val block = block()
        row.addView(block)
        layout(row, 300, 30)
        val applier = applier()
        val placement = IosV3Placement(8f, 0f)

        applier.apply(block, row, placement, endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)
        assertTrue("the first apply must prove", applier.isProven(block, placement))
        assertEquals("the proof removes its one-shot listener", 0, row.listeners)

        val again = applier.apply(block, row, placement, endAligned = false, barHeightPx = 30)

        assertTrue(again.applied)
        assertEquals("margin", again.reason)
        assertTrue("the proof must survive an unchanged apply", applier.isProven(block, placement))
        assertEquals("no listener is needed without a change", 0, row.listeners)
    }

    // R30 review fix 4: apply() may run off the UI thread while the layout listener verifies on UI, so
    // the screen-location buffer must be per thread, never one shared IntArray.
    @Test
    fun `the on screen location buffer is thread local`() {
        val field = IosV3PlacementApplier::class.java.getDeclaredField("screenLocation")
        field.isAccessible = true
        assertTrue(
            "each thread must get its own screen-location buffer, found ${field.type}",
            ThreadLocal::class.java.isAssignableFrom(field.type)
        )
    }

    // R31c fix 4: a row that proved the margin is ignored must never probe the margin again. Before
    // this, every X change re-applied the margin, undid it and deferred the row translation, so the
    // stock position showed for a frame and the block pulsed.
    @Test
    fun `30 rapid X changes apply one row_translation per change with zero route switches`() {
        val row = MarginIgnoringEndSideContentLayout(context)
        // Keep the block mid-root so the fix-B visible-bounds clamp never engages in this test.
        val spacer = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(500, 20) }
        val block = block()
        row.addView(spacer)
        row.addView(block)
        layout(row, 1080, 30)
        val applier = applier()

        // Prove the row_translation route once (the margin is ignored, so the fallback runs).
        applier.apply(block, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 1080, 30)
        assertEquals("row_translation", applier.routeForTest(block))
        assertTrue(applier.isProven(block, IosV3Placement(-8f, 0f)))
        L.clearRecentForTest()

        for (step in 1..30) {
            val xDp = -(8f + step)
            val applied = applier.apply(
                block,
                row,
                IosV3Placement(xDp, 0f),
                endAligned = true,
                barHeightPx = 30
            )

            assertEquals("every change must take the direct route", "row_translation", applied.reason)
            assertEquals("no route switch at step $step", "row_translation", applier.routeForTest(block))
            assertEquals(
                "the row follows the request exactly at step $step",
                xDp * density,
                row.translationX,
                0.01f
            )
        }

        val state = storedState(applier, block)
        assertNull("a direct apply must leave no pending listener", field(state, "listener"))
        assertNull("a direct apply must leave no queued probe", field(state, "pending"))

        val log = L.recentText()
        assertFalse("no margin_delta after the route was proven: $log", log.contains("margin_delta"))
        assertFalse("no failed placement after the route was proven: $log", log.contains("route=failed"))
        assertEquals(
            "one placement line per change",
            30,
            Regex("v3 placement: surface=home").findAll(log).count()
        )
    }

    @Test
    fun `a new block on the same row uses row_translation directly`() {
        val row = MarginIgnoringEndSideContentLayout(context)
        val first = block()
        row.addView(first)
        layout(row, 300, 30)
        val applier = applier()
        applier.apply(first, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 300, 30)
        assertEquals("row_translation", applier.routeForTest(first))

        val second = block()
        row.addView(second)
        layout(row, 300, 30)
        L.clearRecentForTest()
        val applied = applier.apply(second, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)

        assertEquals("row_translation", applied.reason)
        assertEquals("row_translation", applier.routeForTest(second))
        assertEquals("the sibling shift is not counted twice", -16f, row.translationX, 0.01f)
        assertTrue(L.recentText(), L.recentText().contains("route=row_translation"))
        assertTrue(L.recentText(), L.recentText().contains("reason=direct"))
        assertFalse(L.recentText(), L.recentText().contains("margin_delta"))
    }

    @Test
    fun `a different row with working margins still uses margin`() {
        val row = horizontal(Gravity.END)
        val block = block()
        row.addView(block)
        layout(row, 300, 30)
        val applier = applier()
        val placement = IosV3Placement(-8f, 0f)

        applier.apply(block, row, placement, endAligned = true, barHeightPx = 30)
        layout(row, 300, 30)

        assertTrue(applier.isProven(block, placement))
        assertEquals("a margin row stays on the margin route", "margin", applier.routeForTest(block))
        val next = applier.apply(block, row, IosV3Placement(-12f, 0f), endAligned = true, barHeightPx = 30)
        assertEquals("margin", next.reason)
        assertEquals("margin", applier.routeForTest(block))
    }

    @Test
    fun `restore returns exact original margins and translations after a direct row translation`() {
        val row = MarginIgnoringEndSideContentLayout(context)
        val block = block()
        row.addView(block)
        val lp = params(block)
        lp.leftMargin = 3
        lp.rightMargin = 7
        lp.topMargin = 1
        lp.bottomMargin = 2
        block.translationY = 4f
        row.translationX = 5f
        layout(row, 300, 30)
        val applier = applier()

        applier.apply(block, row, IosV3Placement(-8f, 5f), endAligned = true, barHeightPx = 30)
        layout(row, 300, 30)

        assertEquals("row_translation", applier.routeForTest(block))
        assertEquals(5f - 16f, row.translationX, 0.01f)
        assertEquals(10f, block.translationY, 0f)

        applier.restore()

        assertEquals(3, lp.leftMargin)
        assertEquals(7, lp.rightMargin)
        assertEquals(1, lp.topMargin)
        assertEquals(2, lp.bottomMargin)
        assertEquals(4f, block.translationY, 0f)
        assertEquals("the row returns to its exact original translation", 5f, row.translationX, 0f)
    }

    // R31c fix B: a row-translated block past the root is clipped by the parent (owner's ~90 % gone
    // fragment at a large X). The direct route clamps to the visible root in the same single frame.
    @Test
    fun `a large X clamps the direct row translation inside the 1080 root`() {
        L.clearRecentForTest()
        val row = MarginIgnoringEndSideContentLayout(context)
        val spacer = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(900, 20) }
        val block = block()
        row.addView(spacer)
        row.addView(block)
        layout(row, 1080, 30)
        val applier = applier()

        // Prove the row_translation route once; the block sits at x=900.
        applier.apply(block, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 1080, 30)
        assertEquals("row_translation", applier.routeForTest(block))
        L.clearRecentForTest()

        // +200 dp = +400 px would put the right edge at 1320; clamp to 1080 - 20 - 900 = 160 px.
        val applied = applier.apply(
            block,
            row,
            IosV3Placement(200f, 0f),
            endAligned = true,
            barHeightPx = 30
        )

        assertEquals("row_translation", applied.reason)
        assertEquals("the row translation is clamped to the root", 160f, row.translationX, 0.01f)
        val rightEdge = block.left + row.translationX + block.width
        assertTrue("the block's right edge ($rightEdge) must stay inside the 1080 root", rightEdge <= 1080f)
        val log = L.recentText()
        assertTrue(log, log.contains("reason=clamped"))
        assertTrue(log, log.contains("applied=160"))
        val state = storedState(applier, block)
        assertNull("a clamped apply must not install a probe", field(state, "listener"))
        assertNull("a clamped apply must not leave a pending request", field(state, "pending"))

        // A normal X still applies exactly and stays on the direct route.
        val normal = applier.apply(
            block,
            row,
            IosV3Placement(-8f, 0f),
            endAligned = true,
            barHeightPx = 30
        )
        assertEquals("row_translation", normal.reason)
        assertEquals("a normal X is not clamped", -16f, row.translationX, 0.01f)
        assertTrue(L.recentText(), L.recentText().contains("reason=direct"))
    }

    // R31c fix B frame-level assertion: once the route is proven, a direct change writes the row's
    // translationX exactly once, to the final target. A baseline write would be the stock frame the
    // owner saw before ours.
    @Test
    fun `the proven row translation writes only the final target never the baseline`() {
        val row = TrackingMarginIgnoringRow(context)
        val spacer = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(500, 20) }
        val block = block()
        row.addView(spacer)
        row.addView(block)
        layout(row, 1080, 30)
        val applier = applier()

        applier.apply(block, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 1080, 30)
        assertEquals("row_translation", applier.routeForTest(block))
        row.writes.clear()

        applier.apply(block, row, IosV3Placement(-12f, 0f), endAligned = true, barHeightPx = 30)

        assertEquals(
            "the direct path must write the final target exactly once",
            listOf(-24f),
            row.writes
        )
        assertFalse("the baseline translation must never be written", row.writes.contains(0f))
    }

    /** A margin-ignoring row that records every `translationX` write (frame-level baseline check). */
    private class TrackingMarginIgnoringRow(context: Context) : ViewGroup(context) {
        val writes = ArrayList<Float>()

        override fun setTranslationX(value: Float) {
            writes.add(value)
            super.setTranslationX(value)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            var width = 0
            var height = 0
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                val params = child.layoutParams
                val childWidth = params?.width?.takeIf { it > 0 } ?: 20
                val childHeight = params?.height?.takeIf { it > 0 } ?: 20
                child.measure(
                    MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY)
                )
                width += child.measuredWidth
                height = maxOf(height, child.measuredHeight)
            }
            setMeasuredDimension(
                resolveSize(width, widthMeasureSpec),
                resolveSize(height, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            var x = 0
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                child.layout(x, 0, x + child.measuredWidth, child.measuredHeight)
                x += child.measuredWidth
            }
        }
    }

    /** A block whose on-screen x is fixed, so neither margin nor row translation can ever reach it. */
    private class FixedLocationBlock(context: Context, private val fixedX: Int) : View(context) {
        override fun isAttachedToWindow(): Boolean = true

        override fun getLocationOnScreen(outLocation: IntArray) {
            outLocation[0] = fixedX
            outLocation[1] = 0
        }
    }

    /** Counts live layout listeners so the one-shot registration/removal is observable. */
    private class CountingRow(context: Context) : FrameLayout(context) {
        var listeners: Int = 0
        var requests: Int = 0

        override fun requestLayout() {
            requests++
            super.requestLayout()
        }

        override fun addOnLayoutChangeListener(listener: View.OnLayoutChangeListener) {
            listeners++
            super.addOnLayoutChangeListener(listener)
        }

        override fun removeOnLayoutChangeListener(listener: View.OnLayoutChangeListener) {
            listeners--
            super.removeOnLayoutChangeListener(listener)
        }
    }

    private fun applier() = IosV3PlacementApplier("home")

    /** The applier's private per-block state, used to assert no listener/probe is left pending. */
    private fun storedState(applier: IosV3PlacementApplier, block: View): Any {
        val storedField = IosV3PlacementApplier::class.java.getDeclaredField("stored")
        storedField.isAccessible = true
        val storedMap = storedField.get(applier) as Map<*, *>
        return storedMap[block] ?: throw AssertionError("no stored state for the block")
    }

    private fun field(state: Any, name: String): Any? {
        val field = state.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(state)
    }

    private fun block() = View(context).apply {
        layoutParams = ViewGroup.MarginLayoutParams(20, 20)
    }

    private fun params(view: View) = view.layoutParams as ViewGroup.MarginLayoutParams

    private fun horizontal(gravity: Int) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
    }

    private fun layout(row: ViewGroup, width: Int, height: Int) {
        row.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, width, height)
    }

    private fun read(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.exists()) return candidate.readText(Charsets.UTF_8)
            dir = dir.parentFile
        }
        throw AssertionError("$relative not found")
    }
}
