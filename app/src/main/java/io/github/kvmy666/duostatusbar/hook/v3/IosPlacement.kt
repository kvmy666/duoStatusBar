package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.RectF
import android.view.Gravity
import kotlin.math.roundToInt

/**
 * Per-surface X/Y placement (brainstorm Q4/Q7, design §8, contract R29-L1 task B).
 *
 * The settings are dp measured from the recommended place: the former stock battery position is
 * `(0, 0)` (Q4) and positive X is screen-right, matching the live preview. X is first applied to the
 * row's end margin (or start margin for a start-aligned row) so a right-aligned row lays the block and
 * the siblings after it out together with the same gap; Y is a translation so only the block moves. That
 * is the owner's "the neighbours are linked to the block" rule (Q7).
 *
 * R30 fix 5: a margin is not trusted. After a real layout pass the block's on-screen x delta is compared
 * with the requested `xDp * density` (±1 px). A row whose `onLayout` ignores margins (the vendor
 * `EndSideContentLayout` shape) fails that check; the margin is undone and the whole row is translated,
 * which moves the block and its linked siblings together and preserves their gaps. Every applied change
 * logs its requested/measured/route values.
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

    /** Legacy additive margin helper (kept for the pure model tests). */
    fun marginPx(basePx: Int, xDp: Float, density: Float): Int {
        if (!density.isFinite() || density <= 0f || !xDp.isFinite()) {
            return basePx.coerceAtLeast(0)
        }
        val px = basePx + xDp * density
        if (!px.isFinite()) return basePx.coerceAtLeast(0)
        return px.roundToInt().coerceAtLeast(0)
    }

    /**
     * Screen-right positive: on an end-aligned row the end margin shrinks as X grows (the content packs
     * from the end), and clamps at zero. A clamped move is caught by the on-screen check and falls back
     * to the row translation.
     */
    fun endMarginPx(basePx: Int, xDp: Float, density: Float): Int {
        if (!density.isFinite() || density <= 0f || !xDp.isFinite()) {
            return basePx.coerceAtLeast(0)
        }
        val px = basePx - xDp * density
        if (!px.isFinite()) return basePx.coerceAtLeast(0)
        return px.roundToInt().coerceAtLeast(0)
    }

    /** Screen-right positive on a start-aligned row: the start margin grows with X. */
    fun startMarginPx(basePx: Int, xDp: Float, density: Float): Int {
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

    /** Horizontal gap between two piece rects; negative when they overlap (Q4 advanced readout). */
    fun gapPx(a: RectF, b: RectF): Float =
        maxOf(a.left, b.left) - minOf(a.right, b.right)
}
