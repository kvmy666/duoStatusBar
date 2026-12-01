package io.github.kvmy666.duostatusbar.hook.diag

/**
 * The facts the hide proof consumes (logging-upgrade.md §3.5, R26-REV D5). A retained drawable is
 * deliberately absent: a hidden view normally keeps its drawable, so it proves nothing.
 */
internal data class IosHideFacts(
    val attached: Boolean,
    val visibility: Int,
    val alpha: Float,
    val width: Int,
    val height: Int,
    val isShown: Boolean,
    val globalVisible: Boolean
)

internal enum class IosHideState { HIDDEN, DRAWN, DETACHED }

/**
 * The closed hide-proof result.
 *
 * A detached view is [IosHideState.DETACHED]. A view that is laid out, non-transparent and reports a
 * non-empty global visible rect is [IosHideState.DRAWN] even when its own visibility says GONE: a stale
 * global rect is exactly the D5 `GONE_BUT_DRAWN` failure, and claiming a hide there would leave a
 * doubled icon on screen. A normal VISIBLE/laid-out view is also DRAWN; everything else is HIDDEN.
 */
internal object IosHideProof {

    private const val VISIBLE = 0

    fun evaluate(f: IosHideFacts): IosHideState {
        if (!f.attached) return IosHideState.DETACHED
        if (f.alpha <= 0f || f.width <= 0 || f.height <= 0) return IosHideState.HIDDEN
        // The global rect is the safety signal: GONE+non-empty is still drawn (D5), not hidden.
        if (f.globalVisible) return IosHideState.DRAWN
        if (f.isShown && f.visibility == VISIBLE) return IosHideState.DRAWN
        return IosHideState.HIDDEN
    }
}
