package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup

/** One row layout observation, emitted by [IosV3RowWatcher]. */
internal data class IosV3Follow(
    val widthDelta: Int,
    val scaleX: Float,
    val scaleY: Float,
    val alpha: Float,
    val reason: String
)

/**
 * Listens to the row (and the block) with an `OnLayoutChangeListener` only: no polling, no frame loop,
 * no `postDelayed` (attach-points §10 "RowChangeListener"). When the block's parent is not the row, the
 * row scale and effective alpha are copied to it and a follow observation is emitted
 * (`ancestor_scale`). When the block is a row child it inherits alpha/scale, so that observation is
 * skipped entirely (R30 perf addendum 2; the engine has no consumer for it).
 */
internal class IosV3RowWatcher(
    private val surface: IosV3Surface,
    private val onFollow: (IosV3Follow) -> Unit
) {

    private var row: ViewGroup? = null
    private var block: View? = null

    private val listener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        val currentRow = row ?: return@OnLayoutChangeListener
        val currentBlock = block ?: return@OnLayoutChangeListener
        // The normal case: the block is a row child, so it inherits the row's alpha/scale and there is no
        // consumer for an inside observation. Skip the ancestor walk, the scale Pair and the IosV3Follow
        // allocation entirely (R30 perf addendum 2); only an outside/ancestor block needs them.
        if (currentBlock.parent === currentRow) return@OnLayoutChangeListener
        val delta = IosV3FollowModel.widthDelta(oldRight - oldLeft, right - left)
        val (scaleX, scaleY) = IosV3FollowModel.copyScaleIfOutside(currentRow, currentBlock)
        val alpha = IosV3FollowModel.effectiveAlpha(currentRow)
        currentBlock.alpha = alpha
        onFollow(IosV3Follow(delta, scaleX, scaleY, alpha, "ancestor_scale"))
    }

    fun attach(row: ViewGroup, block: View) {
        detach()
        this.row = row
        this.block = block
        row.addOnLayoutChangeListener(listener)
        block.addOnLayoutChangeListener(listener)
    }

    fun detach() {
        row?.removeOnLayoutChangeListener(listener)
        block?.removeOnLayoutChangeListener(listener)
        row = null
        block = null
    }
}

/** Pure follow arithmetic so the watcher has no vendor constants. */
internal object IosV3FollowModel {

    /** `new - old`, in px. */
    fun widthDelta(old: Int, new: Int): Int = new - old

    /** Product of the view's and its visible ancestors' alpha, clamped to `[0,1]`. */
    fun effectiveAlpha(row: View): Float {
        var alpha = 1f
        var node: View? = row
        while (node != null) {
            val value = node.alpha
            if (value.isFinite()) alpha *= value.coerceIn(0f, 1f)
            node = node.parent as? View
        }
        return alpha.coerceIn(0f, 1f)
    }

    /**
     * Copies the row scale to the block only when the block has left the row (ancestor placement); a
     * block inside the row inherits the scale, so its own value is left untouched. Returns the applied
     * pair.
     */
    fun copyScaleIfOutside(row: View, block: View): Pair<Float, Float> {
        if (block.parent !== row) {
            block.scaleX = row.scaleX
            block.scaleY = row.scaleY
        }
        return block.scaleX to block.scaleY
    }
}
