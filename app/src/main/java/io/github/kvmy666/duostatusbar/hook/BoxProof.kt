package io.github.kvmy666.duostatusbar.hook

import java.util.Locale

/** Visibility values, kept here so the proof model stays free of Android imports. */
internal const val BOX_VISIBLE = 0
internal const val BOX_INVISIBLE = 4
internal const val BOX_GONE = 8

/**
 * A closed set of reasons a view cannot be proven visible. [wire] is the stable report token.
 *
 * Priority (see [BoxProof.evaluate]): detached -> wrong-parent -> visibility (self/ancestor) ->
 * zero-size -> alpha0 -> window-hidden -> offscreen -> clipped -> ok.
 */
internal enum class BoxFailure(val wire: String) {
    OK("ok"),
    DETACHED("detached"),
    WRONG_PARENT("wrong-parent"),
    VIEW_GONE("view-gone"),
    ANCESTOR_GONE("ancestor-gone"),
    ANCESTOR_INVISIBLE("ancestor-invisible"),
    ALPHA0("alpha0"),
    WINDOW_HIDDEN("window-hidden"),
    ZERO_SIZE("zero-size"),
    CLIPPED("clipped"),
    OFFSCREEN("offscreen");

    /** A position error is re-seated once; the renderer is never swapped for it. */
    val isPositionFault: Boolean get() = this == CLIPPED || this == OFFSCREEN
}

/** A window-coordinate rectangle. Pure, so the proof and its tests need no Android types. */
internal data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun contains(other: Bounds): Boolean =
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    fun intersects(other: Bounds): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    val isEmpty: Boolean get() = right <= left || bottom <= top
}

/** Everything the proof reads, produced by [BoxProofCollector] from a live view tree. */
internal data class BoxFacts(
    val attached: Boolean,
    val parentOk: Boolean,
    val selfVisible: Boolean,
    val ancestorVisible: Boolean,
    val ancestorInvisible: Boolean,
    val ancestorGone: Boolean,
    val alpha: Float,
    val width: Int,
    val height: Int,
    val windowVisible: Boolean,
    val viewRect: Bounds,
    val windowRect: Bounds,
    val globalVisibleRect: Bounds
) {
    /** The same question `View.isShown` answers, plus the window itself. */
    val shown: Boolean get() = attached && selfVisible && ancestorVisible && windowVisible
}

/** One view in the self-then-ancestors chain retained for the diagnostic dump. */
internal data class BoxNode(
    val className: String,
    val idName: String,
    val left: Int,
    val translationX: Float,
    val clipChildren: Boolean,
    val visibility: Int,
    val alpha: Float,
    val bounds: Bounds
)

/** The first view responsible for a failed proof, in the report's exact shape. */
internal data class Culprit(
    val className: String,
    val idName: String,
    val left: Int,
    val translationX: Float,
    val clipChildren: Boolean
) {
    fun render(): String =
        "$className#$idName (left=$left, translationX=${boxNumber(translationX)}, clip=$clipChildren)"
}

/** One proof result: the verdict, the facts and the chain that names the cause. */
internal data class BoxProofResult(
    val surface: String,
    val failure: BoxFailure,
    val facts: BoxFacts,
    val viewRect: Bounds,
    val windowWidth: Int,
    val windowHeight: Int,
    val culprit: Culprit?,
    val chain: List<BoxNode>
) {
    val ok: Boolean get() = failure == BoxFailure.OK

    /**
     * The bar is attached where it belongs but is not shown (its own/ancestor visibility or the window
     * is hidden). This is pending, not a failure: keep the element and leave the stock icons visible.
     */
    val pending: Boolean get() = !ok && BoxProof.isPending(facts)

    val line: String
        get() = BoxProof.line(surface, failure, viewRect, windowWidth, windowHeight, culprit)

    val chainLines: List<String> get() = chain.map { BoxProof.nodeLine(it) }
}

/** The pure proof: no Android types, no vendor/device constants. */
internal object BoxProof {

    fun evaluate(facts: BoxFacts): BoxFailure = when {
        !facts.attached -> BoxFailure.DETACHED
        !facts.parentOk -> BoxFailure.WRONG_PARENT
        !facts.selfVisible -> BoxFailure.VIEW_GONE
        facts.ancestorGone -> BoxFailure.ANCESTOR_GONE
        !facts.ancestorVisible || facts.ancestorInvisible -> BoxFailure.ANCESTOR_INVISIBLE
        facts.width <= 0 || facts.height <= 0 -> BoxFailure.ZERO_SIZE
        facts.alpha <= 0f -> BoxFailure.ALPHA0
        !facts.windowVisible -> BoxFailure.WINDOW_HIDDEN
        !facts.windowRect.contains(facts.viewRect) -> BoxFailure.OFFSCREEN
        facts.globalVisibleRect != facts.viewRect -> BoxFailure.CLIPPED
        else -> BoxFailure.OK
    }

    /** See [BoxProofResult.pending]: attached, in the right parent, but not shown. */
    fun isPending(facts: BoxFacts): Boolean = facts.attached && facts.parentOk && !facts.shown

    /**
     * Self first, then the first ancestor responsible for a visibility failure. Every other reason is
     * the view itself (it is detached, in the wrong parent, has no size, no ink, or is moved/clipped).
     */
    fun firstCulprit(failure: BoxFailure, chain: List<BoxNode>): Culprit? {
        if (failure == BoxFailure.OK || chain.isEmpty()) return null
        val node = when (failure) {
            BoxFailure.ANCESTOR_GONE ->
                chain.drop(1).firstOrNull { it.visibility == BOX_GONE } ?: chain.first()
            BoxFailure.ANCESTOR_INVISIBLE ->
                chain.drop(1).firstOrNull { it.visibility == BOX_INVISIBLE } ?: chain.first()
            else -> chain.first()
        }
        return Culprit(node.className, node.idName, node.left, node.translationX, node.clipChildren)
    }

    /** `visibility proof failed surface=<s> reason=<wire> rect=[l,t,r,b] window=WxH culprit=...` */
    fun line(
        surface: String,
        failure: BoxFailure,
        rect: Bounds,
        windowWidth: Int,
        windowHeight: Int,
        culprit: Culprit?
    ): String =
        "visibility proof failed surface=$surface reason=${failure.wire} " +
            "rect=[${rect.left},${rect.top},${rect.right},${rect.bottom}] " +
            "window=${windowWidth}x${windowHeight} culprit=${culprit?.render() ?: "none"}"

    /** One ancestor-chain line for the dump. */
    fun nodeLine(node: BoxNode): String =
        "${node.className}#${node.idName} bounds=[" +
            "${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}] " +
            "vis=${node.visibility} alpha=${boxNumber(node.alpha)} " +
            "translationX=${boxNumber(node.translationX)} clip=${node.clipChildren}"

    /** The one structured line a removal emits so `attached=false` always has a named cause. */
    fun detachLine(
        surface: String,
        who: String,
        reason: String,
        attached: Boolean,
        shown: Boolean,
        width: Int,
        height: Int,
        culprit: Culprit?
    ): String =
        "detach: surface=$surface who=$who reason=$reason attached=$attached shown=$shown " +
            "size=${width}x$height culprit=${culprit?.render() ?: "none"}"
}

/** Stable number formatting for the report: integral values lose the `.0`. */
internal fun boxNumber(value: Float): String =
    if (value.isFinite() && value == value.toInt().toFloat()) {
        value.toInt().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }
