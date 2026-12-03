package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.constraintlayout.motion.widget.MotionLayout
import androidx.constraintlayout.widget.ConstraintLayout as AndroidxConstraintLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * R31e fix 2: the insertion primitive on a **real** `androidx.constraintlayout.widget.ConstraintLayout`,
 * not the name-shape stand-in used by [IosV3AttachTest].
 *
 * The measured OOS16 QS row narrows to 9 px because `IosBlockView` hangs outside its parent
 * (`phone-r31d/dump.txt:10562` battery `-220,8--220,8`). The block copies the battery's params and is
 * then pinned to PARENT on all four sides, so a wrap_content row counts the block and the row width
 * follows the block width. This test is the production primitive; the runtime row-width proof belongs
 * to the layout harness.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "420dpi")
class IosV3InserterConstraintTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun fixedLp(width: Int, height: Int): AndroidxConstraintLayout.LayoutParams =
        AndroidxConstraintLayout.LayoutParams(width, height)

    /**
     * The measured QS-root row: `quick_qs_status_icons` (ConstraintLayout) holding `statusIcons` at the
     * start and `batteryRemainingIcon` at the end. The battery is the phone's 86x56 box, or the
     * `MATCH_CONSTRAINT` variant (0x0 + all four parent anchors) the measure hook disagrees with.
     */
    private fun qsRow(matchConstraint: Boolean = false): Pair<AndroidxConstraintLayout, View> {
        val row = AndroidxConstraintLayout(context)
        val icons = View(context)
        row.addView(
            icons,
            fixedLp(20, 56).apply {
                startToStart = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                topToTop = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = AndroidxConstraintLayout.LayoutParams.PARENT_ID
            }
        )
        val battery = View(context)
        val batteryLp = if (matchConstraint) {
            fixedLp(0, 0).apply {
                startToStart = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                topToTop = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = AndroidxConstraintLayout.LayoutParams.PARENT_ID
            }
        } else {
            fixedLp(86, 56).apply {
                endToEnd = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                topToTop = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = AndroidxConstraintLayout.LayoutParams.PARENT_ID
            }
        }
        row.addView(battery, batteryLp)
        return row to battery
    }

    private fun measureAndLayout(view: ViewGroup) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun assertRowFollowsBlock(matchConstraint: Boolean) {
        val label = if (matchConstraint) "MATCH_CONSTRAINT" else "fixed 86x56"
        val (row, battery) = qsRow(matchConstraint)
        val block = View(context).apply { layoutParams = fixedLp(230, 56) }

        val result = IosV3Inserter.insert(row, battery, block)
        measureAndLayout(row)

        assertTrue(result.inserted)
        assertTrue("$label: the copied params are constrained", result.constrained)
        assertSame(row, block.parent)
        assertEquals("$label: the block keeps its measured width", 230, block.width)
        assertEquals("$label: the block keeps its measured height", 56, block.height)
        assertTrue(
            "$label: row.width=${row.width} must follow block.width=${block.width}",
            abs(row.width - block.width) <= 5
        )
        assertTrue("$label: block left inside the row: ${block.left}", block.left >= 0)
        assertTrue(
            "$label: block right inside the row: ${block.right} <= ${row.width}",
            block.right <= row.width
        )
        assertTrue("$label: block top inside the row: ${block.top}", block.top >= 0)
        assertTrue(
            "$label: block bottom inside the row: ${block.bottom} <= ${row.height}",
            block.bottom <= row.height
        )
    }

    @Test
    fun `a production sized block makes the row as wide as the block`() {
        assertRowFollowsBlock(matchConstraint = false)
    }

    @Test
    fun `a match constraint battery still lets the row follow the block`() {
        assertRowFollowsBlock(matchConstraint = true)
    }

    @Test
    fun `the copied params are end aligned to par and start anchors are cleared`() {
        val (row, battery) = qsRow()
        // A battery with an end-to-start style anchor to prove the conflicting fields are cleared.
        (battery.layoutParams as AndroidxConstraintLayout.LayoutParams).apply {
            startToEnd = 0x7f0a0c01
            topToBottom = 0x7f0a0c02
        }
        val block = View(context).apply { layoutParams = fixedLp(230, 56) }

        IosV3Inserter.insert(row, battery, block)

        val lp = block.layoutParams as AndroidxConstraintLayout.LayoutParams
        assertEquals(AndroidxConstraintLayout.LayoutParams.PARENT_ID, lp.endToEnd)
        assertEquals(AndroidxConstraintLayout.LayoutParams.PARENT_ID, lp.topToTop)
        assertEquals(AndroidxConstraintLayout.LayoutParams.PARENT_ID, lp.bottomToBottom)
        // R31f: only the end edge is pinned. A copied start anchor or a centered bias is what put the
        // block 58 px past the stock end on phone 126.
        assertEquals(-1, lp.startToStart)
        assertEquals(-1, lp.startToEnd)
        assertEquals(-1, lp.endToStart)
        assertEquals(-1, lp.topToBottom)
        assertEquals(-1, lp.bottomToTop)
        assertEquals(-1, lp.baselineToBaseline)
        assertEquals("the horizontal bias is pushed to the end", 1f, lp.horizontalBias, 0.001f)
        assertEquals("the vertical bias stays centered", 0.5f, lp.verticalBias, 0.001f)
    }

    /**
     * R31f: the block must end where the stock battery ended. The battery carries a nonzero end
     * margin (`rightMargin`/`marginEnd`), so the block copies that same margin and is end-aligned; the
     * wrapped row is `block.width + endMargin` wide, and the block's end edge is the stock battery's
     * end edge, not the held battery's zero-width anchor.
     */
    @Test
    fun `the block is end aligned to the stock battery end and its end margin`() {
        val endMargin = 24
        val row = AndroidxConstraintLayout(context)
        row.addView(
            View(context),
            fixedLp(126, 56).apply {
                startToStart = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                topToTop = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = AndroidxConstraintLayout.LayoutParams.PARENT_ID
            }
        )
        val battery = View(context)
        row.addView(
            battery,
            fixedLp(86, 56).apply {
                endToEnd = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                topToTop = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                rightMargin = endMargin
            }
        )
        val block = View(context).apply { layoutParams = fixedLp(212, 56) }

        val result = IosV3Inserter.insert(row, battery, block)
        measureAndLayout(row)

        val lp = block.layoutParams as AndroidxConstraintLayout.LayoutParams
        println(
            "R31f end margin: row=${row.width}x${row.height}, " +
                "battery=${battery.left}..${battery.right}, " +
                "block=${block.left}..${block.right}, " +
                "margins=${lp.leftMargin}/${lp.rightMargin} bias=${lp.horizontalBias}"
        )
        assertTrue(result.inserted)
        assertTrue("the copied params are constrained", result.constrained)
        assertSame(row, block.parent)
        assertEquals("the block keeps its measured width", 212, block.width)
        assertEquals("the block keeps its measured height", 56, block.height)
        assertEquals("the stock end margin is copied", endMargin, lp.rightMargin)
        assertEquals("the start margin is cleared", 0, lp.leftMargin)
        assertEquals("the block is end aligned", 1f, lp.horizontalBias, 0.001f)
        assertTrue(
            "block.right=${block.right} == row.width-endMargin=${row.width - endMargin}",
            abs((row.width - endMargin) - block.right) <= 1
        )
        assertTrue(
            "block end=${block.right} == stock battery end=${battery.right}",
            abs(block.right - battery.right) <= 2
        )
        assertTrue(
            "row.width=${row.width} must follow block.width+endMargin=${block.width + endMargin}",
            abs(row.width - (block.width + endMargin)) <= 5
        )
        assertTrue("block left inside the row: ${block.left}", block.left >= 0)
        assertTrue(
            "block right inside the row: ${block.right} <= ${row.width}",
            block.right <= row.width
        )
        assertTrue("block top inside the row: ${block.top}", block.top >= 0)
        assertTrue(
            "block bottom inside the row: ${block.bottom} <= ${row.height}",
            block.bottom <= row.height
        )
    }

    /**
     * R31f fix 1: `MotionLayout` extends `ConstraintLayout`, so the end pin must not be gated on the
     * parent's simple name ending in `ConstraintLayout`. The copied params carry the real constraint
     * fields and the same end rule applies.
     */
    @Test
    fun `a MotionLayout row is end aligned to the stock battery end`() {
        val endMargin = 24
        val row = MotionLayout(context)
        val battery = View(context)
        row.addView(
            battery,
            AndroidxConstraintLayout.LayoutParams(86, 56).apply {
                endToEnd = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                topToTop = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = AndroidxConstraintLayout.LayoutParams.PARENT_ID
                rightMargin = endMargin
            }
        )
        val block = View(context).apply {
            layoutParams = AndroidxConstraintLayout.LayoutParams(212, 56)
        }

        val result = IosV3Inserter.insert(row, battery, block)
        measureAndLayout(row)

        val lp = block.layoutParams as AndroidxConstraintLayout.LayoutParams
        println(
            "R31f MotionLayout: row=${row.width}x${row.height}, " +
                "battery=${battery.left}..${battery.right}, " +
                "block=${block.left}..${block.right}"
        )
        assertTrue(result.inserted)
        assertTrue("the copied params are constrained", result.constrained)
        assertEquals(AndroidxConstraintLayout.LayoutParams.PARENT_ID, lp.endToEnd)
        assertEquals("the horizontal bias is pushed to the end", 1f, lp.horizontalBias, 0.001f)
        assertEquals("the end margin is copied", endMargin, lp.rightMargin)
        assertTrue(
            "block end=${block.right} == row.width-endMargin=${row.width - endMargin}",
            abs((row.width - endMargin) - block.right) <= 1
        )
        assertTrue(
            "block end=${block.right} == stock battery end=${battery.right}",
            abs(block.right - battery.right) <= 2
        )
        assertTrue(
            "row.width=${row.width} must follow block.width+endMargin=${block.width + endMargin}",
            abs(row.width - (block.width + endMargin)) <= 5
        )
    }
}
