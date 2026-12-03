package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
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

/** The outcome of one [IosV3PlacementApplier.apply], so the app can say why a surface refused. */
internal data class Applied(val applied: Boolean, val reason: String)

/**
 * Applies and fully restores a placement on a live row child.
 *
 * The original margins, `translationY` and the row's own `translationX` are stored once per view; every
 * apply recomputes from those originals so repeated settings never accumulate. Only the end (or start)
 * margin is changed and `requestLayout()` is called once; the row itself is never reparented or removed.
 * A one-shot `OnLayoutChangeListener` verifies the real on-screen delta after the layout pass. If the
 * margin was ignored or clamped, the margin is undone and the row is translated by the requested px,
 * moving the block and every linked sibling with it. Keys are weak, so a discarded surface cannot be
 * kept alive by this map.
 *
 * @param surfaceKey name used in the per-change placement line, set by the engine per surface.
 */
internal class IosV3PlacementApplier(
    private val surfaceKey: String = "unknown"
) {

    private enum class Route { NONE, MARGIN, ROW_TRANSLATION, FAILED }

    private class Stored(
        val startMargin: Int,
        val endMargin: Int,
        val leftMargin: Int,
        val rightMargin: Int,
        val translationY: Float,
        val rowTranslationX: Float,
        var row: ViewGroup,
        var endAligned: Boolean
    ) {
        var requested: IosV3Placement = IosV3Placement.NONE
        var appliedTargetPx: Int = 0
        var appliedRoute: Route = Route.NONE
        var workingRoute: Route = Route.NONE
        var lastScreenX: Int? = null
        var proven: Boolean = false
        var pending: Pending? = null
        var listener: View.OnLayoutChangeListener? = null
    }

    private class Pending(
        val baselineX: Int,
        val expectedAbsoluteX: Int,
        val targetPx: Int,
        val placement: IosV3Placement,
        val requestedXDp: Float,
        val requestedYDp: Float,
        var phase: Int
    )

    private val stored = WeakHashMap<View, Stored>()

    /**
     * R31c fix 4: the route a *row* has already proven. A row whose `onLayout` ignores margins proved
     * `ROW_TRANSLATION`; every later block on that row applies the translation directly instead of
     * re-running the margin probe on each settings change (the visible stock-then-ours pulse). Weak, so
     * a discarded row is not retained.
     */
    private val rowRoutes = WeakHashMap<ViewGroup, Route>()

    /**
     * Per-thread screen-location buffer; `onScreenX()` is called once per layout check, never per
     * frame. `apply()` may run off the UI thread while the layout listener verifies on the UI thread,
     * so a single shared `IntArray` could be written by both at once.
     */
    private val screenLocation: ThreadLocal<IntArray> = ThreadLocal.withInitial { IntArray(2) }

    /** A failed proof repeats on every settle; log it once per surface/route/reason only. */
    private val failureLog = LogOnce()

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

        var original = stored[block]
        if (original == null || original.row !== row) {
            val inherited = rowRoutes[row] ?: Route.NONE
            original = Stored(
                startMargin = lp.marginStart,
                endMargin = lp.marginEnd,
                leftMargin = lp.leftMargin,
                rightMargin = lp.rightMargin,
                translationY = block.translationY,
                rowTranslationX = rowTranslationBaseline(row),
                row = row,
                endAligned = endAligned
            )
            // R31c fix 4: a new block on the same row inherits the proven route; a new row starts NONE.
            original.workingRoute = inherited
            stored[block] = original
        }
        original.endAligned = endAligned

        val xDp = if (placement.xDp.isFinite()) placement.xDp else 0f
        val yDp = if (placement.yDp.isFinite()) placement.yDp else 0f
        val targetPx = (xDp * density).roundToInt()

        // R31c fix 4: once this row proved the translation route, never run the margin probe again.
        // One direct mutation: original margins, the block's Y, the row's X. No requestLayout, no
        // listener, no intermediate margin frame, so the stock position cannot flash before ours.
        if (rowRoutes[row] == Route.ROW_TRANSLATION) {
            return applyRowTranslation(block, row, original, lp, placement, xDp, yDp, targetPx, density)
        }

        // A same-request apply that is still waiting for its layout must not restart the probe.
        val waiting = original.pending
        if (waiting != null && waiting.placement == placement && !original.proven) {
            block.translationY = IosV3PlacementModel.translationYPx(yDp, density)
            return Applied(true, "pending")
        }

        block.translationY = IosV3PlacementModel.translationYPx(yDp, density)
        val marginChanged = if (endAligned) {
            applyEnd(lp, original, xDp, density)
        } else {
            applyStart(lp, original, xDp, density)
        }

        // R30 review fix 4: an unchanged placement that the last layout pass already proved needs no
        // second probe. Clearing the proof and installing a one-shot listener here would leave it
        // unproven forever on a ROM whose margin path never requests a layout pass.
        if (original.proven && original.requested == placement &&
            original.pending == null && !marginChanged
        ) {
            return Applied(true, "margin")
        }

        val referenceBase = (original.lastScreenX ?: block.onScreenX()) - original.appliedTargetPx
        // Undo a previous row-translation fallback before measuring the new margin request.
        runCatching { original.row.translationX = original.rowTranslationX }
        val wasProven = original.proven
        original.requested = placement
        original.proven = false

        clearListener(block, original)
        original.pending = Pending(
            baselineX = referenceBase,
            expectedAbsoluteX = referenceBase + targetPx,
            targetPx = targetPx,
            placement = placement,
            requestedXDp = xDp,
            requestedYDp = yDp,
            phase = PHASE_MARGIN
        )
        // R30 review fix 5: the listener is stored in the WeakHashMap value, so it must not capture the
        // block (the weak key) or the value strongly; either would keep a discarded surface alive.
        val blockRef = WeakReference(block)
        val stateRef = WeakReference(original)
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val target = blockRef.get()
            val state = stateRef.get()
            if (target != null && state != null) verify(target, state)
        }
        original.listener = listener
        runCatching { row.addOnLayoutChangeListener(listener) }
        if (marginChanged) runCatching { block.requestLayout() }
        // A proven, unchanged placement needs no layout pass: nothing moved and the block is already
        // where the last measured check proved it. Only a real change (or an unproven first attempt)
        // has to ask the row to lay out again. (R30 perf addendum 2.)
        if (marginChanged || !wasProven) runCatching { row.requestLayout() }
        return Applied(true, "margin")
    }

    /** True only when this exact placement was applied and its measured delta was proven. */
    fun isProven(block: View, placement: IosV3Placement): Boolean {
        val state = stored[block] ?: return false
        return state.proven && state.requested == placement && block.parent === state.row
    }

    /** Restores every stored view exactly (margins, translations) and clears the map. Idempotent. */
    fun restore() {
        if (stored.isEmpty()) return
        val entries = stored.entries.map { it.key to it.value }
        stored.clear()
        for ((view, original) in entries) {
            // R31 fix 1: restore cancels mutations a layout callback queued for the removed block.
            IosV3LayoutPass.cancel(placementKey(original))
            clearListener(view, original)
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            lp.marginStart = original.startMargin
            lp.marginEnd = original.endMargin
            lp.leftMargin = original.leftMargin
            lp.rightMargin = original.rightMargin
            view.translationY = original.translationY
            runCatching { original.row.translationX = original.rowTranslationX }
            runCatching { view.requestLayout() }
        }
    }

    /** The placement currently requested for [block] (tests/app). */
    fun current(block: View): IosV3Placement = stored[block]?.requested ?: IosV3Placement.NONE

    /**
     * Test seam: the route this block's row has proven without parsing the placement log. `none` before
     * a proof, `margin` for a margin row, `row_translation` for a row that ignored margins.
     */
    internal fun routeForTest(block: View): String {
        val state = stored[block] ?: return Route.NONE.token
        return (rowRoutes[state.row] ?: state.workingRoute).token
    }

    /**
     * The row's untranslated X for a block created after this row already carries a proven row
     * translation. Reusing the current `row.translationX` would count a sibling's shift twice.
     */
    private fun rowTranslationBaseline(row: ViewGroup): Float {
        val known = stored.values.firstOrNull { it.row === row }
        return known?.rowTranslationX ?: row.translationX
    }

    /**
     * R31c fix 4: applies a proven row-translation row in one direct mutation. The trial margin is
     * never written, no layout pass is requested, and any listener/queued fallback from an older
     * request is cancelled first.
     *
     * R31c fix B: the one row translation is clamped so the block stays inside the visible root. A row
     * translated past its parent is clipped, which matches the owner's ~90 % gone fragment at a large
     * X; the applied px may then be smaller than requested, still in one direct write, never a probe.
     */
    private fun applyRowTranslation(
        block: View,
        row: ViewGroup,
        original: Stored,
        lp: ViewGroup.MarginLayoutParams,
        placement: IosV3Placement,
        xDp: Float,
        yDp: Float,
        targetPx: Int,
        density: Float
    ): Applied {
        clearListener(block, original)
        original.pending = null
        original.workingRoute = Route.ROW_TRANSLATION
        restoreMargins(lp, original)
        block.translationY = IosV3PlacementModel.translationYPx(yDp, density)
        val appliedPx = clampRowTranslation(block, row, original, targetPx)
        runCatching { row.translationX = original.rowTranslationX + appliedPx }
        // A repeated identical placement is already where the last direct apply put it: no log noise.
        val unchanged = original.proven && original.requested == placement &&
            original.appliedRoute == Route.ROW_TRANSLATION
        original.requested = placement
        original.appliedTargetPx = appliedPx
        original.appliedRoute = Route.ROW_TRANSLATION
        original.proven = true
        original.lastScreenX = block.onScreenX()
        if (!unchanged) {
            if (appliedPx == targetPx) {
                logDirect(xDp, yDp, appliedPx)
            } else {
                logClamped(xDp, yDp, appliedPx)
            }
        }
        return Applied(true, "row_translation")
    }

    /**
     * R31c fix B: keeps `baseline + target` inside `[0, rootWidth - blockWidth]`. The baseline is the
     * block's untranslated screen X (the last proven screen X minus the applied translation). When the
     * block is wider than the root, the left edge wins: the block stays reachable instead of vanishing.
     */
    private fun clampRowTranslation(
        block: View,
        row: ViewGroup,
        original: Stored,
        targetPx: Int
    ): Int {
        val rowDelta = (row.translationX - original.rowTranslationX).roundToInt()
        val baselineX = (original.lastScreenX ?: (block.onScreenX() - rowDelta)) -
            original.appliedTargetPx
        val rootWidth = block.rootView?.width?.takeIf { it > 0 }
            ?: block.resources?.displayMetrics?.widthPixels ?: 0
        val blockWidth = block.width.takeIf { it > 0 } ?: block.measuredWidth
        if (rootWidth <= 0 || blockWidth <= 0) return targetPx
        val minDelta = -baselineX
        val maxDelta = rootWidth - blockWidth - baselineX
        if (maxDelta < minDelta) return minDelta
        return targetPx.coerceIn(minDelta, maxDelta)
    }

    private fun verify(block: View, original: Stored) {
        val pending = original.pending ?: return
        val current = block.onScreenX()
        // R30 fix 3: X=0 asks for no movement. A fresh block/row can still be shifted by the system (a
        // new row, a re-layout), and asserting a delta there produced false `margin_delta` failures.
        // Accept the post-layout position as the new baseline and never fail this request.
        if (pending.targetPx == 0) {
            finishBaseline(block, original, pending, current)
            return
        }
        val onExpected = abs(current - pending.expectedAbsoluteX) <= 1
        when (pending.phase) {
            PHASE_MARGIN -> {
                if (onExpected) {
                    finish(block, original, pending, Route.MARGIN, current - pending.baselineX)
                    return
                }
                // R31 fix 1: the margin/row-translation fallback mutates the tree. From an
                // OnLayoutChangeListener that is inside View.layout, so it runs a frame later.
                applyFallbackDeferred(block, original, pending)
            }
            PHASE_FALLBACK -> {
                if (onExpected) {
                    finish(
                        block,
                        original,
                        pending,
                        Route.ROW_TRANSLATION,
                        current - pending.baselineX
                    )
                } else {
                    finish(
                        block,
                        original,
                        pending,
                        Route.FAILED,
                        current - pending.baselineX,
                        "no_move"
                    )
                }
            }
        }
    }

    /**
     * R31 fix 1: queues the fallback mutation for the next main-loop turn when [verify] is reached
     * from a layout pass. The key is idempotent per stored block; [clearListener]/[restore] cancel it,
     * and the queued action re-checks that the request is still the live one.
     */
    private fun applyFallbackDeferred(block: View, original: Stored, pending: Pending) {
        val blockRef = WeakReference(block)
        val stateRef = WeakReference(original)
        val pendingRef = WeakReference(pending)
        IosV3LayoutPass.run("placement_fallback", placementKey(original)) {
            val target = blockRef.get() ?: return@run
            val state = stateRef.get() ?: return@run
            val request = pendingRef.get() ?: return@run
            if (stored[target] !== state || state.pending !== request) return@run
            fallbackToRowTranslation(target, state, request)
        }
    }

    /** Undo the ignored margin and move the whole row by the requested px (deferred safe point). */
    private fun fallbackToRowTranslation(block: View, original: Stored, pending: Pending) {
        val current = block.onScreenX()
        // The margin may have settled onto the requested position between the two frames.
        if (abs(current - pending.expectedAbsoluteX) <= 1) {
            finish(block, original, pending, Route.MARGIN, current - pending.baselineX)
            return
        }
        val measured = current - pending.baselineX
        logFailure(pending, measured, "failed", "margin_delta")
        val lp = block.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp == null) {
            finish(block, original, pending, Route.FAILED, measured, "no_margin")
            return
        }
        // Undo the margin and move the whole row instead: the block and its linked siblings
        // follow the same px, so their gaps are preserved.
        restoreMargins(lp, original)
        original.row.translationX = original.rowTranslationX + pending.targetPx
        pending.phase = PHASE_FALLBACK
        val after = block.onScreenX()
        if (abs(after - pending.expectedAbsoluteX) <= 1) {
            finish(block, original, pending, Route.ROW_TRANSLATION, after - pending.baselineX)
        } else {
            runCatching { original.row.requestLayout() }
        }
    }

    /**
     * R30 fix 3: a `targetPx == 0` request is proven by accepting wherever the layout put the block.
     * The new on-screen X becomes the reference for the next nonzero request; no delta is asserted and
     * no failure is possible. Logged once when the layout listener fires.
     */
    private fun finishBaseline(block: View, original: Stored, pending: Pending, current: Int) {
        clearListener(block, original)
        original.pending = null
        original.appliedTargetPx = 0
        original.appliedRoute = Route.MARGIN
        original.workingRoute = Route.MARGIN
        // Never downgrade a row that already proved the row translation (a stale zero-X baseline can
        // finish after a sibling block proved it).
        if (rowRoutes[original.row] != Route.ROW_TRANSLATION) {
            rowRoutes[original.row] = Route.MARGIN
        }
        original.proven = true
        original.lastScreenX = current
        log(pending, 0, Route.MARGIN.token, "baseline")
    }

    private fun finish(
        block: View,
        original: Stored,
        pending: Pending,
        route: Route,
        measured: Int,
        reason: String = if (route == Route.MARGIN) "applied" else "margin_ignored"
    ) {
        clearListener(block, original)
        original.pending = null
        val failed = route == Route.FAILED
        if (failed) {
            // R30 review fix 4: a fallback that could not reach the target must not leave the row (and
            // its linked siblings) translated; restore the exact original before the failure is final.
            // R31 fix 1: defer the restore when this finish came from a layout callback.
            val blockRef = WeakReference(block)
            val stateRef = WeakReference(original)
            IosV3LayoutPass.run("placement_restore_translation", placementKey(original)) {
                val target = blockRef.get() ?: return@run
                val state = stateRef.get() ?: return@run
                // A newer apply/request must own the row, not this finished one.
                if (stored[target] !== state || state.pending != null || state.listener != null) {
                    return@run
                }
                runCatching { state.row.translationX = state.rowTranslationX }
            }
        }
        original.appliedTargetPx = if (failed) 0 else pending.targetPx
        original.appliedRoute = route
        if (route == Route.ROW_TRANSLATION) {
            // R31c fix 4: the proof is a property of the row, so later blocks/changes reuse it.
            original.workingRoute = route
            rowRoutes[original.row] = Route.ROW_TRANSLATION
        } else if (route == Route.MARGIN && rowRoutes[original.row] != Route.ROW_TRANSLATION) {
            original.workingRoute = route
            rowRoutes[original.row] = Route.MARGIN
        }
        original.proven = route == Route.MARGIN || route == Route.ROW_TRANSLATION
        if (original.proven || failed) original.lastScreenX = block.onScreenX()
        if (failed) {
            logFailure(pending, measured, route.token, reason)
        } else {
            // Every applied change keeps its requested/measured/route line.
            log(pending, measured, route.token, reason)
        }
    }

    private fun clearListener(block: View, original: Stored) {
        // R31 fix 1: a fallback queued by this listener must not run after it was cleared/replaced.
        IosV3LayoutPass.cancel(placementKey(original))
        val listener = original.listener ?: return
        original.listener = null
        runCatching { original.row.removeOnLayoutChangeListener(listener) }
    }

    /** Stable queue key for one stored block; cancelled by [clearListener]/[restore]. */
    private fun placementKey(original: Stored): String =
        "placement:${System.identityHashCode(original)}"

    private fun log(pending: Pending, measured: Int, route: String, reason: String) {
        L.i(
            "v3 placement: surface=$surfaceKey requested=${pending.requestedXDp} " +
                "measured=$measured route=$route reason=$reason " +
                "x=${pending.requestedXDp} y=${pending.requestedYDp}"
        )
    }

    /** A direct row-translation change: the applied px is exactly the requested target. */
    private fun logDirect(requestedXDp: Float, requestedYDp: Float, appliedPx: Int) {
        L.i(
            "v3 placement: surface=$surfaceKey requested=$requestedXDp " +
                "measured=$appliedPx route=row_translation reason=direct " +
                "x=$requestedXDp y=$requestedYDp"
        )
    }

    /** A direct change clamped to the visible root: requested dp, applied px, still one frame. */
    private fun logClamped(requestedXDp: Float, requestedYDp: Float, appliedPx: Int) {
        L.i(
            "v3 placement: surface=$surfaceKey requested=$requestedXDp " +
                "measured=$appliedPx route=row_translation reason=clamped applied=$appliedPx " +
                "x=$requestedXDp y=$requestedYDp"
        )
    }

    /** A per-settle failure would otherwise flood the log; the first (surface, route, reason) wins. */
    private fun logFailure(pending: Pending, measured: Int, route: String, reason: String) {
        failureLog.once("$surfaceKey|$route|$reason") {
            log(pending, measured, route, reason)
        }
    }

    private fun applyEnd(
        lp: ViewGroup.MarginLayoutParams,
        original: Stored,
        xDp: Float,
        density: Float
    ): Boolean {
        var changed = false
        val right = IosV3PlacementModel.endMarginPx(original.rightMargin, xDp, density)
        if (right != lp.rightMargin) {
            lp.rightMargin = right
            changed = true
        }
        // Keep a defined relative margin in sync; never invent DEFINED on an absolute-only params.
        if (original.endMargin != DEFAULT_MARGIN_RELATIVE) {
            val end = IosV3PlacementModel.endMarginPx(original.endMargin, xDp, density)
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
        val left = IosV3PlacementModel.startMarginPx(original.leftMargin, xDp, density)
        if (left != lp.leftMargin) {
            lp.leftMargin = left
            changed = true
        }
        if (original.startMargin != DEFAULT_MARGIN_RELATIVE) {
            val start = IosV3PlacementModel.startMarginPx(original.startMargin, xDp, density)
            if (start != lp.marginStart) {
                lp.marginStart = start
                changed = true
            }
        }
        changed = restoreEnd(lp, original) || changed
        return changed
    }

    private fun restoreMargins(
        lp: ViewGroup.MarginLayoutParams,
        original: Stored
    ) {
        lp.marginStart = original.startMargin
        lp.marginEnd = original.endMargin
        lp.leftMargin = original.leftMargin
        lp.rightMargin = original.rightMargin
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

    /**
     * On-screen x. In SystemUI the block is in a window, so this is the platform value. A view that is
     * not attached yet (unit fixtures, the brief window before SystemUI attaches the bar) reports 0 from
     * `getLocationOnScreen`, so fall back to the laid-out left edges plus every ancestor translation.
     */
    private fun View.onScreenX(): Int {
        if (isAttachedToWindow) {
            val location = screenLocation.get() ?: IntArray(2)
            getLocationOnScreen(location)
            return location[0]
        }
        var x = 0f
        var node: View? = this
        while (node != null) {
            x += node.left + node.translationX
            node = node.parent as? View
        }
        return x.roundToInt()
    }

    private val Route.token: String
        get() = when (this) {
            Route.MARGIN -> "margin"
            Route.ROW_TRANSLATION -> "row_translation"
            Route.FAILED -> "failed"
            Route.NONE -> "none"
        }

    private companion object {
        /** `ViewGroup.MarginLayoutParams.DEFAULT_MARGIN_RELATIVE` is not public; it is Int.MIN_VALUE. */
        const val DEFAULT_MARGIN_RELATIVE = Int.MIN_VALUE
        const val PHASE_MARGIN = 0
        const val PHASE_FALLBACK = 1
    }
}
