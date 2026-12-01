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
    fun `end aligned margin moves the block and the earlier siblings together`() {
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

        val applied = applier().apply(blk, row, IosV3Placement(8f, 0f), endAligned = true, barHeightPx = 30)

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
    fun `a negative x clamps at zero margin`() {
        val row = horizontal(Gravity.END)
        val blk = block()
        row.addView(blk)
        val lp = params(blk)
        lp.rightMargin = 4
        layout(row, 300, 30)

        applier().apply(blk, row, IosV3Placement(-8f, 0f), endAligned = true, barHeightPx = 30)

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

    @Test
    fun `a FrameLayout row is also a margin row`() {
        val row = FrameLayout(context)
        val blk = block()
        row.addView(blk)
        layout(row, 300, 30)

        val applied = applier().apply(blk, row, IosV3Placement(8f, 0f), endAligned = true, barHeightPx = 30)

        assertTrue(applied.applied)
        assertEquals(16, params(blk).rightMargin)
    }

    @Test
    fun `only leaving the bar is worth a log line`() {
        assertFalse(IosV3PlacementModel.shouldLog(leaveBar = false))
        assertTrue(IosV3PlacementModel.shouldLog(leaveBar = true))
    }

    @Test
    fun `in-bar moves do not log and the leaving transition logs once`() {
        L.clearRecentForTest()
        val row = horizontal(Gravity.END)
        val blk = block()
        row.addView(blk)
        layout(row, 300, 30)
        val applier = applier()

        applier.apply(blk, row, IosV3Placement(8f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 300, 30)
        assertFalse("an in-bar move logged", L.recentText().contains("v3 placement"))

        applier.apply(blk, row, IosV3Placement(8f, -5f), endAligned = true, barHeightPx = 30)
        val leaving = L.recentText()
        assertEquals(1, Regex("v3 placement: surface=home").findAll(leaving).count())
        assertTrue(leaving.contains("leaveBar=yes"))

        // A second leaving move on the same surface reuses the one-shot key.
        applier.apply(blk, row, IosV3Placement(12f, -5f), endAligned = true, barHeightPx = 30)
        assertEquals(
            1,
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

    private fun applier() = IosV3PlacementApplier("home")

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
