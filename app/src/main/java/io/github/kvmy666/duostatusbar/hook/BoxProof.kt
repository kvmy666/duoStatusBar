package io.github.kvmy666.duostatusbar.hook

import java.util.Locale

/** Visibility values, kept here so the proof model stays free of Android imports. */
internal const val BOX_VISIBLE = 0
internal const val BOX_INVISIBLE = 4
internal const val BOX_GONE = 8

/**
 * Minimum share of the drawn ink that must lie inside the window before an element counts as
 * on-screen even when its full rect is not contained. Measured reports: the lowest on-screen
 * full-view share is 75.8 % (report 144227) because the transparent artboard margin lies outside
 * the window, while the ring ink of every on-screen sample is fully inside; the off-screen keyguard
 * sample is 0 % and the collapsed-window samples are under 2 %. Three quarters leaves a wide margin
 * below the on-screen samples and well above the dead/collapsed ones.
 */
internal const val DRAWN_VISIBLE_FRACTION = 0.75f

/**
 * A closed set of reasons a view cannot be proven visible. [wire] is the stable report token.
 *
 * Priority (see [BoxProof.evaluate]): detached -> wrong-parent -> visibility (self/ancestor) ->
 * zero-size -> alpha0 -> window-unsized -> window-hidden -> offscreen -> clipped -> ok. A keyguard
 * surface whose box is off-window is [PENDING]: the lock screen is simply not shown (unlocked).
 */
internal enum class BoxFailure(val wire: String) {
    OK("ok"),
    DETACHED("detached"),
    WRONG_PARENT("wrong-parent"),
    VIEW_GONE("view-gone"),
    ANCESTOR_GONE("ancestor-gone"),
    ANCESTOR_INVISIBLE("ancestor-invisible"),
    ALPHA0("alpha0"),
    WINDOW_UNSIZED("window-unsized"),
    WINDOW_HIDDEN("window-hidden"),
    ZERO_SIZE("zero-size"),
    CLIPPED("clipped"),
    OFFSCREEN("offscreen"),
    PENDING("pending");

    /** A position error is re-seated once; the renderer is never swapped for it. */
    val isPositionFault: Boolean get() = this == CLIPPED || this == OFFSCREEN
}

