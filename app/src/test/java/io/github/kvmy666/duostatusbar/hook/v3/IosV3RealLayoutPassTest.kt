package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.IosBatteryReading
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * R31b fix 3: a real layout-pass harness for the battery hold, not a synthetic measure call.
 *
 * Each cycle builds one of the measured parent shapes (QS [ConstraintLayout], keyguard [LinearLayout],
 * home [FrameLayout] and home [RelativeLayout]) and runs a full `measure` -> `layout` -> `draw` pass
 * (1080x200 to a real [Bitmap] canvas) at every phase:
 *
 * 1. attach: battery + sibling + block, baseline pass (battery measures its stock size).
 * 2. hold: [IosV3BatteryHold.hold], real pass, node is 0x0 and `proven`, exactly one block in the row.
 * 3. forced failure: the vendor restores the node frame and a VISIBLE positive-area child appears in
 *    the battery subtree; the proof callback reports `not_zero` and queues a rollback through
 *    [IosV3LayoutPass]. The block must still be attached immediately after the pass (the mutation was
 *    deferred out of layout), then the queue is idled and the block is gone.
 * 4. re-attach: a fresh hold + fresh block, real pass, proven again with at most one block.
 * 5. teardown: release, remove the block, real pass, the battery measures its original nonzero size
 *    and is VISIBLE again; parent and battery child counts are unchanged.
 *
 * Honesty boundary (do not fake a pass): the production Xposed `View.measure` and `View.layout` hooks
 * cannot install or run inside Robolectric. [ZeroAwareView] consults the exact same identity predicate
 * the hooks use ([IosV3MeasureGate.shouldZero]) and pins itself to 0x0 in **both** `onMeasure` and
 * `layout` only for held identities. The real parents still do the layout, so this exercises what
 * `ConstraintLayout.onLayout` actually does with a held child. The hooks themselves are covered by the
 * policy unit tests (IosV3BatteryHoldTest) and must be confirmed by the emulator module log
 * (`v3 attach: verdict=ok`).
 *
 * The pre-fix failure is not simulated silently: `withoutMeasureGateHeldConstraintBatteryStaysNonZero`
 * and `withoutIdentityGateFixedAndMatchConstraintBatteriesStayNonZero` remove the gate identity after
 * the hold and prove that a real [ConstraintLayout] then lays the held battery out at its stock size
 * (fixed and `MATCH_CONSTRAINT`). The main cycles therefore fail if the gate predicate is lost.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3RealLayoutPassTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private data class Shape(
        val name: String,
        val parent: ViewGroup,
        val battery: ZeroAwareView,
        val sibling: View
    )

    /** The three real QS battery sizing modes the OOS `batteryRemainingIcon` node can carry. */
    private enum class BatterySizing(val label: String) {
        FIXED("fixed"),
        MATCH_CONSTRAINT("match-constraint"),
        WRAP_CONTENT("wrap-content")
    }

    /**
     * Stand-in for the production hooked `View`. It is a [FrameLayout] so the forced-failure cycle can
     * add a VISIBLE positive-area child to the battery subtree. Its `onMeasure` **and** `layout` mirror
     * the two rules the Xposed hooks apply: a held identity measures 0x0 and lays out `(l, t, l, t)`,
     * everything else measures/lays out normally. The real parents still perform the layout, so this
     * exercises what `ConstraintLayout.onLayout` actually does with a held child.
     *
     * [zeroWhenHeld] is the honesty switch used by `constraintHoldFailureUsesNonZeroNode` and the
     * forced-failure cycle: the battery stays registered in the measure gate while deliberately
     * ignoring it, which is the phone's `reason=not_zero` failure (the node frame restored nonzero, no
     * injected descendant required).
     */
    private class ZeroAwareView(context: Context) : FrameLayout(context) {
        var zeroWhenHeld: Boolean = true

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (zeroWhenHeld && IosV3MeasureGate.shouldZero(this)) {
                setMeasuredDimension(0, 0)
                return
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        /**
         * `ViewGroup.layout` is final (production hooks the framework method itself), so the stand-in
         * applies the same `(l, t, l, t)` frame rule at its own `onLayout`. Listeners still receive the
         * requested bounds, but the final width/height — what `proven` and the proof callback read —
         * stay 0x0, mirroring the layout hook.
         */
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            if (zeroWhenHeld && IosV3MeasureGate.shouldZero(this)) {
                setLeft(l)
                setTop(t)
                setRight(l)
                setBottom(t)
            }
        }
    }

    /** R31f fix 1: a vendor parent that returns the battery's own params object from `generateLayoutParams`. */
    private class SameParamsParent(context: Context) : FrameLayout(context) {
        override fun generateLayoutParams(p: ViewGroup.LayoutParams?): ViewGroup.LayoutParams =
            p ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
    }

    /** A params class with no `(ViewGroup.LayoutParams)` constructor, so the defensive copy must fail. */
    private class NoCopyParams(width: Int, height: Int) : ViewGroup.MarginLayoutParams(width, height)

    @Before
    fun setUp() {
        IosV3MeasureGate.clear()
        IosV3DrawGate.clear()
        IosV3LayoutPass.resetForTest()
    }

    @After
    fun tearDown() {
        IosV3LayoutPass.resetForTest()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
    }

    @Test
    fun qsConstraintParentSurvivesFiftyCycles() {
        runParent(ShapeFactory.NAME_QS, CYCLES) { qsConstraintShape() }
    }

    @Test
    fun keyguardLinearParentSurvivesFiftyCycles() {
        runParent(ShapeFactory.NAME_KEYGUARD, CYCLES) { keyguardLinearShape() }
    }

    @Test
    fun homeFrameParentSurvivesFiftyCycles() {
        runParent(ShapeFactory.NAME_HOME_FRAME, CYCLES) { homeFrameShape() }
    }

    @Test
    fun homeRelativeParentSurvivesFiftyCycles() {
        runParent(ShapeFactory.NAME_HOME_RELATIVE, CYCLES) { homeRelativeShape() }
    }

    /**
     * R31c fix 1: the real QS `batteryRemainingIcon` node is measured in a [ConstraintLayout] that lays
     * its children out from the solver size, so the layout mirror (not only the measure mirror) is what
     * keeps it 0x0. Each of the three real sizing modes is held for [CYCLES] full attach/hold/teardown
     * cycles: fixed dp, `MATCH_CONSTRAINT` (0x0 + four parent constraints) and `WRAP_CONTENT`.
     */
    @Test
    fun qsBatterySizingVariantsSurviveFiftyCycles() {
        for (sizing in BatterySizing.values()) {
            runVariantParent(sizing, CYCLES)
        }
    }

    /**
     * R31e: the QS-root row must keep stock-equivalent geometry after the production block replaces the
     * held battery. The row is measured as a `wrap_content` header (`quick_qs_status_icons`), so its
     * width comes from its children: a held battery must not collapse the row below the block, which is
     * what made the OOS slide target degenerate on the phone.
     */
    @Test
    fun qsRootRowWidthMatchesBlockWidthFixed() {
        assertQsRootRowKeepsBlockWidth(BatterySizing.FIXED)
    }

    @Test
    fun qsRootRowWidthMatchesBlockWidthMatchConstraint() {
        assertQsRootRowKeepsBlockWidth(BatterySizing.MATCH_CONSTRAINT)
    }

    /**
     * R31f: the block must end at the stock battery end even when the row (and the battery) carries a
     * nonzero end margin. The row is laid out with a fixed right edge, like the real header, so the
     * end comparison is the actual window edge, not the wrap width.
     */
    @Test
    fun qsRootRowEndMatchesStockWithEndMargin() {
        assertQsRootRowKeepsBlockWidth(BatterySizing.FIXED, endMargin = 24)
    }

    /**
     * R31f fix 1: non-constraint rows get their own end-aligned params. Each row is a `wrap_content`
     * child placed at the end of a 1080 px parent, so the end edge is fixed while the row width follows
     * the block; the block must end where the stock battery did (row end - end margin).
     */
    @Test
    fun frameRowEndMatchesStockWithEndMargin() {
        assertParentRowEndAligned("home-frame") { root ->
            val row = FrameLayout(context).apply { id = Ids.HOME_ROW }
            val battery = batteryNode().apply { id = Ids.BATTERY }
            row.addView(
                battery,
                FrameLayout.LayoutParams(
                    BATTERY_WIDTH,
                    BATTERY_HEIGHT,
                    Gravity.END or Gravity.CENTER_VERTICAL
                ).apply { rightMargin = PARENT_END_MARGIN }
            )
            root.addView(
                row,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    BATTERY_HEIGHT,
                    Gravity.END or Gravity.CENTER_VERTICAL
                )
            )
            row to battery
        }
    }

    @Test
    fun relativeRowEndMatchesStockWithEndMargin() {
        assertParentRowEndAligned("home-relative") { root ->
            val row = RelativeLayout(context).apply { id = Ids.HOME_ROW }
            val battery = batteryNode().apply { id = Ids.BATTERY }
            row.addView(
                battery,
                RelativeLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                    addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                    addRule(RelativeLayout.CENTER_VERTICAL)
                    rightMargin = PARENT_END_MARGIN
                }
            )
            root.addView(
                row,
                FrameLayout.LayoutParams(
                    BLOCK_WIDTH + PARENT_END_MARGIN,
                    BATTERY_HEIGHT,
                    Gravity.END or Gravity.CENTER_VERTICAL
                )
            )
            row to battery
        }
    }

    @Test
    fun linearRowEndMatchesStockWithEndMargin() {
        assertParentRowEndAligned("keyguard-linear") { root ->
            val row = LinearLayout(context).apply {
                id = Ids.SYSTEM_ICONS
                orientation = LinearLayout.HORIZONTAL
            }
            val battery = batteryNode().apply { id = Ids.BATTERY }
            row.addView(
                battery,
                LinearLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    rightMargin = PARENT_END_MARGIN
                }
            )
            root.addView(
                row,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    BATTERY_HEIGHT,
                    Gravity.END or Gravity.CENTER_VERTICAL
                )
            )
            row to battery
        }
    }

    /**
     * R31f fix 2: a full-width horizontal `LinearLayout` ignores the block's horizontal `Gravity.END`.
     * The battery's params are end-aligned with [PARENT_END_MARGIN]; after the hold and insert the block
     * is laid out at the left, then the post-layout translation moves its visual end to the row end
     * minus the copied end margin.
     */
    @Test
    fun fullWidthLinearRowMovesBlockToRowEndWithEndMargin() {
        val root = FrameLayout(context)
        val row = LinearLayout(context).apply {
            id = Ids.SYSTEM_ICONS
            orientation = LinearLayout.HORIZONTAL
        }
        val battery = batteryNode().apply { id = Ids.BATTERY }
        row.addView(
            battery,
            LinearLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                rightMargin = PARENT_END_MARGIN
            }
        )
        root.addView(
            row,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                BATTERY_HEIGHT
            )
        )
        val hold = IosV3BatteryHold()
        try {
            layoutPass(root)
            val rowWidth = row.width
            assertEquals("the row is full width", ROW_WIDTH, rowWidth)
            // The battery's own params ask for the end, which a horizontal LinearLayout ignores; the
            // intended stock end is therefore the row end minus the copied end margin.
            val stockBatteryEnd = rowWidth - PARENT_END_MARGIN

            hold.hold(battery)
            val block = productionBlock()
            val inserted = IosV3Inserter.insert(row, battery, block)
            assertTrue(
                "the production inserter must place the block: ${inserted.reason}",
                inserted.inserted
            )
            assertSame("the block stays in the row", row, block.parent)

            layoutPass(root)
            val translation = IosV3RowEndAlignment.apply(row, block)
            assertTrue("a horizontal LinearLayout must be end-translated", translation != null)

            val visualEnd = IosV3RowProof.endInWindow(block) ?: -1
            val check = IosV3RowProof.check(row, block, rowWidth, stockBatteryEnd)
            val proof = check.line(IosV3Surface.HOME)
            println(
                "R31f full-width-linear: rowWidth=$rowWidth blockWidth=${check.blockWidth} " +
                    "blockLeft=${block.left} translationX=${block.translationX} " +
                    "visualEnd=$visualEnd expectedEnd=${rowWidth - PARENT_END_MARGIN} " +
                    "stockEnd=$stockBatteryEnd endEdgeDelta=${check.endEdgeDelta}"
            )
            assertEquals(
                "the block's visual end must be the row end minus the end margin",
                rowWidth - PARENT_END_MARGIN,
                visualEnd
            )
            assertTrue(
                "the visual end must match the intended stock battery end ±2: $proof",
                abs(visualEnd - stockBatteryEnd) <= 2
            )
            assertTrue("the block must stay inside the row: $proof", check.inside)
            assertEquals("the row keeps its full width", rowWidth, check.rowWidthAfter)
            assertEquals("the end delta is measured after the translation", 0, check.endEdgeDelta)
        } finally {
            hold.releaseAll()
        }
    }

    /**
     * R31f fix 1: a vendor `generateLayoutParams` may return the battery's own params. Mutating that
     * object would corrupt the held battery, so the inserter must copy it before pinning.
     */
    @Test
    fun sameObjectBatteryParamsAreCopiedAndNeverMutated() {
        val parent = SameParamsParent(context)
        val battery = batteryNode().apply { id = Ids.BATTERY }
        val batteryParams = ConstraintLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            startToEnd = 0x7f0b0010
            endToStart = 0x7f0b0011
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            leftMargin = 7
            topMargin = 11
            rightMargin = PARENT_END_MARGIN
            bottomMargin = 13
            horizontalBias = 0.25f
            verticalBias = 0.75f
        }
        battery.layoutParams = batteryParams
        parent.addView(battery, batteryParams)
        val before = listOf(
            batteryParams.width,
            batteryParams.height,
            batteryParams.startToStart,
            batteryParams.startToEnd,
            batteryParams.endToStart,
            batteryParams.endToEnd,
            batteryParams.topToTop,
            batteryParams.bottomToBottom,
            batteryParams.leftMargin,
            batteryParams.topMargin,
            batteryParams.rightMargin,
            batteryParams.bottomMargin,
            batteryParams.horizontalBias,
            batteryParams.verticalBias
        )
        val block = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(BLOCK_WIDTH, BLOCK_HEIGHT)
        }

        val result = IosV3Inserter.insert(parent, battery, block)

        assertTrue("the block is still added: ${result.reason}", result.inserted)
        assertSame("the block stays in the row", parent, block.parent)
        assertSame("the battery keeps its exact params object", batteryParams, battery.layoutParams)
        assertEquals(
            "the battery params are unchanged after the insert",
            before,
            listOf(
                batteryParams.width,
                batteryParams.height,
                batteryParams.startToStart,
                batteryParams.startToEnd,
                batteryParams.endToStart,
                batteryParams.endToEnd,
                batteryParams.topToTop,
                batteryParams.bottomToBottom,
                batteryParams.leftMargin,
                batteryParams.topMargin,
                batteryParams.rightMargin,
                batteryParams.bottomMargin,
                batteryParams.horizontalBias,
                batteryParams.verticalBias
            )
        )
        assertFalse("the block must not share the battery params", block.layoutParams === batteryParams)
        val blockParams = block.layoutParams as ConstraintLayout.LayoutParams
        assertEquals(
            "the copied block params are end pinned",
            ConstraintLayout.LayoutParams.PARENT_ID,
            blockParams.endToEnd
        )
        assertEquals("the copied block is end biased", 1f, blockParams.horizontalBias, 0.001f)
        assertEquals("the end margin is copied", PARENT_END_MARGIN, blockParams.rightMargin)
    }

    /**
     * R31f fix 1 fail-soft: when the same-object params cannot be copied, the inserter returns null and
     * falls through to the parent's own end-aligned params; the battery is still untouched.
     */
    @Test
    fun uncopyableSameObjectParamsFallBackWithoutMutation() {
        val parent = SameParamsParent(context)
        val battery = batteryNode().apply { id = Ids.BATTERY }
        val batteryParams = NoCopyParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
            rightMargin = PARENT_END_MARGIN
        }
        battery.layoutParams = batteryParams
        parent.addView(battery, batteryParams)
        val block = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(BLOCK_WIDTH, BLOCK_HEIGHT)
        }

        val result = IosV3Inserter.insert(parent, battery, block)

        assertTrue("the block is still added: ${result.reason}", result.inserted)
        assertSame("the battery keeps its exact params object", batteryParams, battery.layoutParams)
        assertEquals("the width is untouched", BATTERY_WIDTH, batteryParams.width)
        assertEquals("the height is untouched", BATTERY_HEIGHT, batteryParams.height)
        assertEquals("the end margin is untouched", PARENT_END_MARGIN, batteryParams.rightMargin)
        val blockParams = block.layoutParams as FrameLayout.LayoutParams
        assertEquals(
            "the fallback still end-aligns the block",
            Gravity.END or Gravity.CENTER_VERTICAL,
            blockParams.gravity
        )
        assertEquals("the fallback copies the end margin", PARENT_END_MARGIN, blockParams.rightMargin)
    }

    /**
     * The honest pre-fix guard: a held battery stays nonzero in a real ConstraintLayout as soon as the
     * measure identity is removed. This is the exact phone failure (`phone-r31/m.txt:8175`) the fix
     * addresses, and it is why the cycles assert 0x0 in a real pass instead of trusting the params.
     */
    @Test
    fun withoutMeasureGateHeldConstraintBatteryStaysNonZero() {
        val shape = qsConstraintShape()
        val hold = IosV3BatteryHold()
        layoutPass(shape.parent)
        val originalWidth = shape.battery.width
        assertTrue("baseline battery must measure positive", originalWidth > 0)

        hold.hold(shape.battery)
        IosV3MeasureGate.clear()
        layoutPass(shape.parent)

        assertTrue(
            "without the measure gate the held ConstraintLayout battery keeps its stock width",
            shape.battery.width > 0
        )
        hold.releaseAll()
    }

    /**
     * R31c fix 1 honest pre-fix guard: report "fixed" and "match-constraint" nodes a nonzero frame as
     * soon as the identity predicate is gone. Both the measure and layout mirrors consult
     * [IosV3MeasureGate.shouldZero], so clearing the gate restores exactly the old behaviour —
     * `ConstraintLayout` lays out its solver size (1080 wide for `MATCH_CONSTRAINT`).
     */
    @Test
    fun withoutIdentityGateFixedAndMatchConstraintBatteriesStayNonZero() {
        for (sizing in listOf(BatterySizing.FIXED, BatterySizing.MATCH_CONSTRAINT)) {
            val shape = qsConstraintShape(sizing)
            val hold = IosV3BatteryHold()
            layoutPass(shape.parent)
            val originalWidth = shape.battery.width
            assertTrue("${sizing.label}: baseline battery must measure positive", originalWidth > 0)

            hold.hold(shape.battery)
            IosV3MeasureGate.clear()
            layoutPass(shape.parent)

            assertTrue(
                "${sizing.label}: without the identity predicate the held battery keeps a nonzero width",
                shape.battery.width > 0
            )
            hold.releaseAll()
        }
    }

    /**
     * R31b review: exercise the phone's real `reason=not_zero` failure, not only an injected child.
     *
     * The battery stays registered in [IosV3MeasureGate] but ignores the identity rule
     * ([ZeroAwareView.zeroWhenHeld] = false), so a real [ConstraintLayout] measures it at the stock
     * size. The proof must report `nodeZero == false` with zero visible descendants. The rollback is
     * queued out of the forced layout pass, the block stays attached until the main looper is idled,
     * and the teardown restores the original params/visibility.
     */
    @Test
    fun constraintHoldFailureUsesNonZeroNode() {
        val shape = qsConstraintShape()
        val parent = shape.parent
        val battery = shape.battery
        val hold = IosV3BatteryHold()
        val label = "${shape.name} nonzero-node"
        val lpWidth = battery.layoutParams.width
        val lpHeight = battery.layoutParams.height
        val shapeChildCount = parent.childCount

        val block = addBlock(parent, battery)
        checkedPass(label, "attach", parent)
        val originalWidth = battery.width
        val originalHeight = battery.height
        assertTrue("$label: baseline width positive", originalWidth > 0)
        assertTrue("$label: baseline height positive", originalHeight > 0)
        assertEquals("$label: one block in the row", 1, countBlocks(parent))

        // ---- hold proven at 0x0 (existing pattern) ---------------------------------------------
        hold.hold(battery)
        checkedPass(label, "hold", parent)
        assertTrue("$label: held node measures 0x0", battery.width == 0 && battery.height == 0)
        assertTrue("$label: hold proven", hold.proven(battery))
        assertTrue("$label: gate owns the held identity", IosV3MeasureGate.shouldZero(battery))

        // ---- the node stops honoring the gate while staying registered --------------------------
        battery.zeroWhenHeld = false
        assertTrue("$label: the gate still owns the identity", IosV3MeasureGate.shouldZero(battery))
        // The hold pass above consumed the layout request; request one more so the next pass is real.
        battery.requestLayout()
        var restoreError: Throwable? = null
        try {
            // The production traversal hook is absent in-process; the forced flag stands in for it so
            // the hold's own re-apply is queued rather than mutating inside this layout.
            IosV3LayoutPass.forceInPassForTest(true)
            layoutPass(parent)
        } catch (t: Throwable) {
            restoreError = t
        } finally {
            IosV3LayoutPass.forceInPassForTest(false)
        }
        if (restoreError != null) {
            throw AssertionError("$label phase=nonzero-restore layout/draw threw ${restoreError.javaClass.name}: ${restoreError.message}", restoreError)
        }
        assertEquals("$label: real ConstraintLayout restores the stock width", originalWidth, battery.width)
        assertEquals("$label: real ConstraintLayout restores the stock height", originalHeight, battery.height)
        assertFalse("$label: the node is nonzero, the phone not_zero failure", battery.width == 0 && battery.height == 0)

        // ---- prove the not_zero callback inside a forced pass -----------------------------------
        var calls = 0
        var nodeZero = true
        var visibleDescendants = -1
        hold.awaitProof(battery) { zero, visible ->
            calls++
            nodeZero = zero
            visibleDescendants = visible
            if (!(zero && visible == 0)) {
                IosV3LayoutPass.run("harness_rollback", "harness:${shape.name}") {
                    hold.releaseAll()
                    (block.parent as? ViewGroup)?.removeView(block)
                }
            }
        }
        assertEquals("$label: the waiter does not resolve before the forced layout", 0, calls)

        // A vendor layout request forces the real parent through measure/layout again; the node stays
        // at the stock size and the first real layout change is the proof point.
        battery.requestLayout()
        var failureError: Throwable? = null
        try {
            IosV3LayoutPass.forceInPassForTest(true)
            layoutPass(parent)
        } catch (t: Throwable) {
            failureError = t
        } finally {
            IosV3LayoutPass.forceInPassForTest(false)
        }
        if (failureError != null) {
            throw AssertionError("$label phase=not-zero-proof layout/draw threw ${failureError.javaClass.name}: ${failureError.message}", failureError)
        }

        assertEquals("$label: the not_zero proof fires once", 1, calls)
        assertFalse("$label: nodeZero is false for the frame-restored failure", nodeZero)
        assertEquals("$label: no injected visible descendant is needed", 0, visibleDescendants)
        assertSame("$label: rollback is deferred, block still attached", parent, block.parent)

        shadowOf(Looper.getMainLooper()).idle()
        assertNull("$label: the queued rollback removed the block", block.parent)
        assertEquals("$label: no block after rollback", 0, countBlocks(parent))
        assertEquals("$label: rollback released the hold", 0, hold.heldCount())
        assertFalse("$label: rollback unregistered the measure identity", IosV3MeasureGate.shouldZero(battery))

        // ---- teardown ---------------------------------------------------------------------------
        hold.releaseAll()
        checkedPass(label, "teardown", parent)
        assertEquals("$label: teardown restores width", originalWidth, battery.width)
        assertEquals("$label: teardown restores height", originalHeight, battery.height)
        assertEquals("$label: teardown restores visibility", View.VISIBLE, battery.visibility)
        assertEquals("$label: no block after teardown", 0, countBlocks(parent))
        assertEquals("$label: battery present once after teardown", 1, countIdentity(parent, battery))
        assertEquals("$label: parent child count consistent", shapeChildCount, parent.childCount)
        assertEquals("$label: layout params width untouched", lpWidth, battery.layoutParams.width)
        assertEquals("$label: layout params height untouched", lpHeight, battery.layoutParams.height)
        assertEquals("$label: hold empty after teardown", 0, hold.heldCount())
    }

    // ---- cycle ------------------------------------------------------------------------------------

    private fun runVariantParent(sizing: BatterySizing, cycles: Int) {
        for (cycle in 1..cycles) {
            val shape = qsConstraintShape(sizing)
            val label = "qs-${sizing.label} cycle $cycle"
            try {
                runVariantCycle(label, shape)
            } catch (t: AssertionError) {
                throw t
            } catch (t: Throwable) {
                throw AssertionError("$label threw ${t.javaClass.name}: ${t.message}", t)
            } finally {
                IosV3LayoutPass.forceInPassForTest(false)
            }
        }
    }

    /**
     * The sizing-mode cycle is deliberately narrow: attach -> hold -> real measure/layout/draw ->
     * assert 0x0 and proven -> remove the block and release -> assert the original measured size and
     * visibility return. The forced-failure and re-attach paths are covered by the four-parent cycles.
     */
    private fun runVariantCycle(label: String, shape: Shape) {
        val parent = shape.parent
        val battery = shape.battery
        val hold = IosV3BatteryHold()
        val block = addBlock(parent, battery)

        checkedPass(label, "attach", parent)
        val originalWidth = battery.width
        val originalHeight = battery.height
        assertTrue("$label: baseline width positive", originalWidth > 0)
        assertTrue("$label: baseline height positive", originalHeight > 0)

        hold.hold(battery)
        checkedPass(label, "hold", parent)
        assertTrue("$label: held node measures 0x0", battery.width == 0 && battery.height == 0)
        assertTrue("$label: hold proven", hold.proven(battery))

        hold.releaseAll()
        parent.removeView(block)
        checkedPass(label, "teardown", parent)
        assertEquals("$label: teardown restores original width", originalWidth, battery.width)
        assertEquals("$label: teardown restores original height", originalHeight, battery.height)
        assertEquals("$label: teardown restores visibility", View.VISIBLE, battery.visibility)
        assertEquals("$label: hold empty after teardown", 0, hold.heldCount())
    }

    private fun assertQsRootRowKeepsBlockWidth(sizing: BatterySizing, endMargin: Int = 0) {
        val label = "qs-root-${sizing.label}-margin$endMargin"
        val shape = qsConstraintShape(sizing, Ids.QUICK_QS_STATUS_ICONS, endMargin)
        val row = shape.parent
        val battery = shape.battery
        val hold = IosV3BatteryHold()

        // A stock baseline first, with a fixed right edge (the real header anchors the row's end).
        // The battery is end-aligned, so the stock cluster end is the row end minus its end margin
        // even when the MATCH_CONSTRAINT stock width measures 0 in this wrap harness.
        rightAnchoredWrapPass(row)
        val rowWidthBefore = row.width
        val stockBatteryEnd = endEdge(row) - endMargin

        hold.hold(battery)
        val block = productionBlock()
        val inserted = IosV3Inserter.insert(row, battery, block)
        assertTrue(
            "$label: the production inserter must place the block: ${inserted.reason}",
            inserted.inserted
        )

        rightAnchoredWrapPass(row)
        val check = IosV3RowProof.check(row, block, rowWidthBefore, stockBatteryEnd)
        val proof = check.line(IosV3Surface.QS)
        assertTrue("$label: block must stay inside the row: $proof", check.inside)
        assertTrue(
            "$label: rowWidthAfter=${check.rowWidthAfter} must be blockWidth+endMargin=" +
                "${check.blockWidth + endMargin}: $proof",
            abs(check.rowWidthAfter - (check.blockWidth + endMargin)) <= 5
        )
        assertTrue(
            "$label: the block must end at the stock battery end: $proof",
            check.endEdgeDelta in 0..2
        )
        assertTrue("$label: the block must have a real measured width: $proof", check.blockWidth > 0)
        assertTrue("$label: proof must say inside=yes: $proof", proof.contains("inside=yes"))
        assertTrue("$label: proof must name the end delta: $proof", proof.contains("endEdgeDelta="))

        hold.releaseAll()
    }

    /**
     * R31f fix 1: a row that wraps its children and sits at the end of its parent. The stock battery is
     * end-aligned with [PARENT_END_MARGIN]; after the production insert and hold the block must end at
     * the same stock cluster end and the row must be `blockWidth + endMargin` wide.
     */
    private fun assertParentRowEndAligned(
        label: String,
        build: (FrameLayout) -> Pair<ViewGroup, ZeroAwareView>
    ) {
        val root = FrameLayout(context)
        val (row, battery) = build(root)
        val hold = IosV3BatteryHold()
        try {
            layoutPass(root)
            val rowWidthBefore = row.width
            val stockBatteryEnd = endEdge(battery)
            assertTrue("$label: baseline battery must measure positive", battery.width > 0)

            hold.hold(battery)
            val block = productionBlock()
            val inserted = IosV3Inserter.insert(row, battery, block)
            assertTrue(
                "$label: the production inserter must place the block: ${inserted.reason}",
                inserted.inserted
            )
            assertSame("$label: the block stays in the row", row, block.parent)

            layoutPass(root)
            val check = IosV3RowProof.check(row, block, rowWidthBefore, stockBatteryEnd)
            val proof = check.line(IosV3Surface.HOME)
            println(
                "R31f $label: rowWidthBefore=$rowWidthBefore rowWidthAfter=${check.rowWidthAfter} " +
                    "blockWidth=${check.blockWidth} stockEnd=$stockBatteryEnd " +
                    "blockEnd=${IosV3RowProof.endInWindow(block)} endEdgeDelta=${check.endEdgeDelta}"
            )
            assertTrue("$label: the held battery is 0x0: $proof", battery.width == 0)
            assertTrue("$label: the block must be measured: $proof", check.measured)
            assertTrue("$label: the block must stay inside the row: $proof", check.inside)
            assertTrue(
                "$label: block must end at the stock battery end ${stockBatteryEnd}px: $proof",
                check.endEdgeDelta in 0..2
            )
            // A horizontal LinearLayout stacks the block after the held battery, and the battery's own
            // end margin is never mutated, so the wrapped row keeps that extra margin.
            val retainedMargin = if (row is LinearLayout) PARENT_END_MARGIN else 0
            val expectedRowWidth = check.blockWidth + PARENT_END_MARGIN + retainedMargin
            assertTrue(
                "$label: rowWidthAfter=${check.rowWidthAfter} must be blockWidth+endMargin=" +
                    "$expectedRowWidth: $proof",
                abs(check.rowWidthAfter - expectedRowWidth) <= 5
            )
        } finally {
            hold.releaseAll()
        }
    }

    /**
     * R31f: the row's end padding is part of the stock battery end. A row with `paddingEnd=11` and a
     * 0/24 px battery end margin must place the block on that same stock end (delta 0), on every
     * supported parent shape and on the full-width LinearLayout translation path.
     */
    @Test
    fun paddedRowEndMatchesStockForBatteryMargins() {
        for (margin in listOf(0, PARENT_END_MARGIN)) {
            assertPaddedRowEndAligned("home-frame", margin, fullWidth = false) { root, m ->
                val row = FrameLayout(context).apply {
                    id = Ids.HOME_ROW
                    setPadding(0, 0, PADDING_END, 0)
                }
                val battery = batteryNode().apply { id = Ids.BATTERY }
                row.addView(
                    battery,
                    FrameLayout.LayoutParams(
                        BATTERY_WIDTH,
                        BATTERY_HEIGHT,
                        Gravity.END or Gravity.CENTER_VERTICAL
                    ).apply { rightMargin = m }
                )
                root.addView(
                    row,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        BATTERY_HEIGHT,
                        Gravity.END or Gravity.CENTER_VERTICAL
                    )
                )
                row to battery
            }
            assertPaddedRowEndAligned("home-relative", margin, fullWidth = false) { root, m ->
                val row = RelativeLayout(context).apply {
                    id = Ids.HOME_ROW
                    setPadding(0, 0, PADDING_END, 0)
                }
                val battery = batteryNode().apply { id = Ids.BATTERY }
                row.addView(
                    battery,
                    RelativeLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                        addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                        addRule(RelativeLayout.CENTER_VERTICAL)
                        rightMargin = m
                    }
                )
                root.addView(
                    row,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        BATTERY_HEIGHT,
                        Gravity.END or Gravity.CENTER_VERTICAL
                    )
                )
                row to battery
            }
            assertPaddedRowEndAligned("keyguard-linear", margin, fullWidth = false) { root, m ->
                val row = LinearLayout(context).apply {
                    id = Ids.SYSTEM_ICONS
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, PADDING_END, 0)
                }
                val battery = batteryNode().apply { id = Ids.BATTERY }
                row.addView(
                    battery,
                    LinearLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                        rightMargin = m
                    }
                )
                root.addView(
                    row,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        BATTERY_HEIGHT,
                        Gravity.END or Gravity.CENTER_VERTICAL
                    )
                )
                row to battery
            }
            assertPaddedRowEndAligned("qs-constraint", margin, fullWidth = false) { root, m ->
                val row = ConstraintLayout(context).apply {
                    id = Ids.QS_ROW
                    setPadding(0, 0, PADDING_END, 0)
                }
                val battery = batteryNode().apply { id = Ids.BATTERY_REMAINING_ICON }
                row.addView(
                    battery,
                    ConstraintLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                        endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                        topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                        bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                        rightMargin = m
                    }
                )
                root.addView(
                    row,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        BATTERY_HEIGHT,
                        Gravity.END or Gravity.CENTER_VERTICAL
                    )
                )
                row to battery
            }
            assertPaddedRowEndAligned("full-width-linear", margin, fullWidth = true) { root, m ->
                val row = LinearLayout(context).apply {
                    id = Ids.SYSTEM_ICONS
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, PADDING_END, 0)
                }
                val battery = batteryNode().apply { id = Ids.BATTERY }
                row.addView(
                    battery,
                    LinearLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                        rightMargin = m
                    }
                )
                root.addView(
                    row,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        BATTERY_HEIGHT
                    )
                )
                row to battery
            }
        }
    }

    private fun assertPaddedRowEndAligned(
        label: String,
        batteryMargin: Int,
        fullWidth: Boolean,
        build: (FrameLayout, Int) -> Pair<ViewGroup, ZeroAwareView>
    ) {
        val root = FrameLayout(context)
        val (row, battery) = build(root, batteryMargin)
        val hold = IosV3BatteryHold()
        try {
            layoutPass(root)
            val rowWidthBefore = row.width
            // A full-width row leaves the battery at its start (Gravity.END is ignored), so its
            // intended end is the row end minus padding and margin; a wrap row's battery is real.
            val stockBatteryEnd = if (fullWidth) {
                endEdge(row) - PADDING_END - batteryMargin
            } else {
                endEdge(battery)
            }
            hold.hold(battery)
            val block = productionBlock()
            val inserted = IosV3Inserter.insert(row, battery, block)
            assertTrue(
                "$label margin=$batteryMargin: the production inserter must place the block: " +
                    inserted.reason,
                inserted.inserted
            )
            assertSame("$label margin=$batteryMargin: the block stays in the row", row, block.parent)
            layoutPass(root)
            if (row is LinearLayout && row.orientation == LinearLayout.HORIZONTAL) {
                assertTrue(
                    "$label margin=$batteryMargin: a horizontal LinearLayout must be end-translated",
                    IosV3RowEndAlignment.apply(row, block) != null
                )
            }
            val check = IosV3RowProof.check(row, block, rowWidthBefore, stockBatteryEnd)
            val proof = check.line(IosV3Surface.HOME)
            println(
                "R31f padded $label margin=$batteryMargin: rowWidthBefore=$rowWidthBefore " +
                    "rowWidthAfter=${check.rowWidthAfter} blockWidth=${check.blockWidth} " +
                    "stockEnd=$stockBatteryEnd blockEnd=${IosV3RowProof.endInWindow(block)} " +
                    "endEdgeDelta=${check.endEdgeDelta}"
            )
            assertTrue("$label margin=$batteryMargin: the block must be measured: $proof", check.measured)
            assertTrue("$label margin=$batteryMargin: the block must stay inside: $proof", check.inside)
            assertEquals(
                "$label margin=$batteryMargin: the block end must be the stock battery end: $proof",
                0,
                check.endEdgeDelta
            )
        } finally {
            hold.releaseAll()
        }
    }

    private fun runParent(name: String, cycles: Int, build: () -> Shape) {
        for (cycle in 1..cycles) {
            val shape = build()
            try {
                runCycle(cycle, shape)
            } catch (t: AssertionError) {
                throw t
            } catch (t: Throwable) {
                throw AssertionError("$name cycle $cycle threw ${t.javaClass.name}: ${t.message}", t)
            } finally {
                IosV3LayoutPass.forceInPassForTest(false)
            }
        }
    }

    private fun runCycle(cycle: Int, shape: Shape) {
        val label = "${shape.name} cycle $cycle"
        val parent = shape.parent
        val battery = shape.battery
        val sibling = shape.sibling
        val shapeChildCount = parent.childCount
        val lpWidth = battery.layoutParams.width
        val lpHeight = battery.layoutParams.height

        val hold = IosV3BatteryHold()
        val block = addBlock(parent, battery)

        checkedPass(label, "attach", parent)
        val originalWidth = battery.width
        val originalHeight = battery.height
        assertTrue("$label: baseline battery width positive", originalWidth > 0)
        assertTrue("$label: baseline battery height positive", originalHeight > 0)
        assertEquals("$label: one block in the row", 1, countBlocks(parent))
        assertEquals("$label: battery present exactly once", 1, countIdentity(parent, battery))
        assertTrue("$label: sibling still attached", parent.indexOfChild(sibling) >= 0)

        // ---- attach -> hold proven -------------------------------------------------------------
        hold.hold(battery)
        checkedPass(label, "hold", parent)

        assertTrue("$label: held node measures 0x0", battery.width == 0 && battery.height == 0)
        assertTrue("$label: hold proves the node", hold.proven(battery))
        assertEquals("$label: exactly one block after hold", 1, countBlocks(parent))
        assertTrue("$label: block count never exceeds one", countBlocks(parent) <= 1)
        assertEquals("$label: gate owns the held node", true, IosV3MeasureGate.shouldZero(battery))

        // ---- forced hold failure ---------------------------------------------------------------
        // Simulate a vendor restoring the node frame after the hold; no LayoutParams are written. The
        // identity stays registered in the gate, but `zeroWhenHeld = false` is the honesty switch that
        // makes both the measure and layout mirrors ignore it (the phone's `reason=not_zero`). The
        // nonzero frame also keeps awaitProof's early proven probe from adopting the late child before
        // the real layout, so the failure has to be detected inside the pass.
        battery.zeroWhenHeld = false
        battery.layout(0, 0, originalWidth, originalHeight)
        assertEquals("$label: forced restore makes the node nonzero", originalWidth, battery.width)

        val late = View(context).apply { layoutParams = FrameLayout.LayoutParams(10, 10) }
        battery.addView(late)
        late.measure(exactly(10), exactly(10))
        late.layout(0, 0, 10, 10)
        late.visibility = View.VISIBLE
        val batteryChildCountAfterFailure = battery.childCount

        var proofCalls = 0
        var sawNotProven = false
        hold.awaitProof(battery) { nodeZero, visibleDescendants ->
            proofCalls++
            if (!(nodeZero && visibleDescendants == 0)) {
                sawNotProven = true
                IosV3LayoutPass.run("harness_rollback", "harness:${shape.name}") {
                    hold.releaseAll()
                    (block.parent as? ViewGroup)?.removeView(block)
                }
            }
        }
        assertEquals("$label: the forced failure must not resolve before layout", 0, proofCalls)

        var failureError: Throwable? = null
        try {
            IosV3LayoutPass.forceInPassForTest(true)
            layoutPass(parent)
        } catch (t: Throwable) {
            failureError = t
        } finally {
            IosV3LayoutPass.forceInPassForTest(false)
        }
        if (failureError != null) {
            throw AssertionError(
                "$label phase=forced-failure layout/draw threw " +
                    "${failureError.javaClass.name}: ${failureError.message}",
                failureError
            )
        }

        assertEquals("$label: the proof runs exactly once in the real layout", 1, proofCalls)
        assertTrue("$label: the forced failure is reported not proven", sawNotProven)
        assertSame(
            "$label: rollback is deferred, so the block is still attached after layout",
            parent,
            block.parent
        )

        shadowOf(Looper.getMainLooper()).idle()
        assertNull("$label: the queued rollback removed the block", block.parent)
        assertEquals("$label: no block after rollback", 0, countBlocks(parent))
        assertEquals("$label: rollback released the hold", 0, hold.heldCount())
        assertFalse("$label: rollback unregistered the measure identity", IosV3MeasureGate.shouldZero(battery))

        // ---- re-attach -------------------------------------------------------------------------
        // Restore the gate-honouring switch for the fresh hold: the forced failure deliberately turned
        // it off to model a vendor that keeps the node at its stock frame.
        battery.zeroWhenHeld = true
        val freshBlock = addBlock(parent, battery)
        hold.hold(battery)
        checkedPass(label, "re-attach", parent)

        assertTrue("$label: re-attached node is 0x0 again", battery.width == 0 && battery.height == 0)
        assertTrue("$label: re-attached hold is proven", hold.proven(battery))
        assertEquals("$label: one block after re-attach", 1, countBlocks(parent))
        assertTrue("$label: block count after re-attach is at most one", countBlocks(parent) <= 1)
        assertEquals("$label: battery is still present once", 1, countIdentity(parent, battery))

        // ---- teardown --------------------------------------------------------------------------
        hold.releaseAll()
        parent.removeView(freshBlock)
        checkedPass(label, "teardown", parent)

        assertEquals("$label: teardown restores the original width", originalWidth, battery.width)
        assertEquals("$label: teardown restores the original height", originalHeight, battery.height)
        assertEquals("$label: teardown restores visibility", View.VISIBLE, battery.visibility)
        assertFalse("$label: teardown unregisters the measure identity", IosV3MeasureGate.shouldZero(battery))
        assertEquals("$label: no block after teardown", 0, countBlocks(parent))
        assertEquals("$label: battery present exactly once after teardown", 1, countIdentity(parent, battery))
        assertTrue("$label: sibling survives teardown", parent.indexOfChild(sibling) >= 0)
        assertEquals("$label: parent child count is consistent", shapeChildCount, parent.childCount)
        assertEquals("$label: battery subtree child count is consistent", batteryChildCountAfterFailure, battery.childCount)
        assertEquals("$label: layout params width untouched", lpWidth, battery.layoutParams.width)
        assertEquals("$label: layout params height untouched", lpHeight, battery.layoutParams.height)
        assertEquals("$label: hold is empty after teardown", 0, hold.heldCount())
    }

    // ---- real parent shapes -----------------------------------------------------------------------

    private fun qsConstraintShape(
        sizing: BatterySizing = BatterySizing.FIXED,
        rowId: Int = Ids.QS_ROW,
        endMargin: Int = 0
    ): Shape {
        val parent = ConstraintLayout(context).apply { id = rowId }
        // The QS battery node keeps the real `batteryRemainingIcon` id. It is a ZeroAwareView (a
        // ViewGroup stand-in, not literally a TextView) so the forced-failure child can live in the
        // battery subtree; it is constrained and end-aligned exactly like the real QS row.
        val battery = batteryNode().apply { id = Ids.BATTERY_REMAINING_ICON }
        val statusIcons = TextView(context).apply {
            id = Ids.STATUS_ICONS
            text = "icons"
        }
        val batteryLp = qsBatteryLayoutParams(sizing, endMargin)
        val iconsLp = ConstraintLayout.LayoutParams(SIBLING_WIDTH, BATTERY_HEIGHT).apply {
            endToStart = battery.id
            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
        }
        parent.addView(battery, batteryLp)
        parent.addView(statusIcons, iconsLp)
        return Shape(ShapeFactory.NAME_QS, parent, battery, statusIcons)
    }

    /**
     * The three real OOS `batteryRemainingIcon` sizing modes:
     * - fixed dp (the phone's measured 86x56 box),
     * - `MATCH_CONSTRAINT` (width/height 0 + start/end/top/bottom to the parent: the mode that made the
     *   measure hook look zero while `ConstraintLayout.onLayout` restored the solver size),
     * - `WRAP_CONTENT`.
     */
    private fun qsBatteryLayoutParams(
        sizing: BatterySizing,
        endMargin: Int = 0
    ): ConstraintLayout.LayoutParams =
        when (sizing) {
            BatterySizing.FIXED -> ConstraintLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT)
            BatterySizing.MATCH_CONSTRAINT -> ConstraintLayout.LayoutParams(0, 0).apply {
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            }
            BatterySizing.WRAP_CONTENT -> ConstraintLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }.apply {
            if (sizing != BatterySizing.MATCH_CONSTRAINT) {
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            }
            rightMargin = endMargin
        }

    private fun keyguardLinearShape(): Shape {
        val parent = LinearLayout(context).apply {
            id = Ids.SYSTEM_ICONS
            orientation = LinearLayout.HORIZONTAL
        }
        val battery = batteryNode().apply { id = Ids.BATTERY }
        val wifi = wifiSibling()
        parent.addView(battery, LinearLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT))
        parent.addView(wifi, LinearLayout.LayoutParams(SIBLING_WIDTH, BATTERY_HEIGHT))
        return Shape(ShapeFactory.NAME_KEYGUARD, parent, battery, wifi)
    }

    private fun homeFrameShape(): Shape {
        val parent = FrameLayout(context).apply { id = Ids.HOME_ROW }
        val battery = batteryNode().apply { id = Ids.BATTERY }
        val wifi = wifiSibling()
        parent.addView(
            battery,
            FrameLayout.LayoutParams(
                BATTERY_WIDTH,
                BATTERY_HEIGHT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        )
        parent.addView(
            wifi,
            FrameLayout.LayoutParams(
                SIBLING_WIDTH,
                BATTERY_HEIGHT,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
        )
        return Shape(ShapeFactory.NAME_HOME_FRAME, parent, battery, wifi)
    }

    private fun homeRelativeShape(): Shape {
        val parent = RelativeLayout(context).apply { id = Ids.HOME_ROW }
        val battery = batteryNode().apply { id = Ids.BATTERY }
        val wifi = wifiSibling()
        val batteryLp = RelativeLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
            addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
            addRule(RelativeLayout.CENTER_VERTICAL)
        }
        val wifiLp = RelativeLayout.LayoutParams(SIBLING_WIDTH, BATTERY_HEIGHT).apply {
            addRule(RelativeLayout.LEFT_OF, battery.id)
            addRule(RelativeLayout.CENTER_VERTICAL)
        }
        parent.addView(battery, batteryLp)
        parent.addView(wifi, wifiLp)
        return Shape(ShapeFactory.NAME_HOME_RELATIVE, parent, battery, wifi)
    }

    private fun batteryNode(): ZeroAwareView = ZeroAwareView(context).apply {
        addView(
            View(context).apply {
                id = Ids.BATTERY_ICON
                layoutParams = FrameLayout.LayoutParams(40, 40)
            }
        )
    }

    private fun wifiSibling(): TextView = TextView(context).apply {
        id = Ids.WIFI
        text = "wifi"
    }

    // ---- layout pass helpers ----------------------------------------------------------------------

    private fun checkedPass(label: String, phase: String, root: View) {
        try {
            layoutPass(root)
        } catch (t: Throwable) {
            throw AssertionError("$label phase=$phase layout/draw threw ${t.javaClass.name}: ${t.message}", t)
        }
    }

    private fun layoutPass(root: View) {
        root.measure(exactly(ROW_WIDTH), exactly(ROW_HEIGHT))
        root.layout(0, 0, ROW_WIDTH, ROW_HEIGHT)
        val bitmap = Bitmap.createBitmap(ROW_WIDTH, ROW_HEIGHT, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Measures the row itself as a `wrap_content` header, then lays it out at its own measured size.
     * That is the production `quick_qs_status_icons` contract: its width is its children, not a fixed
     * 1080 px window.
     */
    private fun wrapLayoutPass(row: View) {
        row.measure(
            View.MeasureSpec.makeMeasureSpec(ROW_WIDTH, View.MeasureSpec.AT_MOST),
            exactly(ROW_HEIGHT)
        )
        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
        val width = row.measuredWidth
        val height = row.measuredHeight
        if (width > 0 && height > 0) {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                row.draw(Canvas(bitmap))
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * R31f: a `wrap_content` header row whose **right** edge is fixed at [ROW_WIDTH], like the real
     * `quick_qs_status_icons` inside the header. The row width may follow the block, but its end edge
     * does not move, so the stock battery end and the block end are directly comparable.
     */
    private fun rightAnchoredWrapPass(row: View) {
        row.measure(
            View.MeasureSpec.makeMeasureSpec(ROW_WIDTH, View.MeasureSpec.AT_MOST),
            exactly(ROW_HEIGHT)
        )
        val width = row.measuredWidth
        val height = row.measuredHeight
        val left = (ROW_WIDTH - width).coerceAtLeast(0)
        row.layout(left, 0, left + width, height)
        if (width > 0 && height > 0) {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                row.draw(Canvas(bitmap))
            } finally {
                bitmap.recycle()
            }
        }
    }

    /** The view's end edge in window coordinates (the in-process parent-chain fallback). */
    private fun endEdge(view: View): Int {
        var x = 0
        var node: View? = view
        while (node != null) {
            x += node.left
            node = node.parent as? View
        }
        return x + view.width
    }

    /** The production measured block size; the inserter is the same production primitive the engine uses. */
    private fun productionBlock(): View = View(context).apply {
        layoutParams = ViewGroup.LayoutParams(BLOCK_WIDTH, BLOCK_HEIGHT)
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun addBlock(parent: ViewGroup, battery: View): View {
        val block = View(context).apply { tag = BLOCK_TAG }
        val index = parent.indexOfChild(battery)
        // A fixed 1x1 (never 0) block: `0` means MATCH_CONSTRAINT in a ConstraintLayout and would make
        // the block a second layout participant instead of a passive row marker.
        // Pass the plain params; ViewGroup.addView converts them through the parent's
        // generateLayoutParams (protected, so it cannot be called from here).
        parent.addView(block, index + 1, ViewGroup.LayoutParams(1, 1))
        return block
    }

    private fun countBlocks(parent: ViewGroup): Int {
        var count = 0
        for (index in 0 until parent.childCount) {
            val child = parent.getChildAt(index)
            if (child.tag == BLOCK_TAG) count++
        }
        return count
    }

    private fun countIdentity(parent: ViewGroup, target: View): Int {
        var count = 0
        for (index in 0 until parent.childCount) {
            if (parent.getChildAt(index) === target) count++
        }
        return count
    }

    /** R31g host stand-in: the same measure/layout policy the production hooks apply. */
    private class HostBatteryView(context: Context) : View(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val size = IosV3HostGate.measureSize(this)
            if (size != null) setMeasuredDimension(size[0], size[1])
            else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        override fun layout(left: Int, top: Int, right: Int, bottom: Int) {
            val edges = IosV3HostGate.rewriteLayout(this, left, top, right, bottom)
            if (edges != null) super.layout(edges[0], edges[1], edges[2], edges[3])
            else super.layout(left, top, right, bottom)
        }
    }

    private class EngineGateway : IosV3Gateway {
        var raw = IosV3Raw(
            battery = IosBatteryReading(80, plugged = false, status = 3),
            powerSave = false,
            airplane = false,
            sims = emptyList(),
            wifi = null,
            displayOverride = 0,
            dataNetworkType = 0,
            nrConnected = false,
            dataEnabled = true,
            tint = 0xFF000000.toInt()
        )
        var callback: (() -> Unit)? = null
        override fun start(onChange: () -> Unit) {
            callback = onChange
            onChange()
        }
        override fun stop() { callback = null }
        override fun read(): IosV3Raw = raw
    }

    private fun enterIosForEngine() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        ModeKeyController.enter(Mode.IOS)
    }

    /**
     * R31g engine-level family shape: the stock battery inside a real [ConstraintLayout] is the host.
     * No inserted block, the row keeps its child count, the host measures the block size, its end edge
     * stays the stock end and fifty real layout passes leave the row width identical.
     */
    @Test
    fun `engine hosts a ConstraintLayout battery without inserting a block`() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        val parent = ConstraintLayout(context)
        val battery = HostBatteryView(context).apply {
            layoutParams = ConstraintLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            }
        }
        parent.addView(battery)
        parent.measure(exactly(500), exactly(82))
        parent.layout(0, 0, 500, 82)
        val stockEnd = endEdge(battery)
        val childrenBefore = parent.childCount

        val engine = IosV3Engine(
            context = context,
            systemUiPackage = "com.android.systemui",
            surface = IosV3Surface.HOME,
            gatewayFactory = { EngineGateway() },
            surfaceProver = { true },
            stockHeightProvider = { 44 },
            familyProvider = { "aosp" },
            capabilityGate = { true }
        )
        engine.stateExecutor = java.util.concurrent.Executor { it.run() }
        try {
            enterIosForEngine()
            assertTrue(engine.start())
            assertEquals(
                AttachResult.Attached,
                engine.attach(IosV3Surface.HOME, parent, battery)
            )
            val spec = IosV3HostGate.spec(battery) ?: throw AssertionError("battery must be the host")
            assertEquals("no inserted block", childrenBefore, parent.childCount)
            assertEquals(0, countRealBlocks(parent))

            repeat(CYCLES) { pass ->
                parent.measure(exactly(500), exactly(82))
                parent.layout(0, 0, 500, 82)
                assertEquals("pass $pass host width", spec.width, battery.measuredWidth)
                assertEquals("pass $pass host height", spec.height, battery.measuredHeight)
                assertEquals("pass $pass stock end", stockEnd, endEdge(battery))
                assertEquals("pass $pass row width", 500, parent.width)
                assertEquals("pass $pass child count", childrenBefore, parent.childCount)
            }
        } finally {
            engine.stop()
        }
        assertFalse("detach unregisters the host", IosV3HostGate.isHost(battery))
    }

    private fun countRealBlocks(view: View): Int {
        var count = if (view is IosBlockView) 1 else 0
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) count += countRealBlocks(view.getChildAt(index))
        }
        return count
    }

    private object ShapeFactory {
        const val NAME_QS = "qs-constraint"
        const val NAME_KEYGUARD = "keyguard-linear"
        const val NAME_HOME_FRAME = "home-frame"
        const val NAME_HOME_RELATIVE = "home-relative"
    }

    /** Test-only resource-entry ids; the real rows are matched by id, never by name/string. */
    private object Ids {
        const val QS_ROW = 0x7f0b0001
        const val BATTERY_REMAINING_ICON = 0x7f0b0002
        const val STATUS_ICONS = 0x7f0b0003
        const val SYSTEM_ICONS = 0x7f0b0004
        const val HOME_ROW = 0x7f0b0005
        const val BATTERY = 0x7f0b0006
        const val BATTERY_ICON = 0x7f0b0007
        const val WIFI = 0x7f0b0008
        const val QUICK_QS_STATUS_ICONS = 0x7f0b0009
    }

    private companion object {
        const val CYCLES = 50
        const val ROW_WIDTH = 1080
        const val ROW_HEIGHT = 200
        const val BATTERY_WIDTH = 86
        const val BATTERY_HEIGHT = 56
        const val BLOCK_WIDTH = 230
        const val BLOCK_HEIGHT = 56
        const val SIBLING_WIDTH = 40
        const val PARENT_END_MARGIN = 24
        const val PADDING_END = 11
        const val BLOCK_TAG = "ios_v3_real_layout_block"
    }
}
