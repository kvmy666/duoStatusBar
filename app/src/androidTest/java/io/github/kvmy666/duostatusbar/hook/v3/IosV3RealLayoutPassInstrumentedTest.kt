package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.constraintlayout.motion.widget.MotionLayout
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.jvm.functions.Function0
import kotlin.jvm.functions.Function2
import kotlin.math.abs

/**
 * R31b fix 3: the same real layout-pass harness as IosV3RealLayoutPassTest, executed on the emulator.
 *
 * The v3 classes are Kotlin `internal`, so this separate compilation module reaches them by reflection.
 * The harness itself is identical: real [ConstraintLayout], [LinearLayout], [FrameLayout] and
 * [RelativeLayout] parents; a full measure/layout/draw pass for attach, hold, forced failure, rollback,
 * re-attach and teardown, 50 cycles per parent. Views are built and passed on the main thread; the
 * deferred rollback is drained with `waitForIdleSync`.
 *
 * Honesty boundary: the production Xposed `View.measure` and `View.layout` hooks are not installed by
 * this test. The local [ZeroAwareView] consults the exact same identity predicate through
 * [V3.shouldZero] in **both** `onMeasure` and `layout`, so the real parent forces the held node to 0x0
 * at both phases. The hooks' install and effect must additionally be confirmed in the emulator module
 * log (`v3 attach: verdict=ok`); this test proves the parent layout behaviour and the identity policy
 * that the hooks delegate to.
 */
@RunWith(AndroidJUnit4::class)
class IosV3RealLayoutPassInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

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
     * Production-identical identity rule: a view registered on the measure and layout gates measures
     * 0x0 and lays out `(l, t, l, t)`. It is a [FrameLayout] so the forced-failure cycle can attach a
     * VISIBLE positive-area child.
     *
     * [zeroWhenHeld] is the honesty switch used by `constraintHoldFailureUsesNonZeroNode` and the
     * forced-failure cycle: the battery stays registered in the measure gate while deliberately
     * ignoring it, which is the phone's `reason=not_zero` failure (the node frame restored nonzero, no
     * injected descendant required).
     */
    private class ZeroAwareView(context: Context) : FrameLayout(context) {
        var zeroWhenHeld: Boolean = true

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (zeroWhenHeld && V3.shouldZero(this)) {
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
            if (zeroWhenHeld && V3.shouldZero(this)) {
                setLeft(l)
                setTop(t)
                setRight(l)
                setBottom(t)
            }
        }
    }

    @Before
    fun setUp() {
        V3.resetForTest()
    }

    @After
    fun tearDown() {
        V3.resetForTest()
    }

    @Test
    fun qsConstraintParentSurvivesFiftyCycles() {
        runParent(NAME_QS, CYCLES) { qsConstraintShape() }
    }

    @Test
    fun keyguardLinearParentSurvivesFiftyCycles() {
        runParent(NAME_KEYGUARD, CYCLES) { keyguardLinearShape() }
    }

    @Test
    fun homeFrameParentSurvivesFiftyCycles() {
        runParent(NAME_HOME_FRAME, CYCLES) { homeFrameShape() }
    }

    @Test
    fun homeRelativeParentSurvivesFiftyCycles() {
        runParent(NAME_HOME_RELATIVE, CYCLES) { homeRelativeShape() }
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
     * held battery. The same `wrap_content` row measurement as the Robolectric harness is used, so the
     * OOS slide target cannot collapse to the held battery's 0x0.
     */
    @Test
    fun qsRootRowWidthMatchesBlockWidthFixed() {
        assertQsRootRowKeepsBlockWidth(BatterySizing.FIXED)
    }

    @Test
    fun qsRootRowWidthMatchesBlockWidthMatchConstraint() {
        assertQsRootRowKeepsBlockWidth(BatterySizing.MATCH_CONSTRAINT)
    }

    /** R31f: a nonzero stock end margin must be copied, so the block end stays the stock battery end. */
    @Test
    fun qsRootRowEndMatchesStockWithEndMargin() {
        assertQsRootRowKeepsBlockWidth(BatterySizing.FIXED, endMargin = 24)
    }

    /**
     * R31f fix 1: non-constraint rows get their own end-aligned params (FrameLayout, RelativeLayout,
     * LinearLayout). The row wraps at the end of a 1080 px parent; after the production insert and hold
     * the block must end at the stock battery end and the row must be `blockWidth + endMargin` wide.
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
     * R31f fix 2: a full-width horizontal `LinearLayout` ignores the block's `Gravity.END`. After the
     * block is laid out at the left, the production end-alignment hook translates its visual end to the
     * row end minus the copied end margin.
     */
    @Test
    fun fullWidthLinearRowMovesBlockToRowEndWithEndMargin() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            var hold: Any? = null
            try {
                V3.resetForTest()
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
                layoutPass(root)
                val rowWidth = row.width
                assertEquals("the row is full width", ROW_WIDTH, rowWidth)
                val stockBatteryEnd = rowWidth - PARENT_END_MARGIN

                val currentHold = V3.newHold()
                hold = currentHold
                V3.hold(currentHold, battery)
                val block = productionBlock()
                assertTrue("the production insert succeeds", V3.insert(row, battery, block))
                layoutPass(root)
                V3.alignEnd(row, block)

                // The views are not attached to a window, so `getLocationInWindow` would return 0.
                // Compute the visual end in row coordinates: the production alignment writes only
                // `translationX`, so the block's end is left + translation + width.
                val visualEnd = block.left + block.translationX + block.width
                assertEquals(
                    "the block's visual end must be the row end minus the end margin",
                    (rowWidth - PARENT_END_MARGIN).toFloat(),
                    visualEnd,
                    0f
                )
                assertTrue(
                    "rowWidth=$rowWidth blockWidth=${block.width} blockLeft=${block.left} " +
                        "translationX=${block.translationX} visualEnd=$visualEnd " +
                        "stockEnd=$stockBatteryEnd",
                    abs(visualEnd - stockBatteryEnd) <= 2
                )
                assertTrue("the block stays inside the row", block.left >= 0 && visualEnd <= rowWidth)
            } catch (t: Throwable) {
                error = t
            } finally {
                hold?.let { V3.releaseAll(it) }
            }
        }
        if (error != null) {
            throw AssertionError(
                "full-width linear row threw ${error!!.javaClass.name}: ${error!!.message}",
                error!!
            )
        }
    }

    /**
     * R31f: the row's end padding is part of the stock battery end. A row with `paddingEnd=11` and a
     * 0/24 px battery end margin must place the block on that same stock end (delta 0), on every
     * supported parent shape and on the full-width LinearLayout translation path.
     */
    @Test
    fun paddedRowEndMatchesStockForBatteryMargins() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                V3.resetForTest()
                for (margin in listOf(0, PARENT_END_MARGIN)) {
                    for (kind in listOf(
                        "home-frame", "home-relative", "keyguard-linear", "qs-constraint",
                        "full-width-linear"
                    )) {
                        val root = FrameLayout(context)
                        val (row, battery) = paddedShape(kind, margin, root)
                        val fullWidth = kind == "full-width-linear"
                        val hold = V3.newHold()
                        try {
                            layoutPass(root)
                            val rowWidthBefore = row.width
                            val stockEnd = if (fullWidth) {
                                endX(row) - PADDING_END - margin
                            } else {
                                endX(battery)
                            }
                            V3.hold(hold, battery)
                            val block = productionBlock()
                            assertTrue(
                                "$kind margin=$margin: the production insert succeeds",
                                V3.insert(row, battery, block)
                            )
                            layoutPass(root)
                            if (row is LinearLayout && row.orientation == LinearLayout.HORIZONTAL) {
                                assertTrue(
                                    "$kind margin=$margin: a horizontal LinearLayout is translated",
                                    V3.alignEnd(row, block) != null
                                )
                            }
                            val blockEnd = endX(block) + block.translationX.toInt()
                            val delta = abs(blockEnd - stockEnd)
                            val proof = "v3 row: surface=home rowWidthBefore=$rowWidthBefore " +
                                "rowWidthAfter=${row.width} blockWidth=${block.width} " +
                                "inside=${if (block.left >= 0 && block.right <= row.width) "yes" else "no"} " +
                                "endEdgeDelta=${delta}px"
                            println("R31f padded $kind margin=$margin: $proof")
                            assertTrue(
                                "$kind margin=$margin: blockEnd=$blockEnd must equal " +
                                    "stockEnd=$stockEnd: $proof",
                                delta <= 2
                            )
                            assertEquals(
                                "$kind margin=$margin: the end delta must be zero: $proof",
                                0,
                                delta
                            )
                        } finally {
                            V3.releaseAll(hold)
                        }
                    }
                }
            } catch (t: Throwable) {
                error = t
            }
        }
        if (error != null) {
            throw AssertionError(
                "padded row end threw ${error!!.javaClass.name}: ${error!!.message}",
                error!!
            )
        }
    }

    /** One padded parent shape with the battery end-aligned, margin applied by the caller. */
    private fun paddedShape(
        kind: String,
        margin: Int,
        root: FrameLayout
    ): Pair<ViewGroup, ZeroAwareView> {
        return when (kind) {
            "home-frame" -> {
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
                    ).apply { rightMargin = margin }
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
            "home-relative" -> {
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
                        rightMargin = margin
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
            "keyguard-linear" -> {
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
                        rightMargin = margin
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
            "qs-constraint" -> {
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
                        rightMargin = margin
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
            else -> {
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
                        rightMargin = margin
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

    @Test
    fun motionLayoutRowEndMatchesStockWithEndMargin() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                V3.resetForTest()
                val row = MotionLayout(context)
                val battery = batteryNode()
                row.addView(
                    battery,
                    ConstraintLayout.LayoutParams(BATTERY_WIDTH, BATTERY_HEIGHT).apply {
                        endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                        topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                        bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                        rightMargin = PARENT_END_MARGIN
                    }
                )
                val block = productionBlock()
                val inserted = V3.insert(row, battery, block)
                // Measure the row itself as a wrap_content header (AT_MOST the window width), exactly
                // like the Robolectric harness. Laying it out with an EXACT 1080 spec let the
                // MotionLayout row fill the whole window instead of wrapping the block + end margin.
                wrapLayoutPass(row)
                assertTrue("the MotionLayout insert succeeds", inserted)
                assertSame("the block stays in the MotionLayout row", row, block.parent)
                assertTrue(
                    "row.width=${row.width} must follow block.width+margin=${block.width + PARENT_END_MARGIN}",
                    abs(row.width - (block.width + PARENT_END_MARGIN)) <= 5
                )
                assertTrue(
                    "block end=${endX(block)} must equal stock battery end=${endX(battery)}",
                    abs(endX(block) - endX(battery)) <= 2
                )
            } catch (t: Throwable) {
                error = t
            }
        }
        if (error != null) {
            throw AssertionError(
                "motion row end threw ${error!!.javaClass.name}: ${error!!.message}",
                error!!
            )
        }
    }

    /** The honest pre-fix guard: without the measure identity, a held ConstraintLayout battery stays big. */
    @Test
    fun withoutMeasureGateHeldConstraintBatteryStaysNonZero() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                V3.resetForTest()
                val shape = qsConstraintShape()
                val hold = V3.newHold()
                layoutPass(shape.parent)
                assertTrue("baseline battery must measure positive", shape.battery.width > 0)

                V3.hold(hold, shape.battery)
                V3.clearMeasureGate()
                layoutPass(shape.parent)

                assertTrue(
                    "without the measure gate the held ConstraintLayout battery keeps its stock width",
                    shape.battery.width > 0
                )
                V3.releaseAll(hold)
            } catch (t: Throwable) {
                error = t
            }
        }
        if (error != null) {
            throw AssertionError(
                "pre-fix guard threw ${error!!.javaClass.name}: ${error!!.message}",
                error!!
            )
        }
    }

    /**
     * R31c fix 1 honest pre-fix guard: a "fixed" and a "match-constraint" node lay out nonzero as soon
     * as the identity predicate is gone. Both the measure and layout mirrors consult
     * `V3.shouldZero`, so clearing the gate restores the old `ConstraintLayout` solver behaviour.
     */
    @Test
    fun withoutIdentityGateFixedAndMatchConstraintBatteriesStayNonZero() {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                V3.resetForTest()
                for (sizing in listOf(BatterySizing.FIXED, BatterySizing.MATCH_CONSTRAINT)) {
                    val shape = qsConstraintShape(sizing)
                    val hold = V3.newHold()
                    layoutPass(shape.parent)
                    assertTrue(
                        "${sizing.label}: baseline battery must measure positive",
                        shape.battery.width > 0
                    )

                    V3.hold(hold, shape.battery)
                    V3.clearMeasureGate()
                    layoutPass(shape.parent)

                    assertTrue(
                        "${sizing.label}: without the identity predicate the held battery keeps a " +
                            "nonzero width",
                        shape.battery.width > 0
                    )
                    V3.releaseAll(hold)
                }
            } catch (t: Throwable) {
                error = t
            }
        }
        if (error != null) {
            throw AssertionError(
                "fixed/match pre-fix guard threw ${error!!.javaClass.name}: ${error!!.message}",
                error!!
            )
        }
    }

    /**
     * R31b review: exercise the phone's real `reason=not_zero` failure on the emulator, not only an
     * injected child. The battery stays registered in the measure gate but ignores the identity rule
     * ([ZeroAwareView.zeroWhenHeld] = false), so the real [ConstraintLayout] restores its stock size.
     * The proof must report `nodeZero == false` with zero visible descendants; the rollback is queued
     * out of the forced pass, the block is removed on the main looper, and teardown restores the
     * original params/visibility.
     */
    @Test
    fun constraintHoldFailureUsesNonZeroNode() {
        var preError: Throwable? = null
        lateinit var parent: ViewGroup
        lateinit var battery: ZeroAwareView
        lateinit var hold: Any
        lateinit var block: View
        var originalWidth = 0
        var originalHeight = 0
        var lpWidth = 0
        var lpHeight = 0
        var shapeChildCount = 0
        var calls = 0
        var nodeZero = true
        var visibleDescendants = -1

        instrumentation.runOnMainSync {
            try {
                V3.resetForTest()
                val shape = qsConstraintShape()
                parent = shape.parent
                battery = shape.battery
                lpWidth = battery.layoutParams.width
                lpHeight = battery.layoutParams.height
                shapeChildCount = parent.childCount
                hold = V3.newHold()

                block = addBlock(parent, battery)
                layoutPass(parent)
                originalWidth = battery.width
                originalHeight = battery.height
                assertTrue("nonzero-node: baseline width positive", originalWidth > 0)
                assertTrue("nonzero-node: baseline height positive", originalHeight > 0)
                assertEquals("nonzero-node: one block in the row", 1, countBlocks(parent))

                // hold proven at 0x0 (existing pattern)
                V3.hold(hold, battery)
                layoutPass(parent)
                assertTrue(
                    "nonzero-node: held node measures 0x0",
                    battery.width == 0 && battery.height == 0
                )
                assertTrue("nonzero-node: hold proven", V3.proven(hold, battery))
                assertTrue("nonzero-node: gate owns the held identity", V3.shouldZero(battery))

                // the node stops honoring the gate while staying registered
                battery.zeroWhenHeld = false
                assertTrue("nonzero-node: the gate still owns the identity", V3.shouldZero(battery))
                // The hold pass above consumed the layout request; request one more so the next pass
                // is real.
                battery.requestLayout()
                try {
                    // The production traversal hook is absent in-process; the forced flag stands in
                    // for it so the hold's own re-apply is queued, not executed inside this layout.
                    V3.forceInPass(true)
                    layoutPass(parent)
                } finally {
                    V3.forceInPass(false)
                }
                assertEquals(
                    "nonzero-node: real ConstraintLayout restores the stock width",
                    originalWidth,
                    battery.width
                )
                assertEquals(
                    "nonzero-node: real ConstraintLayout restores the stock height",
                    originalHeight,
                    battery.height
                )
                assertFalse(
                    "nonzero-node: the node is nonzero, the phone not_zero failure",
                    battery.width == 0 && battery.height == 0
                )

                // prove the not_zero callback inside a forced pass
                V3.awaitProof(hold, battery) { zero, visible ->
                    calls++
                    nodeZero = zero
                    visibleDescendants = visible
                    if (!(zero && visible == 0)) {
                        V3.runInPass("harness_rollback", "harness:$NAME_QS") {
                            V3.releaseAll(hold)
                            (block.parent as? ViewGroup)?.removeView(block)
                        }
                    }
                }
                assertEquals("nonzero-node: waiter does not resolve before forced layout", 0, calls)

                // A vendor layout request forces the real parent through measure/layout again; the
                // node stays at stock size and the first real layout change is the proof point.
                battery.requestLayout()
                try {
                    V3.forceInPass(true)
                    layoutPass(parent)
                } finally {
                    V3.forceInPass(false)
                }

                assertEquals("nonzero-node: the not_zero proof fires once", 1, calls)
                assertFalse("nonzero-node: nodeZero is false", nodeZero)
                assertEquals("nonzero-node: no injected visible descendant", 0, visibleDescendants)
                assertSame("nonzero-node: rollback deferred, block still attached", parent, block.parent)
            } catch (t: Throwable) {
                preError = t
            }
        }
        if (preError != null) {
            throw AssertionError(
                "nonzero-node phase=hold/failure threw ${preError!!.javaClass.name}: ${preError!!.message}",
                preError!!
            )
        }

        // Drain the queued re-apply and rollback on the real main looper.
        instrumentation.waitForIdleSync()

        var postError: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                assertNull("nonzero-node: queued rollback removed the block", block.parent)
                assertEquals("nonzero-node: no block after rollback", 0, countBlocks(parent))
                assertEquals("nonzero-node: rollback released the hold", 0, V3.heldCount(hold))
                assertFalse(
                    "nonzero-node: rollback unregistered the measure identity",
                    V3.shouldZero(battery)
                )

                // teardown
                V3.releaseAll(hold)
                layoutPass(parent)
                assertEquals("nonzero-node: teardown restores width", originalWidth, battery.width)
                assertEquals("nonzero-node: teardown restores height", originalHeight, battery.height)
                assertEquals("nonzero-node: teardown restores visibility", View.VISIBLE, battery.visibility)
                assertEquals("nonzero-node: no block after teardown", 0, countBlocks(parent))
                assertEquals("nonzero-node: battery present once after teardown", 1, countIdentity(parent, battery))
                assertEquals("nonzero-node: parent child count consistent", shapeChildCount, parent.childCount)
                assertEquals("nonzero-node: layout params width untouched", lpWidth, battery.layoutParams.width)
                assertEquals("nonzero-node: layout params height untouched", lpHeight, battery.layoutParams.height)
                assertEquals("nonzero-node: hold empty after teardown", 0, V3.heldCount(hold))
            } catch (t: Throwable) {
                postError = t
            }
        }
        if (postError != null) {
            throw AssertionError(
                "nonzero-node phase=rollback/teardown threw ${postError!!.javaClass.name}: ${postError!!.message}",
                postError!!
            )
        }
    }

    // ---- cycle ------------------------------------------------------------------------------------

    private fun runVariantParent(sizing: BatterySizing, cycles: Int) {
        for (cycle in 1..cycles) {
            val label = "qs-${sizing.label} cycle $cycle"
            var error: Throwable? = null
            var originalWidth = 0
            var originalHeight = 0
            instrumentation.runOnMainSync {
                try {
                    V3.resetForTest()
                    val shape = qsConstraintShape(sizing)
                    val parent = shape.parent
                    val battery = shape.battery
                    val hold = V3.newHold()
                    val block = addBlock(parent, battery)

                    layoutPass(parent)
                    originalWidth = battery.width
                    originalHeight = battery.height
                    assertTrue("$label: baseline width positive", originalWidth > 0)
                    assertTrue("$label: baseline height positive", originalHeight > 0)

                    V3.hold(hold, battery)
                    layoutPass(parent)
                    assertTrue(
                        "$label: held node measures 0x0",
                        battery.width == 0 && battery.height == 0
                    )
                    assertTrue("$label: hold proven", V3.proven(hold, battery))

                    V3.releaseAll(hold)
                    parent.removeView(block)
                    layoutPass(parent)
                    assertEquals("$label: teardown restores original width", originalWidth, battery.width)
                    assertEquals("$label: teardown restores original height", originalHeight, battery.height)
                    assertEquals("$label: teardown restores visibility", View.VISIBLE, battery.visibility)
                    assertEquals("$label: hold empty after teardown", 0, V3.heldCount(hold))
                } catch (t: Throwable) {
                    error = t
                }
            }
            if (error != null) {
                throw AssertionError(
                    "$label threw ${error!!.javaClass.name}: ${error!!.message}",
                    error!!
                )
            }
        }
    }

    private fun assertQsRootRowKeepsBlockWidth(sizing: BatterySizing, endMargin: Int = 0) {
        val label = "qs-root-${sizing.label}-margin$endMargin"
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            var hold: Any? = null
            try {
                V3.resetForTest()
                val shape = qsConstraintShape(sizing, Ids.QUICK_QS_STATUS_ICONS, endMargin)
                val row = shape.parent
                val battery = shape.battery

                // A stock baseline first with a fixed right edge (the real header anchors the row end).
                // The battery is end-aligned, so the stock cluster end is the row end minus its end
                // margin even when the MATCH_CONSTRAINT stock width measures 0 in this wrap harness.
                rightAnchoredWrapPass(row)
                val rowWidthBefore = row.width
                val stockBatteryEnd = endX(row) - endMargin
                hold = V3.newHold()
                V3.hold(hold, battery)
                val block = productionBlock()
                assertTrue(
                    "$label: the production inserter must place the block",
                    V3.insert(row, battery, block)
                )

                rightAnchoredWrapPass(row)
                val rowWidthAfter = row.width
                val blockWidth = block.width
                val blockEnd = endX(block)
                val endEdgeDelta = abs(blockEnd - stockBatteryEnd)
                val inside = block.left >= 0 && block.right <= rowWidthAfter &&
                    block.top >= 0 && block.bottom <= row.height
                val proof = "v3 row: surface=qs rowWidthBefore=$rowWidthBefore " +
                    "rowWidthAfter=$rowWidthAfter blockWidth=$blockWidth " +
                    "inside=${if (inside) "yes" else "no"} endEdgeDelta=${endEdgeDelta}px"
                assertTrue("$label: block must stay inside the row: $proof", inside)
                assertTrue(
                    "$label: rowWidthAfter=$rowWidthAfter must be blockWidth+endMargin=" +
                        "${blockWidth + endMargin} within 5 px: $proof",
                    abs(rowWidthAfter - (blockWidth + endMargin)) <= 5
                )
                assertTrue(
                    "$label: blockEnd=$blockEnd must equal stockBatteryEnd=$stockBatteryEnd: $proof",
                    endEdgeDelta <= 2
                )
                assertTrue("$label: the block must have a real measured width: $proof", blockWidth > 0)
                assertTrue("$label: proof must say inside=yes: $proof", proof.contains("inside=yes"))
                assertTrue("$label: proof must name the end delta: $proof", proof.contains("endEdgeDelta="))
            } catch (t: Throwable) {
                error = t
            } finally {
                val h = hold
                if (h != null) V3.releaseAll(h)
            }
        }
        if (error != null) {
            throw AssertionError(
                "$label threw ${error!!.javaClass.name}: ${error!!.message}",
                error!!
            )
        }
    }

    private fun assertParentRowEndAligned(
        label: String,
        build: (FrameLayout) -> Pair<ViewGroup, ZeroAwareView>
    ) {
        var error: Throwable? = null
        instrumentation.runOnMainSync {
            var hold: Any? = null
            try {
                V3.resetForTest()
                val root = FrameLayout(context)
                val (row, battery) = build(root)

                layoutPass(root)
                val rowWidthBefore = row.width
                val stockBatteryEnd = endX(battery)
                assertTrue("$label: baseline battery must measure positive", battery.width > 0)

                hold = V3.newHold()
                V3.hold(hold, battery)
                val block = productionBlock()
                assertTrue(
                    "$label: the production inserter must place the block",
                    V3.insert(row, battery, block)
                )
                assertSame("$label: the block stays in the row", row, block.parent)

                layoutPass(root)
                val rowWidthAfter = row.width
                val blockWidth = block.width
                val blockEnd = endX(block)
                val inside = block.left >= 0 && block.right <= rowWidthAfter &&
                    block.top >= 0 && block.bottom <= row.height
                val delta = abs(blockEnd - stockBatteryEnd)
                val proof = "v3 row: surface=home rowWidthBefore=$rowWidthBefore " +
                    "rowWidthAfter=$rowWidthAfter blockWidth=$blockWidth " +
                    "inside=${if (inside) "yes" else "no"} endEdgeDelta=${delta}px"
                assertTrue("$label: the held battery is 0x0", battery.width == 0)
                assertTrue("$label: the block must be measured: $proof", blockWidth > 0)
                assertTrue("$label: the block must stay inside the row: $proof", inside)
                assertTrue(
                    "$label: block end=$blockEnd must equal stockBatteryEnd=$stockBatteryEnd: $proof",
                    delta <= 2
                )
                // The held battery's own end margin is never mutated, so a horizontal LinearLayout
                // keeps it in the wrapped row in addition to the block's copied margin.
                val retainedMargin = if (row is LinearLayout) PARENT_END_MARGIN else 0
                val expectedRowWidth = blockWidth + PARENT_END_MARGIN + retainedMargin
                assertTrue(
                    "$label: rowWidthAfter=$rowWidthAfter must be blockWidth+endMargin=" +
                        "$expectedRowWidth: $proof",
                    abs(rowWidthAfter - expectedRowWidth) <= 5
                )
            } catch (t: Throwable) {
                error = t
            } finally {
                val h = hold
                if (h != null) V3.releaseAll(h)
            }
        }
        if (error != null) {
            throw AssertionError(
                "$label threw ${error!!.javaClass.name}: ${error!!.message}",
                error!!
            )
        }
    }

    private fun runParent(name: String, cycles: Int, build: () -> Shape) {
        for (cycle in 1..cycles) {
            lateinit var shape: Shape
            lateinit var hold: Any
            lateinit var block: View
            var shapeChildCount = 0
            var originalWidth = 0
            var originalHeight = 0
            var lpWidth = 0
            var lpHeight = 0
            var batteryChildCountAfterFailure = 0
            var proofCalls = 0
            var sawNotProven = false
            var preError: Throwable? = null

            instrumentation.runOnMainSync {
                try {
                    V3.resetForTest()
                    shape = build()
                    hold = V3.newHold()
                    val parent = shape.parent
                    val battery = shape.battery
                    val sibling = shape.sibling
                    shapeChildCount = parent.childCount
                    lpWidth = battery.layoutParams.width
                    lpHeight = battery.layoutParams.height

                    block = addBlock(parent, battery)
                    layoutPass(parent)
                    originalWidth = battery.width
                    originalHeight = battery.height
                    assertTrue("$name cycle $cycle: baseline width positive", originalWidth > 0)
                    assertTrue("$name cycle $cycle: baseline height positive", originalHeight > 0)
                    assertEquals("$name cycle $cycle: one block in the row", 1, countBlocks(parent))
                    assertEquals("$name cycle $cycle: battery present once", 1, countIdentity(parent, battery))
                    assertTrue("$name cycle $cycle: sibling attached", parent.indexOfChild(sibling) >= 0)

                    // attach -> hold proven
                    V3.hold(hold, battery)
                    layoutPass(parent)
                    assertTrue(
                        "$name cycle $cycle: held node measures 0x0",
                        battery.width == 0 && battery.height == 0
                    )
                    assertTrue("$name cycle $cycle: hold proven", V3.proven(hold, battery))
                    assertEquals("$name cycle $cycle: one block after hold", 1, countBlocks(parent))
                    assertTrue("$name cycle $cycle: block count <= 1", countBlocks(parent) <= 1)
                    assertTrue(
                        "$name cycle $cycle: gate owns the held node",
                        V3.shouldZero(battery)
                    )

                    // forced hold failure: a vendor restored the node frame, no LayoutParams write.
                    // The identity stays registered, but `zeroWhenHeld = false` makes both mirrors
                    // ignore it (the phone's `reason=not_zero`). The nonzero frame also keeps
                    // awaitProof's early proven probe from adopting the late child before the real
                    // layout, so the failure lands inside the pass.
                    battery.zeroWhenHeld = false
                    battery.layout(0, 0, originalWidth, originalHeight)
                    assertEquals(
                        "$name cycle $cycle: forced restore makes the node nonzero",
                        originalWidth,
                        battery.width
                    )
                    val late = View(context).apply { layoutParams = FrameLayout.LayoutParams(10, 10) }
                    battery.addView(late)
                    late.measure(exactly(10), exactly(10))
                    late.layout(0, 0, 10, 10)
                    late.visibility = View.VISIBLE
                    batteryChildCountAfterFailure = battery.childCount

                    V3.awaitProof(hold, battery) { nodeZero, visibleDescendants ->
                        proofCalls++
                        if (!(nodeZero && visibleDescendants == 0)) {
                            sawNotProven = true
                            V3.runInPass("harness_rollback", "harness:$name") {
                                V3.releaseAll(hold)
                                (block.parent as? ViewGroup)?.removeView(block)
                            }
                        }
                    }
                    assertEquals(
                        "$name cycle $cycle: forced failure must not resolve before layout",
                        0,
                        proofCalls
                    )

                    try {
                        V3.forceInPass(true)
                        layoutPass(parent)
                    } finally {
                        V3.forceInPass(false)
                    }

                    assertEquals("$name cycle $cycle: proof runs once in the real layout", 1, proofCalls)
                    assertTrue("$name cycle $cycle: forced failure reported not proven", sawNotProven)
                    assertSame(
                        "$name cycle $cycle: rollback deferred, block still attached after layout",
                        parent,
                        block.parent
                    )
                } catch (t: Throwable) {
                    preError = t
                }
            }
            if (preError != null) {
                throw AssertionError(
                    "$name cycle $cycle phase=attach/hold/failure threw " +
                        "${preError!!.javaClass.name}: ${preError!!.message}",
                    preError!!
                )
            }

            // Drain the queued rollback on the real main looper.
            instrumentation.waitForIdleSync()

            var postError: Throwable? = null
            instrumentation.runOnMainSync {
                try {
                    val parent = shape.parent
                    val battery = shape.battery
                    val sibling = shape.sibling

                    assertNull("$name cycle $cycle: queued rollback removed the block", block.parent)
                    assertEquals("$name cycle $cycle: no block after rollback", 0, countBlocks(parent))
                    assertEquals("$name cycle $cycle: rollback released the hold", 0, V3.heldCount(hold))
                    assertFalse(
                        "$name cycle $cycle: rollback unregistered the measure identity",
                        V3.shouldZero(battery)
                    )

                    // re-attach: restore the gate-honouring switch the forced failure turned off.
                    battery.zeroWhenHeld = true
                    val freshBlock = addBlock(parent, battery)
                    V3.hold(hold, battery)
                    layoutPass(parent)
                    assertTrue(
                        "$name cycle $cycle: re-attached node is 0x0",
                        battery.width == 0 && battery.height == 0
                    )
                    assertTrue("$name cycle $cycle: re-attached hold proven", V3.proven(hold, battery))
                    assertEquals("$name cycle $cycle: one block after re-attach", 1, countBlocks(parent))
                    assertTrue("$name cycle $cycle: block count <= 1 after re-attach", countBlocks(parent) <= 1)
                    assertEquals("$name cycle $cycle: battery still present once", 1, countIdentity(parent, battery))

                    // teardown
                    V3.releaseAll(hold)
                    parent.removeView(freshBlock)
                    layoutPass(parent)

                    assertEquals("$name cycle $cycle: teardown restores width", originalWidth, battery.width)
                    assertEquals("$name cycle $cycle: teardown restores height", originalHeight, battery.height)
                    assertEquals("$name cycle $cycle: teardown restores visibility", View.VISIBLE, battery.visibility)
                    assertFalse(
                        "$name cycle $cycle: teardown unregisters the measure identity",
                        V3.shouldZero(battery)
                    )
                    assertEquals("$name cycle $cycle: no block after teardown", 0, countBlocks(parent))
                    assertEquals("$name cycle $cycle: battery present once after teardown", 1, countIdentity(parent, battery))
                    assertTrue("$name cycle $cycle: sibling survives teardown", parent.indexOfChild(sibling) >= 0)
                    assertEquals("$name cycle $cycle: parent child count consistent", shapeChildCount, parent.childCount)
                    assertEquals(
                        "$name cycle $cycle: battery subtree child count consistent",
                        batteryChildCountAfterFailure,
                        battery.childCount
                    )
                    assertEquals("$name cycle $cycle: layout params width untouched", lpWidth, battery.layoutParams.width)
                    assertEquals("$name cycle $cycle: layout params height untouched", lpHeight, battery.layoutParams.height)
                    assertEquals("$name cycle $cycle: hold empty after teardown", 0, V3.heldCount(hold))
                } catch (t: Throwable) {
                    postError = t
                }
            }
            if (postError != null) {
                throw AssertionError(
                    "$name cycle $cycle phase=rollback/reattach/teardown threw " +
                        "${postError!!.javaClass.name}: ${postError!!.message}",
                    postError!!
                )
            }
        }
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
        return Shape(NAME_QS, parent, battery, statusIcons)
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
        return Shape(NAME_KEYGUARD, parent, battery, wifi)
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
        return Shape(NAME_HOME_FRAME, parent, battery, wifi)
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
        return Shape(NAME_HOME_RELATIVE, parent, battery, wifi)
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
     * R31f: a `wrap_content` header row whose right edge is fixed at [ROW_WIDTH], like the real
     * `quick_qs_status_icons`. The row width may follow the block while its end edge stays put, so the
     * stock battery end and the block end are directly comparable.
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
    private fun endX(view: View): Int {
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
            if (parent.getChildAt(index).tag == BLOCK_TAG) count++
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

    /**
     * Reflection bridge to the Kotlin `internal` v3 classes. Their public members keep their JVM names;
     * only the containing declarations are internal.
     */
    private object V3 {
        private const val PREFIX = "io.github.kvmy666.duostatusbar.hook.v3."

        private val measureGateClass = Class.forName(PREFIX + "IosV3MeasureGate")
        private val measureGate = measureGateClass.getField("INSTANCE").get(null)
        private val shouldZeroMethod = measureGateClass.getMethod("shouldZero", View::class.java)
        private val clearMeasureMethod = measureGateClass.getMethod("clear")

        private val drawGateClass = Class.forName(PREFIX + "IosV3DrawGate")
        private val drawGate = drawGateClass.getField("INSTANCE").get(null)
        private val clearDrawMethod = drawGateClass.getMethod("clear")

        private val layoutPassClass = Class.forName(PREFIX + "IosV3LayoutPass")
        private val layoutPass = layoutPassClass.getField("INSTANCE").get(null)
        private val forceInPassMethod =
            layoutPassClass.getMethod("forceInPassForTest", Boolean::class.javaPrimitiveType!!)
        private val resetMethod = layoutPassClass.getMethod("resetForTest")
        private val runMethod = layoutPassClass.getMethod(
            "run",
            String::class.java,
            String::class.java,
            Function0::class.java
        )

        private val holdClass = Class.forName(PREFIX + "IosV3BatteryHold")
        private val holdConstructor = holdClass.getDeclaredConstructor().apply { isAccessible = true }
        private val holdMethod = holdClass.getMethod("hold", View::class.java)
        private val releaseAllMethod = holdClass.getMethod("releaseAll")
        private val provenMethod = holdClass.getMethod("proven", View::class.java)
        private val heldCountMethod = holdClass.getMethod("heldCount")
        private val awaitProofMethod = holdClass.getMethod(
            "awaitProof",
            View::class.java,
            Function2::class.java
        )

        private val inserterClass = Class.forName(PREFIX + "IosV3Inserter")
        private val inserter = inserterClass.getField("INSTANCE").get(null)
        private val insertMethod = inserterClass.getMethod(
            "insert",
            ViewGroup::class.java,
            View::class.java,
            View::class.java
        )
        private val insertResultClass = Class.forName(PREFIX + "IosV3InsertResult")
        private val insertedGetter = insertResultClass.getMethod("getInserted")

        private val rowEndAlignmentClass = Class.forName(PREFIX + "IosV3RowEndAlignment")
        private val rowEndAlignment = rowEndAlignmentClass.getField("INSTANCE").get(null)
        private val alignEndMethod = rowEndAlignmentClass.getMethod(
            "apply",
            ViewGroup::class.java,
            View::class.java
        )

        fun shouldZero(view: View): Boolean = shouldZeroMethod.invoke(measureGate, view) as Boolean

        fun clearMeasureGate() {
            clearMeasureMethod.invoke(measureGate)
        }

        fun resetForTest() {
            resetMethod.invoke(layoutPass)
            clearMeasureMethod.invoke(measureGate)
            clearDrawMethod.invoke(drawGate)
        }

        fun newHold(): Any = holdConstructor.newInstance()

        fun hold(hold: Any, view: View) {
            holdMethod.invoke(hold, view)
        }

        fun releaseAll(hold: Any) {
            releaseAllMethod.invoke(hold)
        }

        fun proven(hold: Any, view: View): Boolean = provenMethod.invoke(hold, view) as Boolean

        fun heldCount(hold: Any): Int = heldCountMethod.invoke(hold) as Int

        fun awaitProof(hold: Any, view: View, callback: (Boolean, Int) -> Unit) {
            val function = object : Function2<Boolean, Int, Unit> {
                override fun invoke(zero: Boolean, visible: Int) {
                    callback(zero, visible)
                }
            }
            awaitProofMethod.invoke(hold, view, function)
        }

        fun forceInPass(forced: Boolean) {
            forceInPassMethod.invoke(layoutPass, forced)
        }

        fun insert(row: ViewGroup, battery: View, block: View): Boolean {
            val result = insertMethod.invoke(inserter, row, battery, block)
            return insertedGetter.invoke(result) as Boolean
        }

        fun alignEnd(row: ViewGroup, block: View): Float? =
            alignEndMethod.invoke(rowEndAlignment, row, block) as? Float

        fun runInPass(op: String, key: String, action: () -> Unit) {
            val function = object : Function0<Unit> {
                override fun invoke() {
                    action()
                }
            }
            runMethod.invoke(layoutPass, op, key, function)
        }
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

        const val NAME_QS = "qs-constraint"
        const val NAME_KEYGUARD = "keyguard-linear"
        const val NAME_HOME_FRAME = "home-frame"
        const val NAME_HOME_RELATIVE = "home-relative"
    }
}