/** A screen-coordinate rectangle. Pure, so the proof and its tests need no Android types. */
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
    val windowSized: Boolean,
    val viewRect: Bounds,
    val windowRect: Bounds,
    val globalVisibleRect: Bounds,
    val clipped: Boolean,
    /**
     * The ring ink inside [viewRect] (see [BoxProof.drawnContent]). The transparent artboard margin
     * is not part of the visibility proof; old facts default to the full view rect.
     */
    val drawnRect: Bounds = viewRect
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
    val bounds: Bounds,
    val measuredWidth: Int,
    val measuredHeight: Int,
    val lpWidth: Int,
    val lpHeight: Int,
    val weight: Float,
    val clipToPadding: Boolean,
    val paddingLeft: Int,
    val paddingRight: Int,
    val paddingTop: Int,
    val paddingBottom: Int,
    val contentBounds: Bounds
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
     * is hidden), or it is a keyguard surface whose lock screen is not shown. This is pending, not a
     * failure: keep the element and leave the stock icons visible.
     */
    val pending: Boolean get() = !ok && (failure == BoxFailure.PENDING || BoxProof.isPending(facts))

    val line: String
        get() = BoxProof.line(
            surface,
            failure,
            viewRect,
            windowWidth,
            windowHeight,
            facts.globalVisibleRect,
            culprit
        )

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
        !facts.windowSized -> BoxFailure.WINDOW_UNSIZED
        !facts.windowVisible -> BoxFailure.WINDOW_HIDDEN
        !facts.windowRect.contains(facts.drawnRect) &&
            visibleFraction(facts.drawnRect, facts.windowRect) < DRAWN_VISIBLE_FRACTION ->
            BoxFailure.OFFSCREEN
        facts.clipped -> BoxFailure.CLIPPED
        else -> BoxFailure.OK
    }

    /**
     * A6/u1202: the keyguard bar is inflated in the shade window and, while the phone is unlocked,
     * sits above the window (`rect=[0,-1144,...] visible=[0,0,0,0]`). An attached keyguard element in
     * the right parent that is merely off-window is [BoxFailure.PENDING] only when the keyguard window
     * itself is not shown/sized/visible; a visible keyguard window with a genuinely offscreen box stays
     * [BoxFailure.OFFSCREEN]. The home bar, the shade header and the QS header keep the exact
     * surface-free classification.
     */
    fun evaluate(facts: BoxFacts, surface: String): BoxFailure {
        val failure = evaluate(facts)
        if (!isKeyguardSurface(surface)) return failure
        val keyguardWindowClosed = !facts.shown || !facts.windowSized || !facts.windowVisible
        val windowFault = failure == BoxFailure.OFFSCREEN ||
            failure == BoxFailure.WINDOW_HIDDEN ||
            failure == BoxFailure.WINDOW_UNSIZED
        return if (keyguardWindowClosed && windowFault) BoxFailure.PENDING else failure
    }

    /** True for every spelling the hosts use for the lock-screen surface (`keyguard`, `keyguard bar`). */
    fun isKeyguardSurface(surface: String): Boolean =
        surface.contains("keyguard", ignoreCase = true)

    /**
     * The box the ring's ink actually occupies inside an element view.
     *
     * Rive draws the 120x136 artboard with Fit.CONTAIN + Alignment.CENTER, so the transparent
     * artboard margin around the ring must not take part in the visibility proof. The ring ink is a
     * circle of [RingGeometry.RING_INK_RADIUS] at [RingGeometry.RING_CENTER_Y]; floor/ceil keep every
     * inked pixel. A zero-width or zero-height view has no ink box, so the view rect is returned.
     */
    fun drawnContent(viewRect: Bounds): Bounds {
        if (viewRect.width <= 0 || viewRect.height <= 0) return viewRect
        val scale = minOf(
            viewRect.width / RingGeometry.ARTBOARD_SIZE,
            viewRect.height / RingGeometry.ARTBOARD_HEIGHT
        )
        val cx = viewRect.left + viewRect.width / 2f
        val cy = viewRect.top +
            (viewRect.height - RingGeometry.ARTBOARD_HEIGHT * scale) / 2f +
            RingGeometry.RING_CENTER_Y * scale
        val radius = RingGeometry.RING_INK_RADIUS * scale
        return Bounds(
            kotlin.math.floor(cx - radius).toInt(),
            kotlin.math.floor(cy - radius).toInt(),
            kotlin.math.ceil(cx + radius).toInt(),
            kotlin.math.ceil(cy + radius).toInt()
        )
    }

    /** Share of [rect]'s area lying inside [window]; 0 when [rect] has no area or no overlap. */
    fun visibleFraction(rect: Bounds, window: Bounds): Float {
        val area = rect.width.toLong() * rect.height.toLong()
        if (area <= 0L) return 0f
        val left = maxOf(rect.left, window.left)
        val top = maxOf(rect.top, window.top)
        val right = minOf(rect.right, window.right)
        val bottom = minOf(rect.bottom, window.bottom)
        if (right <= left || bottom <= top) return 0f
        val overlap = (right - left).toLong() * (bottom - top).toLong()
        return (overlap.toDouble() / area.toDouble()).toFloat()
    }

    /** See [BoxProofResult.pending]: attached, in the right parent, but not shown. */
    fun isPending(facts: BoxFacts): Boolean =
        facts.attached && facts.parentOk && (!facts.shown || !facts.windowSized)

    /**
     * The nearest ancestor whose clipping actually shrinks the accumulated visible rect. A parent
     * bounds clip and a clip-to-padding content clip are both detected; a merely differing
     * `getGlobalVisibleRect` is not enough.
     */
    fun clipCulprit(chain: List<BoxNode>, viewRect: Bounds): BoxNode? {
        var visible = viewRect
        for (node in chain.drop(1)) {
            var next = visible
            if (node.clipChildren) next = intersect(next, node.bounds)
            if (node.clipToPadding) next = intersect(next, node.contentBounds)
            if (next != visible) return node
            visible = next
        }
        return null
    }

    /** Intersection clamped to a valid (possibly empty) rectangle. */
    private fun intersect(a: Bounds, b: Bounds): Bounds {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = maxOf(left, minOf(a.right, b.right))
        val bottom = maxOf(top, minOf(a.bottom, b.bottom))
        return Bounds(left, top, right, bottom)
    }

    /**
     * Self first, then the first ancestor responsible for a visibility failure. Every other reason is
     * the view itself (it is detached, in the wrong parent, has no size, no ink, or is moved/clipped).
     */
    fun firstCulprit(failure: BoxFailure, chain: List<BoxNode>, viewRect: Bounds): Culprit? {
        if (failure == BoxFailure.OK || chain.isEmpty()) return null
        val ancestors = chain.drop(1)
        val node = when (failure) {
            BoxFailure.ALPHA0 ->
                chain.firstOrNull { it.alpha <= 0f } ?: chain.first()
            BoxFailure.ZERO_SIZE ->
                ancestors.firstOrNull {
                    it.measuredWidth <= 0 || it.measuredHeight <= 0 ||
                        it.bounds.width <= 0 || it.bounds.height <= 0
                } ?: chain.first()
            BoxFailure.CLIPPED -> clipCulprit(chain, viewRect) ?: chain.first()
            BoxFailure.ANCESTOR_GONE ->
                ancestors.firstOrNull { it.visibility == BOX_GONE } ?: chain.first()
            BoxFailure.ANCESTOR_INVISIBLE ->
                ancestors.firstOrNull { it.visibility == BOX_INVISIBLE } ?: chain.first()
            else -> chain.first()
        }
        return Culprit(node.className, node.idName, node.left, node.translationX, node.clipChildren)
    }

    /** `visibility proof failed surface=<s> reason=<wire> rect=[l,t,r,b] window=WxH visible=[l,t,r,b] culprit=...` */
    fun line(
        surface: String,
        failure: BoxFailure,
        rect: Bounds,
        windowWidth: Int,
        windowHeight: Int,
        visible: Bounds,
        culprit: Culprit?
    ): String =
        "visibility proof failed surface=$surface reason=${failure.wire} " +
            "rect=[${rect.left},${rect.top},${rect.right},${rect.bottom}] " +
            "window=${windowWidth}x${windowHeight} " +
            "visible=[${visible.left},${visible.top},${visible.right},${visible.bottom}] " +
            "culprit=${culprit?.render() ?: "none"}"

    /** One ancestor-chain line for the dump. */
    fun nodeLine(node: BoxNode): String =
        "${node.className}#${node.idName} bounds=[" +
            "${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}] " +
            "vis=${node.visibility} alpha=${boxNumber(node.alpha)} " +
            "translationX=${boxNumber(node.translationX)} clip=${node.clipChildren} " +
            "measured=${node.measuredWidth}x${node.measuredHeight} " +
            "lp=${lpSize(node.lpWidth)}x${lpSize(node.lpHeight)} weight=${boxNumber(node.weight)} " +
            "clipToPadding=${node.clipToPadding} " +
            "padding=[${node.paddingLeft},${node.paddingTop},${node.paddingRight},${node.paddingBottom}] " +
            "content=[${node.contentBounds.left},${node.contentBounds.top}," +
            "${node.contentBounds.right},${node.contentBounds.bottom}]"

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

/**
 * What the extra-bar ready gate does next: hide behind a proven box, defer while the slot is not
 * shown, retry a shown failure for a bounded number of frames, then remove it.
 */
internal enum class BoxNext { HIDE, DEFER, RETRY, REMOVE }

internal fun extraBoxNext(
    failure: BoxFailure,
    pending: Boolean,
    frame: Int,
    maxFrames: Int = 6
): BoxNext = when {
    failure == BoxFailure.OK -> BoxNext.HIDE
    pending || failure == BoxFailure.ALPHA0 -> BoxNext.DEFER
    frame < maxFrames -> BoxNext.RETRY
    else -> BoxNext.REMOVE
}

/** LayoutParams width/height as the report spells them. */
internal fun lpSize(value: Int): String = when (value) {
    -1 -> "match"
    -2 -> "wrap"
    else -> value.toString()
}

/** The breadcrumb step for a detach, carrying the same reason wire as the line. */
internal fun detachBreadcrumb(surface: String, failure: BoxFailure): String =
    "detach:$surface:${failure.wire}"

/** Stable number formatting for the report: integral values lose the `.0`. */
internal fun boxNumber(value: Float): String =
    if (value.isFinite() && value == value.toInt().toFloat()) {
        value.toInt().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }
