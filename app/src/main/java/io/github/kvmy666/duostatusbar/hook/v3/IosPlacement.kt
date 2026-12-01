package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Per-surface X/Y placement (brainstorm Q4/Q7, design §8, contract R29-L1 task B).
 *
 * The settings are dp measured from the recommended place: the former stock battery position is
 * `(0, 0)` (Q4). X is applied to the row's end margin (or start margin for a start-aligned row) so a
 * right-aligned row lays the block and the siblings after it out together with the same gap; Y is a
 * translation so only the block moves. That is the owner's "the neighbours are linked to the block"
 * rule (Q7). Whether a vendor row honours margins is UNVERIFIED (R28); the applier reports the reason
 * but never claims vendor support.
 */
internal data class IosV3Placement(val xDp: Float, val yDp: Float) {
    companion object {
        val NONE = IosV3Placement(0f, 0f)
    }
}

internal object IosV3PlacementModel {

    /** The absolute horizontal gravity is end/right. START/LEFT and CENTER are not end-aligned. */
    fun endAligned(gravity: Int): Boolean =
        (gravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.RIGHT

    /** Adds `xDp` at the display density to a base margin; rounds and never goes below zero. */
    fun marginPx(basePx: Int, xDp: Float, density: Float): Int {
        if (!density.isFinite() || density <= 0f || !xDp.isFinite()) {
            return basePx.coerceAtLeast(0)
        }
        val px = basePx + xDp * density
        if (!px.isFinite()) return basePx.coerceAtLeast(0)
        return px.roundToInt().coerceAtLeast(0)
    }

    /** Vertical setting in dp -> translation px; a bad density/offset moves nothing. */
    fun translationYPx(yDp: Float, density: Float): Float {
        if (!yDp.isFinite() || !density.isFinite() || density <= 0f) return 0f
        val px = yDp * density
        return if (px.isFinite()) px else 0f
    }

    /**
     * True only when the block's visual top/bottom leaves the bar. A non-positive bar height means the
     * bar is not measured yet: unknown, never "left the bar".
     */
    fun leavesBar(topPx: Float, bottomPx: Float, barHeightPx: Int): Boolean {
        if (barHeightPx <= 0) return false
        if (!topPx.isFinite() || !bottomPx.isFinite()) return false
        return topPx < 0f || bottomPx > barHeightPx
    }

    /** The placement line is worth writing only when the block actually leaves the bar. */
    fun shouldLog(leaveBar: Boolean): Boolean = leaveBar

    /** Horizontal gap between two piece rects; negative when they overlap (Q4 advanced readout). */
    fun gapPx(a: RectF, b: RectF): Float =
        maxOf(a.left, b.left) - minOf(a.right, b.right)
}

/** The outcome of one [IosV3PlacementApplier.apply], so the app can say why a surface refused. */
internal data class Applied(val applied: Boolean, val reason: String)

/**
 * Applies and fully restores a placement on a live row child.
 *
 * The original `MarginLayoutParams` margins (start/end/left/right) and `translationY` are stored once
 * per view; every apply recomputes from those originals so repeated settings never accumulate. Only
 * the end (or start) margin is changed, and `requestLayout()` is called once and only when a margin
 * actually changed. The view is never reparented or removed (AGENTS rule 14). Keys are weak, so a
 * discarded surface cannot be kept alive by this map.
 *
 * @param surfaceKey name used in the one-shot line, set by the engine per surface.
 */
internal class IosV3PlacementApplier(
    private val surfaceKey: String = "unknown"
) {

    private class Stored(
        val startMargin: Int,
        val endMargin: Int,
        val leftMargin: Int,
        val rightMargin: Int,
        val translationY: Float,
        var endAligned: Boolean
    )

    private val stored = WeakHashMap<View, Stored>()
    private val once = LogOnce()

    fun apply(
        block: View,
        row: ViewGroup,
        placement: IosV3Placement,
        endAligned: Boolean,
        barHeightPx: Int = row.height
    ): Applied {
        val lp = block.layoutParams as? ViewGroup.MarginLayoutParams
            ?: return Applied(false, "no_margin")
        val density = block.resources?.displayMetrics?.density ?: 0f
        if (!density.isFinite() || density <= 0f) return Applied(false, "bad_density")

        val original = stored.getOrPut(block) {
            Stored(
                lp.marginStart,
                lp.marginEnd,
                lp.leftMargin,
                lp.rightMargin,
                block.translationY,
                endAligned
            )
        }
        original.endAligned = endAligned

        val xDp = if (placement.xDp.isFinite()) placement.xDp else 0f
        val yDp = if (placement.yDp.isFinite()) placement.yDp else 0f

        val marginChanged = if (endAligned) {
            applyEnd(lp, original, xDp, density)
        } else {
            applyStart(lp, original, xDp, density)
        }

        val translation = IosV3PlacementModel.translationYPx(yDp, density)
        block.translationY = translation
        if (marginChanged) block.requestLayout()

        val leaveBar = IosV3PlacementModel.leavesBar(
            block.top + translation,
            block.bottom + translation,
            barHeightPx
        )
        // One line per surface at the leaving transition; in-bar moves are silent (log noise fix).
        if (IosV3PlacementModel.shouldLog(leaveBar)) {
            once.once("v3-placement:$surfaceKey:leaveBar") {
                L.i(
                    "v3 placement: surface=$surfaceKey x=$xDp y=$yDp " +
                        "leaveBar=yes"
                )
            }
        }
        return Applied(true, if (marginChanged) "margin" else "translation")
    }

    /** Restores every stored view exactly (margins and translation) and clears the map. Idempotent. */
    fun restore() {
        if (stored.isEmpty()) return
        val entries = stored.entries.map { it.key to it.value }
        stored.clear()
        for ((view, original) in entries) {
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            lp.marginStart = original.startMargin
            lp.marginEnd = original.endMargin
            lp.leftMargin = original.leftMargin
            lp.rightMargin = original.rightMargin
            view.translationY = original.translationY
            view.requestLayout()
        }
    }

    /** The placement currently applied to [block], relative to its stored originals (tests/app). */
    fun current(block: View): IosV3Placement {
        val original = stored[block] ?: return IosV3Placement.NONE
        val lp = block.layoutParams as? ViewGroup.MarginLayoutParams ?: return IosV3Placement.NONE
        val density = block.resources?.displayMetrics?.density ?: 0f
        if (!density.isFinite() || density <= 0f) return IosV3Placement.NONE
        val xPx = if (original.endAligned) {
            lp.rightMargin - original.rightMargin
        } else {
            lp.leftMargin - original.leftMargin
        }
        return IosV3Placement(xPx / density, block.translationY / density)
    }

    private fun applyEnd(
        lp: ViewGroup.MarginLayoutParams,
        original: Stored,
        xDp: Float,
        density: Float
    ): Boolean {
        var changed = false
        val right = IosV3PlacementModel.marginPx(original.rightMargin, xDp, density)
        if (right != lp.rightMargin) {
            lp.rightMargin = right
            changed = true
        }
        // Keep a defined relative margin in sync; never invent DEFINED on an absolute-only params.
        if (original.endMargin != DEFAULT_MARGIN_RELATIVE) {
            val end = IosV3PlacementModel.marginPx(original.endMargin, xDp, density)
            if (end != lp.marginEnd) {
                lp.marginEnd = end
                changed = true
            }
        }
        changed = restoreStart(lp, original) || changed
        return changed
    }

    private fun applyStart(
        lp: ViewGroup.MarginLayoutParams,
        original: Stored,
        xDp: Float,
        density: Float
    ): Boolean {
        var changed = false
        val left = IosV3PlacementModel.marginPx(original.leftMargin, xDp, density)
        if (left != lp.leftMargin) {
            lp.leftMargin = left
            changed = true
        }
        if (original.startMargin != DEFAULT_MARGIN_RELATIVE) {
            val start = IosV3PlacementModel.marginPx(original.startMargin, xDp, density)
            if (start != lp.marginStart) {
                lp.marginStart = start
                changed = true
            }
        }
        changed = restoreEnd(lp, original) || changed
        return changed
    }

    private fun restoreStart(lp: ViewGroup.MarginLayoutParams, original: Stored): Boolean {
        var changed = false
        if (lp.leftMargin != original.leftMargin) {
            lp.leftMargin = original.leftMargin
            changed = true
        }
        if (original.startMargin != DEFAULT_MARGIN_RELATIVE && lp.marginStart != original.startMargin) {
            lp.marginStart = original.startMargin
            changed = true
        }
        return changed
    }

    private fun restoreEnd(lp: ViewGroup.MarginLayoutParams, original: Stored): Boolean {
        var changed = false
        if (lp.rightMargin != original.rightMargin) {
            lp.rightMargin = original.rightMargin
            changed = true
        }
        if (original.endMargin != DEFAULT_MARGIN_RELATIVE && lp.marginEnd != original.endMargin) {
            lp.marginEnd = original.endMargin
            changed = true
        }
        return changed
    }

    private companion object {
        /** `ViewGroup.MarginLayoutParams.DEFAULT_MARGIN_RELATIVE` is not public; it is Int.MIN_VALUE. */
        const val DEFAULT_MARGIN_RELATIVE = Int.MIN_VALUE
    }
}
