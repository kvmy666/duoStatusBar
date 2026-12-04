package io.github.kvmy666.duostatusbar.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.util.WeakHashMap
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.Breadcrumb
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import io.github.kvmy666.duostatusbar.hook.rom.RomResolver
import io.github.kvmy666.duostatusbar.hook.rom.RomResources
import io.github.kvmy666.duostatusbar.hook.surface.StatusSurface
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceRegistry
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceSnapshot
import io.github.kvmy666.duostatusbar.hook.surface.surfaceForSlot
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import io.github.kvmy666.duostatusbar.hook.v3.IosV3RowDiscovery
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.IosV3ViewHider
import io.github.kvmy666.duostatusbar.settings.DuoPrefs

/**
 * Puts the Duo element into the status bar and takes the stock icons out of it.
 *
 * Both targets were measured on the device in Phase 0 (`docs/devicereport-oos16.md`), not guessed:
 *
 *     EndSideContentLayout id=status_bar_end_side_content  329x90 @859,38
 *       LinearLayout id=system_icons                       329x61 @859,52  <- we insert here
 *         StatusIconContainer id=statusIcons               246x61          <- stock icons
 *         StatBatteryMeterView id=battery                   83x61 @1105,52  <- battery slot
 *
 * FR-08 wants the stock icons *really* gone, so every child of `id=system_icons` except our own view
 * is set to GONE **and** given zero width — not covered by an overlay. The views stay in the tree
 * (this ROM still references them), they simply draw nothing and occupy nothing.
 *
 * Ids are resolved against SystemUI's own resources at runtime, so a ROM that spells them differently
 * still works as long as the AOSP names are present; `system_icons` is tried first, then the
 * OxygenOS spellings.
 */
/** A shade cluster is safe to attach to only once it has a real width and is shown and attached. */
internal fun shadeClusterReady(width: Int, visibility: Int, attached: Boolean, shown: Boolean): Boolean =
    width > 0 && visibility == View.VISIBLE && attached && shown

/**
 * The slot one shade route owns. A cluster taller than it is wide is the QS surface, whatever source
 * handed it over; the OnePlus simple header is also the QS surface even when it is laid out wide.
 * Everything else (the split shade header and the generic fallback) owns the shade header. The names
 * are independent, so a QS owner can no longer block the shade and vice versa.
 */
internal fun shadeSlotName(source: String?, originalCluster: ViewGroup): String =
    shadeSlotName(source, originalCluster.width, originalCluster.height)

/** Width/height form, so the naming rule can be tested without a view. */
internal fun shadeSlotName(source: String?, width: Int, height: Int): String = when {
    width < height -> "qs header"
    source == "OplusQSSimpleHeader" -> "qs header"
    else -> "shade header"
}

/** Pure ownership test: a slot owns a host only when its container, its element's parent and its
 *  attached flag all agree with [target]. Testable without a DuoIconHost instance. */
internal fun slotOwnsHost(container: View?, elementParent: View?, elementAttached: Boolean, target: View): Boolean =
    container === target && elementParent === target && elementAttached

internal fun slotInSameWindow(elementRoot: View?, windowRoot: View?): Boolean =
    elementRoot != null && windowRoot != null && elementRoot === windowRoot

/**
 * The stock kinds the live renderer owns on a surface, given the middle occupant it is drawing.
 *
 * The airplane is the one kind that is owned only while the renderer draws it: Rive draws the middle
 * airplane, Canvas has no airplane branch (C-10). Hiding the stock airplane on Canvas would blank the
 * indicator, so the set is empty there and the stock icon stays.
 */
internal fun ownedStockKinds(middleMode: Int, drawsAirplane: Boolean): Set<StockIconKind> =
    if (middleMode == SignalMapping.MIDDLE_AIRPLANE && drawsAirplane) {
        setOf(StockIconKind.AIRPLANE)
    } else {
        emptySet()
    }

/**
 * True when at least one live element on a surface draws the middle airplane.
 *
 * A RING-only split view does not draw the middle, and a missing indicators view means split mode is
 * not drawing it. Anything uncertain answers false so the stock airplane is kept, never blanked.
 */
internal fun surfaceDrawsMiddleAirplane(elements: List<DuoElement>): Boolean =
    elements.any { it.isReady && it.drawsMiddleAirplane && it.part != DuoPart.RING }

/**
 * True when [view] is [ancestor] or one of its descendants, bounded so a malformed parent chain can
 * never spin the main thread.
 *
 * R4/A2: a cached extra element may be reused only while the newly resolved stock strip still lives
 * inside the parent the element was attached to. A keyguard strip re-inflated into another parent is a
 * new surface; reusing the old element would hide the new bar while drawing in the dead one.
 */
internal fun isDescendantOf(view: View?, ancestor: View?): Boolean {
    if (view == null || ancestor == null) return false
    var current: View? = view
    var steps = 0
    while (current != null && steps < MAX_SURFACE_TREE_DEPTH) {
        if (current === ancestor) return true
        current = current.parent as? View
        steps++
    }
    return false
}

/** Bound on any parent-chain walk used by the surface lifecycle. */
private const val MAX_SURFACE_TREE_DEPTH = 512

/** Bound on the merged hide facts the diagnostics accessor returns. */
private const val MAX_HIDE_FACTS = 64

/**
 * Pure live-slot surface test. A slot may answer for [target] only when one of its containers is that
 * target, its element is attached, and its element lives in the target's window.
 *
 * The window check is the cross-window guard (review: an older rotation window): a stock container can
 * be re-pointed to the new target while the element stays attached in the old window, and adopting that
 * slot would hide the target's stock icons with a view that draws elsewhere. An element in a different
 * container of the *same* window still matches (the overlay/other-container case).
 */
internal fun liveSlotSurface(
    containerMatch: Boolean,
    stockMatch: Boolean,
    elementAttached: Boolean,
    sameWindow: Boolean
): Boolean = (containerMatch || stockMatch) && elementAttached && sameWindow

/**
 * The one absolute horizontal seat for a placed view (R4 item 8).
 *
 * [seat] already carries the right-edge/flow offset and [burnIn] the hourly nudge. [holdPx] is the
 * icon-cluster spacer hold, mirrored under RTL. Every placement writes this absolute value; nothing
 * ever adds to the previous `translationX`, so reapplying the same state cannot accumulate a drift.
 */
internal fun seatX(seat: Float, burnIn: Float, holdPx: Int, rtl: Boolean): Float =
    seat + burnIn + if (rtl) -holdPx else holdPx

/**
 * The real write seam for [seatX], used by [DuoIconHost.place] and by the position test.
 *
 * It always assigns an absolute value, so no caller can accumulate a delta on `translationX`.
 */
internal fun applySeat(view: View, seat: Float, burnIn: Float, holdPx: Int, rtl: Boolean) {
    view.translationX = seatX(seat, burnIn, holdPx, rtl)
}

/**
 * True only when a cached element is still attached to the same window the new slot was resolved in.
 *
 * [elementRoot] and [windowRoot] are `View.rootView` identities, never parent identities: a shade
 * layout pass may legitimately resolve a different container inside the same window, while a cached
 * view left in the old rotation window must never be adopted by the new one.
 */
internal fun slotSharesWindow(elementAttached: Boolean, elementRoot: View?, windowRoot: View?): Boolean =
    elementAttached && slotInSameWindow(elementRoot, windowRoot)

/**
 * Whether the main ring leaves the icon strip for the centre of the status bar.
 *
 * Camera/Compact set [ModuleSettings.lockRing] on its own; [ModuleSettings.splitIndicators] only decides
 * where the inner icons are drawn, never whether the ring is pinned.
 */
internal fun ModuleSettings.ringLocked(): Boolean = lockRing

/** Gives an injected view a stable, non-NO_ID id exactly once, before it is added to a parent. */
internal fun ensureInjectedViewId(view: View, parent: ViewGroup?) {
    if (view.id == View.NO_ID) view.id = View.generateViewId()
    if (!BuildConfig.DEBUG || parent == null) return
    // The measured crash was ConstraintSet.clone() refusing a child with NO_ID. The assignment above
    // prevents it; this detector reports the remaining unsafe case (a duplicate id in the same parent)
    // without changing the injected hierarchy.
    if (view.id == View.NO_ID) {
        L.w("injected view has NO_ID in ${parent.javaClass.simpleName}")
        return
    }
    for (i in 0 until parent.childCount) {
        val sibling = parent.getChildAt(i)
        if (sibling !== view && sibling.id == view.id) {
            L.w(
                "injected view id 0x${view.id.toString(16)} duplicates sibling " +
                    "${sibling.javaClass.simpleName} in ${parent.javaClass.simpleName}"
            )
        }
    }
}

/**
 * The snapshot one element draws: the shared state, with its own foreground colour when the caller
 * supplies a per-surface provider. Measured on 20261130-122727: the main bar and the keyguard bar want
 * different foregrounds (main black, keyguard white), so one snapshot cannot be reused verbatim.
 *
 * Pure and internal so it is tested without a host: a null provider returns the input unchanged.
 */
internal fun visualForElement(
    v: DuoVisual,
    target: DuoElement,
    fgFor: ((DuoElement) -> Int)?
): DuoVisual {
    val fg = fgFor?.invoke(target) ?: return v
    // The neutral battery tint is the foreground colour itself (Colors.tint(..., base = fgColor)).
    // Carry the element's own neutral tint with its foreground, or a bar whose ink differs from the
    // main bar draws its ring in one colour and its percentage/dots in the other (keyguard regression,
    // 20261130: main black / keyguard white). Fixed state colours (charging green, saver yellow,
    // critical red) are not the foreground and must stay unchanged.
    val tint = if (v.tint == v.fgColor) fg else v.tint
    return v.copy(fgColor = fg, tint = tint)
}

/**
 * The app-facing fallback line. It carries the latest bind reason *and* detail (moto g04s
 * 20261130-011500 lost the `start` detail when the report named only the reason), tokenised to one
 * bounded line. A null failure keeps the historical wording for a precheck that never attempted a
 * bind.
 */
internal fun fallbackReportText(
    boxFailure: Boolean,
    model: String,
    failure: RiveBindFailure?
): String {
    val verb = if (boxFailure) "draw" else "bind"
    val fallbackReason = if (boxFailure) "box" else "bind"
    val reason = failure?.let { RiveBindReport.token(it.reason, 40) } ?: fallbackReason
    val detail = failure?.let { RiveBindReport.token(it.detail, 120) }
    val parenthesised = if (detail == null) "reason=$reason" else "reason=$reason detail=$detail"
    return "Rive did not $verb on $model ($parenthesised); using the simple drawing"
}

/** The single-owner panel phase. A transition never draws the target extra; the home copy does. */
internal enum class PanelMode { COLLAPSED, EXPANDING, EXPANDED, COLLAPSING }

/** Which of the four persistent row surfaces may draw in one frame. */
internal data class PanelVisibility(
    val main: Boolean,
    val qs: Boolean,
    val shade: Boolean,
    val keyguard: Boolean
) {
    /** Number of row surfaces allowed to draw; the panel transition requires this to stay at most 1. */
    fun drawing(): Int = listOf(main, qs, shade, keyguard).count { it }
}

/**
 * R32 single-owner policy for a panel transition, independent of the vendor fake copy.
 *
 * Two complete rings were recorded because the previous hand-off cross-faded copies: the home ring
 * (drawn again by the vendor's fake pull frame) and the QS/shade extra could both be visible. This
 * policy draws exactly one of the four row surfaces at a time and never needs a cross-fade:
 *
 *  - expanding: the home surface stays visible; the target extra is hidden until the panel settles.
 *  - expanded: the home surface is hidden and exactly one target extra (QS or shade) is shown.
 *  - collapsing: the target extra is hidden immediately; the home surface stays hidden until the
 *    panel is fully collapsed, so the fake copy is the only ring during the slide.
 *  - collapsed: the home surface is shown again once, immediately.
 *
 * The per-row elements are never touched beyond alpha/visibility; this object cannot add, remove or
 * re-parent a view.
 */
internal object PanelSingleOwner {
    /** SystemUI reaches 1.0 only when the panel is fully open (state OPEN); below it is a transition. */
    const val SETTLED_FRACTION = 0.999f

    /** At or below this fraction the panel is closed, not merely collapsing. */
    const val COLLAPSED_FRACTION = 0.001f

    /**
     * @param previous the phase before this callback.
     * @param owner "qs header"/"shade header", or null while collapsed/closing.
     * @param fraction SystemUI's expansion fraction (0..1), or null when the ROM cannot report it.
     * @param collapsedSignal the aggregate collapse callback fired (fallback ROMs without fractions).
     */
    fun next(
        previous: PanelMode,
        owner: String?,
        fraction: Float?,
        collapsedSignal: Boolean = false
    ): PanelMode {
        if (owner == null) {
            if (collapsedSignal || fraction == null || fraction <= COLLAPSED_FRACTION) {
                return PanelMode.COLLAPSED
            }
            // A closing drag owns no extra, but the home copy must stay hidden until it reaches 0.
            return when (previous) {
                PanelMode.EXPANDED, PanelMode.COLLAPSING -> PanelMode.COLLAPSING
                else -> previous
            }
        }
        if (fraction != null && fraction >= SETTLED_FRACTION) return PanelMode.EXPANDED
        // A stale owner flag must not keep the home copy hidden once the fraction says closed.
        if (fraction != null && fraction <= COLLAPSED_FRACTION) {
            return when (previous) {
                PanelMode.EXPANDED, PanelMode.COLLAPSING -> PanelMode.COLLAPSED
                else -> previous
            }
        }
        return when (previous) {
            PanelMode.EXPANDED -> PanelMode.COLLAPSING
            PanelMode.COLLAPSING -> PanelMode.COLLAPSING
            else -> PanelMode.EXPANDING
        }
    }

    /**
     * The fraction a one-arg attach/rebuild should use. It keeps the live fraction and never assumes
     * the panel settled: with no live fraction the rebuild is a transition, so the target extra stays
     * hidden while the vendor fake copy is the only ring. A rebuild while collapsed stays collapsed.
     */
    fun rebuildFraction(owner: String?, liveFraction: Float?): Float? =
        if (owner == null) 0f else liveFraction

    /**
     * The visibility of each row surface. A live keyguard row always owns the one ring.
     *
     * [targetReady] is the R33 one-ring continuity guard: at a settled fraction the outgoing home copy
     * may only be hidden once the target extra is attached, laid out and ready to draw at alpha 1. If
     * it is not (the fast-pull window where the QS row exists but has not bound yet), the home copy
     * stays visible so the frame never draws zero rings. The default keeps the pure policy backwards
     * compatible for callers that do not have a live target (older tests and the collapse edges).
     */
    fun visibility(
        mode: PanelMode,
        owner: String?,
        keyguardOwnsSeat: Boolean,
        targetReady: Boolean = true
    ): PanelVisibility {
        if (keyguardOwnsSeat) {
            return PanelVisibility(main = false, qs = false, shade = false, keyguard = true)
        }
        return when (mode) {
            PanelMode.COLLAPSED, PanelMode.EXPANDING ->
                PanelVisibility(main = true, qs = false, shade = false, keyguard = false)
            PanelMode.EXPANDED -> {
                val ownsTarget = owner == "qs header" || owner == "shade header"
                if (ownsTarget && !targetReady) {
                    // Never blank: keep the outgoing home copy until the target can actually draw.
                    PanelVisibility(main = true, qs = false, shade = false, keyguard = false)
                } else {
                    PanelVisibility(
                        main = false,
                        qs = owner == "qs header",
                        shade = owner == "shade header",
                        keyguard = false
                    )
                }
            }
            PanelMode.COLLAPSING ->
                PanelVisibility(main = false, qs = false, shade = false, keyguard = false)
        }
    }
}

internal class DuoIconHost(
    private val context: Context,
    /**
     * R4/D8/D9: the shared surface lifecycle. DuoHook owns the root identities; the host owns the one
     * element per surface and re-arms the hide budget whenever the registry reports a re-adoption.
     */
    private val surfaces: SurfaceRegistry = SurfaceRegistry()
) {

    /** Where the element view is actually added. Usually the strip; the lock frame when the ring is pinned. */
    private var host: ViewGroup? = null

    /**
     * Where the ring lives while it follows the icon strip. [host] moves to the status bar when the ring
     * is locked; this stays the strip (or the overlay frame) so the ring can come back.
     */
    private var flowHost: ViewGroup? = null

    /** The status-bar frame the locked ring is centered in. Null while the ring follows the strip. */
    private var lockFrame: FrameLayout? = null

    /**
     * True once a lock was attempted against a measured bar. Stops the layout listener from retrying
     * a missing frame on every clock tick.
     */
    private var lockAttempted = false

    /** Stops a strip repair from re-entering itself when adding the spacer requests a layout. */
    private var repairing = false

    /** True while the ring is being moved onto the status bar, so a layout pass cannot re-attach it halfway. */
    private var holding = false

    /**
     * Holds the strip space the ring used to occupy, so sound and vibrate stay put while the ring
     * itself is drawn on the center of the screen. Null in overlay mode, where the ring never took a slot.
     */
    private var ringSpacer: View? = null

    /**
     * The middle slot last given a strip margin. -1 until the first snapshot, so the first real
     * occupant still gets a layout pass.
     */
    private var laidOutMiddle = -1

    private var root: View? = null
    private var element: DuoElement? = null

    /**
     * Bounded retry for the QS cluster. The shade header is built before the shade is expanded and the
     * cluster measures 0x0 until then (measured), so the element cannot be attached - and the stock
     * views must not be hidden - until a laid-out cluster exists. Every tick re-resolves the cluster
     * from the shade window, because the header holds a second, permanently 0x0 instance. One bounded
     * delayed retry, removed on success, detach, exhaustion or teardown; never a loop.
     */
    private var shadeRetryView: View? = null
    private var shadeRetryRunnable: Runnable? = null
    private var shadeRetryAttempts = 0
    private var shadeRetryStartedAt = 0L
    private var shadeRetrySeenAttached = false

    /** The pending "Rive survived" check, so teardown can invalidate it instead of a dead view doing so. */
    private var survivalView: View? = null
    private var survivalRunnable: Runnable? = null

    /**
     * The inner icons, drawn by a second view of the same element when [ModuleSettings.splitIndicators]
     * is on. Null in the original layout, where [element] draws the ring and the icons together.
     */
    private var indicators: DuoElement? = null

    /**
     * The strip the stock icons live in and are hidden from. Normally the same as [host]; on a ROM whose
     * strip is a custom container that refuses foreign children (HyperOS's `MiuiStatusBatteryContainer`
     * measured the element 0x0 and nothing drew), [host] is a standard ancestor and this stays the strip.
     */
    private var hideStrip: ViewGroup? = null

    /**
     * True when the element is drawn *outside* the icon strip and positioned over the battery. HyperOS 3
     * is the measured case: `system_icons` is a `MiuiStatusBatteryContainer` that lays out only its own
     * children, so the element was silently 0x0. The element instead goes into the bar's plain
     * `FrameLayout` and is anchored to the battery, whose layout is kept (INVISIBLE) for the anchor.
     */
    private var overlay = false

    /** The battery the overlay is anchored to; null unless [overlay]. */
    private var anchorBattery: View? = null

    /**
     * True when the overlay anchor is Samsung One UI 8's `CombinedStatusView` rather than a battery. It is
     * not a child of the hidden strip, so it is hidden directly ([anchorOriginalVisibility] remembers what
     * to put back) and it has to be re-found on re-attach instead of falling back to the stub battery.
     */
    private var overlayOnCombined = false

    /**
     * Android 17 AOSP's Compose icon cluster (the outer `ComposeView` the host resolved). It is not a
     * child of a View strip, so the per-icon pass cannot hide it by class; the host hides it directly
     * with INVISIBLE so it keeps its layout. Null on a View strip. Re-resolved on re-attach because the
     * bar is rebuilt (rotation), and restored by the hider on teardown.
     */
    private var composeStockAnchor: View? = null

    /** The anchor's visibility before the overlay hid it, so teardown can put the stock cluster back. */
    private var anchorOriginalVisibility: Int? = null

    /**
     * FR-03b: the status bar is not one bar. Read out of the device's SystemUI
     * (`reverse/SystemUI-device.apk`), three of them carry their own icon strip:
     *
     *     status_bar          system_icons               the home screen / in-app bar  (attached first)
     *     keyguard_status_bar system_icons               the lock screen
     *     combined_qs_header  shade_header_system_icons  the pulled-down shade's header
     *
     * The latter two live in the `NotificationShade` window and draw their own stock icons over the
     * element, which is why the lock screen and the shade looked untouched. Each gets a slot: its own
     * element and its own hiding pass, on the same rule as the main bar - never hide a strip the
     * element is not drawing in.
     */
    /** One-shot log gates, so a repeated pass cannot spam the log (see [LogOnce]). */
    private val logOnce = LogOnce()

    private inner class ExtraBar(
        val name: String,
        val center: Boolean = true,
        /** Identity that owns this surface's [DuoStockHold] claim (a new one per live slot). */
        val stockOwner: Any = Any()
    ) {
        var container: ViewGroup? = null

        /** The strip whose stock icons this slot hides (may differ from the element parent). */
        var stockContainer: ViewGroup? = null

        /** What the element's size is capped by, and what it is centred in when [center]. */
        var bar: View? = null
        var element: DuoElement? = null

        /** The inner-icon view for this bar, present only while the split layout is on. */
        var indicators: DuoElement? = null

        /**
         * The stock kinds the live element on this surface actually draws but does not replace
         * permanently (the middle airplane on Rive). Recomputed in [render] and on a fresh ready pass.
         */
        var owned: Set<StockIconKind> = emptySet()

        /**
         * The slot width to draw at. It is the width pinned for the main bar at attach — one size for
         * every bar — falling back to this bar's own measurement only when the main bar captured none.
         */
        var basePx = 0
        val stock = StockIconHider(dualSimKeepKeys, surfaceForSlot(name).wire)

        /**
         * True when this slot is the QS cluster (`quick_qs_status_icons`). Its stock icons are two
         * named views, not "every child of the strip", and the element is anchored to the battery's
         * end instead of being centred in the cluster.
         */
        var qsCluster = false

        /** The QS cluster's stock views, hidden on ready and restored with [stock]. */
        var stockStatusIcons: View? = null
        var stockBattery: View? = null
    }

    /**
     * FR-03b: called as each icon view is added to a status icon container (hooked at
     * `StatusIconContainer.addView`).
     *
     * Hiding on a layout pass is not enough on the shade header: the ROM repopulates `statusIcons`
     * *after* the pass, so the icons came straight back. This hides each one at the moment it arrives,
     * which is the only moment the ROM cannot undo.
     *
     * An add never clears a tripped guard: the ROM repopulates the strip after every hide pass, so
     * re-adds are part of the loop. While tripped, a newly added icon is left alone.
     */
    fun onStatusIconAdded(view: View) {
        try {
            if (view === element?.ui || view === indicators?.ui ||
                extras.any { it.element?.ui === view || it.indicators?.ui === view }
            ) return
            // A tripped host is backed off: never hide a fresh icon from inside the repopulate loop.
            if (thrashTripped) return
            var parent: View? = view.parent as? View
            while (parent != null) {
                val extra = extras.firstOrNull { it.container === parent }
                if (parent === host || parent === hideStrip || extra != null) {
                    val container = parent
                    val owner = extra?.stock ?: hider
                    // R32: a battery that arrives on a managed row is held from birth, before (and
                    // independently of) the ready/box decision below. This is the vendor re-inflate
                    // path; the hold never runs on the Rive view.
                    if (StockIconKey.kindOf(view) == StockIconKind.BATTERY) {
                        if (extra != null) {
                            extra.stockBattery = view
                            runCatching { DuoStockHold.hold(view, extra.stockOwner) }
                        } else {
                            mainStockBattery = view
                            runCatching { DuoStockHold.hold(view, this) }
                        }
                    }
                    // Never hide the last stock icon over an element that is not drawing in this very
                    // container: the ROM can add an icon before Rive binds or while the slot is being
                    // rebuilt, and hiding then leaves a blank status bar.
                    val drawing = if (extra != null) extra.element else element
                    // Hide only behind a proven box; a pending (not-shown) bar keeps its stock icon.
                    val ready = drawing != null && drawing.isReady &&
                        BoxProofCollector.prove(
                            drawing.ui,
                            drawing.ui.parent === container,
                            extra?.name ?: "main"
                        ).ok
                    if (!ready) {
                        logOnce.once("not-ready:${view.javaClass.simpleName}:${container.javaClass.simpleName}") {
                            L.i("keeping a status icon until Duo draws: ${view.javaClass.simpleName} in " +
                                    "${container.javaClass.simpleName}")
                        }
                        return
                    }
                    logOnce.once("added:${view.javaClass.simpleName}") {
                        L.i("hiding a status icon as it arrives: ${view.javaClass.simpleName} in " +
                                "${container.javaClass.simpleName}")
                    }
                    // FR-08b/A4: hide by stable key. "Hide all" keeps the legacy all-or-nothing
                    // behaviour; per-icon mode hides the replaced icons plus exactly the user's keys.
                    try {
                        hideArrivedIcon(view, container, owner, extra?.owned ?: ownedMain)
                    } catch (t: Throwable) {
                        L.w("icon hide: ${t.javaClass.simpleName}: ${t.message}")
                        // A partial hide must not leave a hole: put this container's stock views back.
                        logOnce.once("restore:icon-hide-failure") {
                            L.w("icon hide failed - restoring this container's stock icons")
                        }
                        try {
                            owner.restore()
                        } catch (r: Throwable) {
                            L.w("icon restore after hide failure: ${r.javaClass.simpleName}: ${r.message}")
                        }
                    }
                    return
                }
                parent = parent.parent as? View
            }
            logOnce.once("unmanaged:${view.javaClass.simpleName}") {
                L.i("status icon arrived in an unmanaged container: ${view.javaClass.simpleName} " +
                        "parent=${(view.parent as? View)?.javaClass?.simpleName}")
            }
        } catch (t: Throwable) {
            L.w("icon added: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Hides one icon that arrived after the last hiding pass. The same stable key the inventory
     * publishes decides it, so `id:mobile_combo#2` means the second SIM here as well. Ignored views
     * (Duo, containers, inner signal parts, status dots) are always left alone, and the battery is
     * kept laid out as the overlay anchor instead of being GONE.
     */
    private fun hideArrivedIcon(
        view: View,
        container: View,
        owner: StockIconHider,
        owned: Set<StockIconKind>
    ) {
        if (StockIconKey.isIgnored(view)) return
        val kind = StockIconKey.kindOf(view)
        val entry = StockIconKey.find(container, view)
        val hide = when {
            // Legacy "hide all" still hides every stock icon, but never a container added to the bar.
            settings.hideOtherIcons -> kind != StockIconKind.IGNORED || view !is ViewGroup
            kind.replaced -> true
            // An owned airplane is hidden only while this surface's live renderer draws it; Canvas
            // owns nothing, so an arriving airplane stays visible there.
            kind in owned -> true
            entry != null -> entry.key in hiddenStockKeys
            else -> false
        }
        if (!hide) {
            logOnce.once("kept:${view.javaClass.simpleName}") {
                L.i("keeping a status icon: ${view.javaClass.simpleName} - FR-08b")
            }
            return
        }
        if (kind == StockIconKind.BATTERY || entry?.kind == StockIconKind.BATTERY) {
            owner.hideKeepLayout(view)
        } else {
            owner.hide(view)
        }
    }

    private val extras = ArrayList<ExtraBar>()

    /**
     * The stock battery held for the home surface, resolved at attach (before the element is ready) and
     * re-resolved on every hide pass. The hold is owned by this host instance.
     */
    private var mainStockBattery: View? = null

    /** One hold owner per extra surface name, used before the surface's slot exists. */
    private val birthStockOwners = HashMap<String, Any>()

    /** The battery currently held for each extra surface name, so a re-inflate swaps it cleanly. */
    private val surfaceStockBatteries = HashMap<String, View>()

    /**
     * R33: the proven v3 row route for the shade-window rows, one hider per surface. Its ignore list is
     * applied at birth, independent of VISIBLE/isShown/box-ready, kept for the row's life, reasserted on
     * a vendor reset and released on teardown. A per-surface hider keeps its own tracked slots so it
     * never removes a slot another surface (or the v3 engine) added, and can be released alone.
     */
    private val rowHiders = HashMap<String, IosV3ViewHider>()

    /** The row that owns each shade-window surface, so a layout pass can reassert without rediscovery. */
    private val birthRows = LinkedHashMap<String, ViewGroup>()

    /** The v3 surface the row hide was applied for, kept beside [birthRows]. */
    private val birthRowSurfaces = HashMap<String, IosV3Surface>()

    /**
     * R32b: the window and header instance the birth rows were discovered in. A repeat call with the
     * same window and header is O(1); only a window/header replacement triggers another
     * [IosV3RowDiscovery.rows] walk. This is what keeps the 500 ms shade layout tick from walking the
     * measured 3,125-view shade window.
     */
    private var birthWindow: View? = null
    private var birthHeader: View? = null
    private var birthWindowScanned = false

    /** R32b test counters: how often the window was discovered and how often a row hide really ran. */
    internal var shadeRowDiscoveryCount: Int = 0
        private set
    internal var shadeRowHideApplyCount: Int = 0
        private set

    /** R32b test counter: how many times a new panel visibility actually wrote alpha/render state. */
    internal var panelApplyWritesForTest: Int = 0
        private set

    /** The last visibility/keyguard target actually written by [applyPanelMode]. */
    private var appliedVisibility: PanelVisibility? = null
    private var appliedKeyguardTarget: Boolean? = null

    /**
     * The shade/QS cluster the current shade slot draws in. The OnePlus simple-header and split-header
     * hooks can both fire for the same view (and the generic header fallback may follow), so an attach
     * is keyed by the cluster's identity instead of the number of callbacks.
     */
    /**
     * Fallback owner used only before SystemUI's panel state arrives. Once [panelOwner] is known it
     * is authoritative; this field remains for boot/attach ordering and the older ROM path.
     */
    private var shadeOpen = false

    /** Last owner logged, so the next device log shows the actual QS<->shade transitions. */
    private var lastSurfaceOwner: String? = null

    /**
     * Authoritative surface state from SystemUI's panel expansion callbacks. Route attaches are only
     * layout timing; the panel state is what actually says QS vs notification shade vs collapsed.
     */
    private var panelStateKnown = false
    private var panelOwner: String? = null

    /** Latest expansion fraction from the per-panel callback; null until that callback arrives. */
    private var panelFraction: Float? = null

    /** Single-owner phase; only [PanelSingleOwner] moves it. */
    private var panelMode = PanelMode.COLLAPSED
    private var appliedPanelMode: PanelMode? = null
    private var appliedPanelOwner: String? = null

    /** Last requested main-bar visibility, re-applied to a newly created split indicator. */
    private var mainBarVisible = true

    private val guard = DuoGuard(context)
    private val rom = RomResolver.resolve(context)

    /**
     * R12: the dual-SIM composite is one CELLULAR view holding both SIM rows, so hiding it as the
     * replaced cellular icon would remove both rows. Its stable `id:` keys are kept on every hider.
     */
    private val dualSimKeepKeys = rom.dualSimCompositeIds.map { "id:${it.lowercase()}" }.toSet()

    /** Resolves the strip and the element's parent view from the tree; see [ContainerFinder]. */
    private val finder = ContainerFinder(context, rom, logOnce)
    private var settings = ModuleSettings.DEFAULT
    /** The stage the live element was attached with; extra bars reuse it instead of re-reading. */
    internal var appliedStage: Int = DuoGuard.OFF
    /** The drawing the main element was created with; a live change rebuilds the element. */
    private var appliedDesignStyle = DuoPrefs.normalizeDesignStyle(settings.designStyle)
    /** The engine the main element was created with (auto/rive/canvas). */
    private var appliedEngineMode = DuoPrefs.normalizeEngine(settings.engineMode)
    /** The size the main element was created with, in the same physical percent [SlotGeometry] captured. */
    private var appliedSizePercent = settings.sizePercent
    /** A live change that needs a fresh element; consumed by [rebuildForLiveSettings]. */
    private var pendingRebuild = LiveRebuild.NONE

    /**
     * A live rebuild tore the old element down with `restoreStock = false`, so the old hider still owns
     * the icons it hid. The fresh element's first ready pass must restore that state before hiding with
     * the current mode/keys, or a simultaneous hide-mode change could only hide and never un-hide.
     */
    private var rebuiltAwaitingHideReset = false

    /**
     * The exact status icons the user selected in the per-icon list (A4), as stable
     * [StockIconKey] keys. Kept in step with the settings so an arrival, a layout pass and the
     * settings screen all agree on which view a key names. Empty means "only the replaced icons".
     */
    private var hiddenStockKeys: Set<String> =
        DuoPrefs.parseHiddenStockIcons(ModuleSettings.DEFAULT.hiddenStockIcons).toSet()

    /**
     * R27: the stock kinds the main surface's live element actually draws (the middle airplane on
     * Rive). Tracked so a renderer swap/fallback can restore the stock airplane, and a live Rive can
     * hide it again, without re-hiding on every frame.
     */
    private var ownedMain: Set<StockIconKind> = emptySet()

    /**
     * R27: true once a hide pass ran with the airplane in an owned set. Tracked separately from
     * [ownedMain] because a settings apply clears the owned sets; the stale-hide guard must still know
     * the stock airplane may be hidden, even when the tracked set is already empty.
     */
    private var airplaneOwnedHide: Boolean = false

    /** The last middle occupant rendered, so ownership can be recomputed outside [render]. */
    private var lastMiddleMode: Int = DuoMapping.MIDDLE_OFF

    /** Last inventory JSON sent to the app, so a layout pass cannot re-broadcast the same list (A4). */
    private var lastStockIconJson: String? = null
    private var lastStockPublishAt = 0L

    /** Size and position maths; owns the size/slot base captured once at attach (FR-03/17). */
    private val geometry = SlotGeometry(context, rom)

    /** Hides and restores the stock views (FR-08/21); owns their remembered original state. */
    private val hider = StockIconHider(dualSimKeepKeys, StatusSurface.HOME.wire)

    /**
     * IOS-LAG: backoff for the proven Duo 0x0 suppress/restore loop. The owner's CPH2747 dump has 362
     * "Duo box: 0x0 on reapply - restoring stock icons" lines from repeated layout passes. Once this
     * trips, nothing is hidden or restored until a real change resets it ([resetThrash]).
     */
    private val thrash = ThrashGuard()
    private var thrashTripped = false

    /**
     * PART C: true while every element view is intentionally off the display (screen off/AOD). The bar
     * still fires layout passes there, so a 0x0 box must not count as a suppress/restore loop and the
     * stock icons must not be restored: the hiding is intentional, not a failure.
     */
    private var elementsHidden = false

    /** One queued re-hide after the views come back; never post a second one while it is pending. */
    private var rehidePosted = false
    private val rehideRunnable = Runnable {
        rehidePosted = false
        if (elementsHidden) return@Runnable
        try {
            reapplyHiding()
        } catch (t: Throwable) {
            L.w("rehide: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Restyles the status-bar clock and remembers its original so switching off restores it. */
    private val clock = ClockFontController(context, rom)

    /** Ring and detached-icon gestures are independent while split mode is on. */
    private val ringGestures = ElementGestures(context) { handleDownloadRingTap() }
    private val indicatorGestures = ElementGestures(context)
    private var downloadTapActive = false
    private var onDownloadRingTap: (() -> Unit)? = null
    private var touchPart: DuoPart? = null

    /** Per-view 20 % charge shake, so a second trigger cancels the first cleanly. */
    private val shakes = WeakHashMap<View, Animator>()

    /**
     * The right-seat translations, keyed by the view that owns the translation.
     *
     * A right-seat translation is only valid for the (container width, child left) pair it was computed
     * from. The first attach sees the pre-hide/pre-layout pair, so hiding the stock icons moves both
     * numbers and the old translation points past the window.
     * Ownership is the view, not the container: two views may live in one container, and each needs its
     * own stale check/listener. It never resizes or reparents the view (C2).
     */
    private val seats = HashMap<View, SeatTarget>()

    /** Views whose stale seat arrived while holding/shaking owned translationX; flushed afterwards. */
    private val seatDirty = LinkedHashSet<View>()

    private inner class SeatTarget(
        val view: View,
        val container: ViewGroup,
        var windowRoot: View?,
        var side: Int,
        var offsetDp: Int,
        var center: Boolean,
        var burnIn: Boolean,
        var holdPx: Int,
        var clipRight: Int,
        var stamp: SeatStamp
    ) {
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            onSeatLayout(this)
        }
    }

    val duo: DuoElement? get() = element

    fun eventEnabled(type: LiveEventType): Boolean {
        val bit = when (type) {
            LiveEventType.ALARM -> DuoPrefs.EVENT_ALARM
            LiveEventType.FLASHLIGHT -> DuoPrefs.EVENT_FLASHLIGHT
            LiveEventType.SCREENSHOT -> DuoPrefs.EVENT_SCREENSHOT
            LiveEventType.MIC -> DuoPrefs.EVENT_MIC
            LiveEventType.LOCATION -> DuoPrefs.EVENT_LOCATION
            LiveEventType.VOLUME -> DuoPrefs.EVENT_VOLUME
            LiveEventType.UNLOCK -> DuoPrefs.EVENT_UNLOCK
            LiveEventType.CALL -> DuoPrefs.EVENT_CALL
        }
        return DuoPrefs.eventEnabled(settings.eventMask, bit)
    }

    /** Which occupant the middle of the ring shows: "auto", "wifi", "cell" or "percent". */
    val middleSlot: String get() = settings.middleSlot

    /** The ring and, when split, the icon cluster, on every bar. */
    private fun allElements(): List<DuoElement> =
        listOfNotNull(element, indicators) + extras.flatMap { listOfNotNull(it.element, it.indicators) }

    /**
     * R27-A1: the surface root whose tint [element] should follow - the home root for the main pair,
     * the slot's own surface root for an extra bar, null when the surface has no registered root.
     */
    internal fun tintProbeFor(element: DuoElement): View? {
        if (element === this.element || element === indicators) {
            return surfaces.root(StatusSurface.HOME) as? View
        }
        for (slot in extras) {
            if (slot.element === element || slot.indicators === element) {
                return surfaces.root(surfaceForSlot(slot.name)) as? View
            }
        }
        return null
    }

    /** R27-A1: force-seeds every registered surface (the panel edge can change the shade/QS tint). */
    internal fun reseedSurfaceTints() {
        BarTint.reseedRegisteredSurfaces()
    }

    /** Views this module added, so a hiding pass never treats them as stock icons. */
    private fun ourViews(): List<View> = allElements().map { it.ui } + listOfNotNull(ringSpacer)

    /** The ring is pinned to the status-bar centre whenever Camera/Compact asks for it, split or not. */
    private fun ringLocked(): Boolean = settings.ringLocked()

    /**
     * Where the icon cluster is added. Locked mode keeps it in the strip, so it still slides with the
     * clock; the ring is the view that leaves. Overlay mode has no strip slot, so the cluster stays
     * with the ring's frame and is anchored on the battery as before.
     */
    private fun clusterHome(): ViewGroup? = when {
        ringLocked() && !overlay -> hideStrip ?: flowHost ?: host
        else -> host
    }

    /** Pushes a snapshot at every element that is drawing, in every bar. */
    fun render(v: DuoVisual, fgFor: ((DuoElement) -> Int)? = null) {
        lastMiddleMode = v.middleMode
        if (v.middleMode != laidOutMiddle) {
            laidOutMiddle = v.middleMode
            // Margins only. A full relayout here would re-seat a centered ring, and resizing the Rive
            // view is what used to take System UI down. The icon's padding is a margin, not a new size.
            applyMiddleSlotSpace()
            syncIndicators()
            for (slot in extras) syncExtraIndicators(slot)
        }
        // R27: the stock airplane is hidden only while the live renderer on a surface draws the middle
        // airplane. When ownership changes (Rive <-> Canvas, airplane on/off) restore and reapply once.
        refreshOwnedHiding()
        for (target in allElements()) {
            try {
                target.render(visualForElement(v, target, fgFor))
            } catch (t: Throwable) {
                L.w("render: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** The live elements of one surface: the main pair, or an extra slot's pair. */
    private fun elementsForSurface(slot: ExtraBar?): List<DuoElement> =
        if (slot == null) {
            listOfNotNull(element, indicators)
        } else {
            listOfNotNull(slot.element, slot.indicators)
        }

    /** True when the live element on [slot]'s surface (main when null) draws the middle airplane. */
    private fun drawsMiddleAirplaneForSurface(slot: ExtraBar?): Boolean =
        surfaceDrawsMiddleAirplane(elementsForSurface(slot))

    /**
     * Recomputes each surface's owned stock kinds and re-applies hiding when the set actually changes.
     * Returns true when a restore/reapply ran. Never hides over a non-ready element: it restores the
     * stock icons instead, so a fallback cannot leave a blank indicator.
     *
     * A render that no longer shows the middle airplane always restores the stock airplane, even when
     * the tracked owned set is already empty: a settings apply may have cleared the set without a
     * restore, and the stale hide must not outlive the setting.
     */
    private fun refreshOwnedHiding(): Boolean {
        val previouslyOwned = airplaneOwnedHide
        val changed = updateOwnedKinds()
        val staleAirplane = lastMiddleMode != SignalMapping.MIDDLE_AIRPLANE &&
            (previouslyOwned || StockIconKind.AIRPLANE in ownedMain ||
                extras.any { StockIconKind.AIRPLANE in it.owned })
        if (!changed && !staleAirplane) return false
        // Mirror the proven hide-mode path: put back everything this host hid, then run the pass with
        // the new owned sets. A Canvas element owns nothing, so the stock airplane comes back.
        hider.restore()
        extras.forEach { it.stock.restore() }
        airplaneOwnedHide = false
        if (element?.isReady == true) reapplyHiding()
        airplaneOwnedHide = StockIconKind.AIRPLANE in ownedMain ||
            extras.any { StockIconKind.AIRPLANE in it.owned }
        publishStockIcons()
        return true
    }

    /** Updates the tracked owned sets; true when any surface's set changed. */
    private fun updateOwnedKinds(): Boolean {
        val main = ownedStockKinds(lastMiddleMode, drawsMiddleAirplaneForSurface(null))
        var changed = main != ownedMain
        ownedMain = main
        for (slot in extras) {
            val next = ownedStockKinds(lastMiddleMode, drawsMiddleAirplaneForSurface(slot))
            if (next != slot.owned) {
                slot.owned = next
                changed = true
            }
        }
        return changed
    }

    /**
     * FR-03b: puts the element into one of the *other* status bars - the keyguard's, or the shade
     * header's. [stripId] is the id of that bar's icon strip, measured from the device's SystemUI:
     * `system_icons` for the keyguard bar, `shade_header_system_icons` for the shade header.
     *
     * Only ever runs after the main bar is live, on the same rule as the main bar: never hide a strip
     * the element is not drawing in. If anything fails, that bar keeps its stock icons.
     */
    fun attachExtra(name: String, root: View, stripId: String): Boolean {
        val existing = extras.firstOrNull { it.name == name }
        if (existing != null) {
            // A live element is never dropped or rebuilt: a shade layout pass can resolve a different
            // container while the view is still attached to its previous (live) parent in this same
            // window. Adopt that parent instead of recreating the element (which would re-import Rive).
            // A view left in the old rotation window is not live here and must be dropped.
            val ui = existing.element?.ui
            val liveParent = ui?.parent as? ViewGroup
            val window = root.rootView
            // R32b: the keyguard strip is the same live instance on an idle layout tick. Resolving the
            // id with findViewById would walk the whole shade window for nothing; keep the already-held
            // battery and re-seat only.
            val pinnedNow = geometry.slotBasePx
            val fastSizeChanged = pinnedNow > 0 && existing.basePx != pinnedNow
            val stockStillLive = existing.stockContainer?.let {
                it.isAttachedToWindow && it.rootView === window
            } == true
            if (!fastSizeChanged && stockStillLive && ui != null && liveParent != null &&
                slotSharesWindow(ui.isAttachedToWindow, ui.rootView, window)
            ) {
                existing.container = liveParent
                holdSurfaceStock(name, existing.stockContainer, existing.stockBattery)
                applyExtraLayout(existing)
                syncExtraIndicators(existing)
                return true
            }
            val id = RomResources.id(context, rom, stripId)
            val resolved = if (id != 0) root.findViewById<View>(id) as? ViewGroup else null
            val stillCurrent = ui != null && liveParent != null &&
                slotSharesWindow(ui.isAttachedToWindow, ui.rootView, window) &&
                // R4/A2: a re-inflated keyguard strip in another parent is a new surface. Keeping the
                // old element there would hide the new bar while drawing in the dead container.
                (resolved == null || isDescendantOf(resolved, liveParent))
            // M15: one size owner. A rotation can re-pin the main bar's width while this extra is
            // reused in the same window; rebuilding is safe, resizing the live view is not (C2).
            val pinned = geometry.slotBasePx
            val sizeOwnerChanged = pinned > 0 && existing.basePx != pinned
            if (stillCurrent && !sizeOwnerChanged) {
                existing.container = liveParent
                if (resolved != null) {
                    existing.bar = finder.findBar(resolved) ?: resolved
                    // The strip can be re-inflated inside the same parent: it is a new stock target
                    // even though the element survives. Re-point the hider before the next pass.
                    if (existing.stockContainer !== resolved) {
                        existing.stockContainer = resolved
                        try {
                            hideSlotStock(existing, resolved, ui)
                        } catch (t: Throwable) {
                            L.w("$name re-hide: ${t.javaClass.simpleName}: ${t.message}")
                        }
                    }
                }
                holdSurfaceStock(name, resolved ?: existing.stockContainer, existing.stockBattery)
                applyExtraLayout(existing)
                syncExtraIndicators(existing)
                logOnce.once("reuse:$name:${System.identityHashCode(liveParent)}") {
                    L.i("$name reuse attached slot parent=${liveParent.javaClass.simpleName}")
                }
                return true
            }
            // Detached, in the old rotation window, its bar moved to another parent, or the main size
            // owner changed: only in those cases may the slot be dropped and rebuilt once in this window.
            if (sizeOwnerChanged) {
                L.i("$name size owner changed (${existing.basePx} -> $pinned) - rebuilding")
            } else {
                L.i("$name dropping stale slot from another parent/window")
            }
            dropSlot(existing)
        }
        if (element == null) return false
        return try {
            val stage = appliedStage
            if (stage == DuoGuard.OFF) return false
            val id = RomResources.id(context, rom, stripId)
            if (id == 0) {
                L.w("$name: no id for $stripId - leaving its stock icons")
                return false
            }
            val found = root.findViewById<View>(id)
            if (found == null) {
                logOnce.once("missing:$name") {
                    L.i("$name: $stripId not in this window yet (id=$id) - waiting for it to be inflated")
                }
                return false
            }
            val target = found as? ViewGroup ?: return false
            if (target === host) return true // same strip as the main bar: nothing extra to do
            // R27-A1: the keyguard/shade strip is its own surface; record and seed it from the stock
            // icons it actually contains, so this bar never borrows the home bar's tint.
            adoptSurfaceIfMissing(surfaceForSlot(name), target)
            // R32: hold the keyguard battery at birth. The keyguard row may be INVISIBLE at attach, so
            // this must not wait for `isReady`, a proven box or a visible row. The same pass re-asserts
            // an existing hold when the strip is re-inflated.
            holdSurfaceStock(name, target)
            // One Duo per surface: the main element may already draw here, or another slot may own this
            // keyguard/shade strip under a different name. Reuse it instead of adding a second element.
            if (target === hideStrip || element?.ui?.parent === target) {
                logOnce.once("same-surface:$name:${System.identityHashCode(target)}") {
                    L.i("$name: main Duo already draws on ${target.javaClass.simpleName} - " +
                        "not adding a second")
                }
                return true
            }
            liveSlotIn(target)?.let { owner ->
                logOnce.once("live-slot:$name:${System.identityHashCode(target)}") {
                    L.i("$name: live slot ${owner.name} already on ${target.javaClass.simpleName} - " +
                        "not adding a second")
                }
                adoptLiveSlot(owner, target)
                return true
            }
            if (!containerUsable(target)) {
                logOnce.once("not-ready:$name") {
                    L.i("$name: $stripId is not laid out or not attached yet (id=$id) - waiting")
                }
                return false
            }
            // Centre on the *bar*, not the window it lives in: the shade window is the whole screen, so
            // centring on it put the element 1300 px down the lock screen (measured).
            val bar = finder.findBar(target) ?: target
            // HyperOS's keyguard strip is a `MiuiStatusBatteryContainer`, which lays out only its own
            // children (C7): draw in the nearest plain frame instead, while the stock strip is hidden.
            val elementParent = finder.chooseElementParent(target, root)
            if (elementParent === host) return true // same container as the main element
            logOnce.once("layout:$name:${System.identityHashCode(elementParent)}") {
                L.i(
                    "$name layout: stock=${target.javaClass.simpleName}" +
                        "[${target.width} x ${target.height}] " +
                        "parent=${elementParent.javaClass.simpleName} " +
                        "overlay=${elementParent !== target}"
                )
            }
            attachInto(
                name, elementParent, bar, center = true, elementRoot = root, stage = stage,
                logClass = bar.javaClass.simpleName, stockTarget = target
            )
        } catch (t: Throwable) {
            L.e("$name attach: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * Whether [cluster] is the real shade header, not the QS surface. The measured CPH2747 has two
     * wide `quick_qs_status_icons` clusters (QS 297x56 and shade 297x101); the shade one is under
     * `header_container`. On a ROM without that id, keep the old source/dimension rule.
     */
    private fun isShadeSurface(cluster: ViewGroup, source: String?): Boolean {
        // The split shade controller hands over the wide QS cluster (297x56), not the shade
        // header. On a ROM without `header_container`, dimensions alone would misname it as
        // "shade header" and hide the QS copy.
        if (source == "OplusSplitShade") return false
        val id = RomResources.id(context, rom, "header_container")
        if (id != 0) return finder.hasAncestorId(cluster, id)
        return source != "OplusQSSimpleHeader" && shadeSlotName(source, cluster) == "shade header"
    }

    /**
     * FR-03b, the shade header. It is not in the shade window's tree at all - `ShadeHeaderController`
     * builds it - so it is handed over directly by the hook instead of being searched for.
     *
     * The QS cluster is found in [window], not in [header]: the measured CPH2747 tree (2026-10-27) has
     * a second `quick_qs_status_icons` inside `split_shade_status_bar` that stays 0x0/GONE, while the
     * drawn one is under `qs_frame`/`header_container`. [header] remains what the non-QS fallback
     * (`shade_header_system_icons`, the parent of `statusIcons`) is resolved from.
     */
    fun attachShadeHeader(header: View, window: View? = null): Boolean {
        // The whole path is guarded: it runs from a SystemUI lifecycle callback (the header controller's
        // constructor, a ViewStub inflate, a shade layout pass), so anything it throws would surface in
        // SystemUI itself, not here. A failure returns false and leaves the stock header untouched -
        // never a half-attached extra bar (FR-21).
        return try {
            // R33: create the shade-window row elements (QS root and shade header) from birth first.
            // R32b: the header instance is the birth marker, so the 500 ms re-attach of the same header
            // is O(1) and only a genuinely new header rescans the window.
            window?.let { ensureShadeRowsBirth(it, marker = header) }
            // R32b: an idle shade pass with the same window/header and every born row live needs no
            // cluster search (which would walk the whole 3,125-view window) and no re-seat writes.
            if (panelStateKnown && window != null && shadeBirthSettled(window, header)) return true
            val already = extras.firstOrNull { it.name == "shade header" }
            if (already != null && slotElementAttached(already, already.container)) {
                holdSurfaceStock("shade header", already.stockContainer ?: already.container, already.stockBattery)
                // A reused slot is not re-laid out by the attach path; re-seat it so a host layout that
                // changed the container width or the child left cannot leave the stale right seat.
                applyExtraLayout(already)
                return true
            }
            // Never remove/reparent a live Duo from a layout/hook callback. Ownership is checked
            // against the *resolved* container below; a live QS slot must not block the real shade
            // header (the boot-time split header can be the QS surface).
            val cluster = window?.let { finder.findVisibleQuickQsCluster(it) }
            if (cluster is ViewGroup) {
                ShadeProbe.logOnce(
                    "shadeProbe:reResolve:${ShadeProbe.key(cluster)}",
                    "shadeProbe reResolve: visible cluster ${ShadeProbe.describe(cluster)}"
                )
                // R33: a tall/narrow cluster is the QS surface. It must own a persistent element and
                // its stock hide from birth; skipping it left slow QS with stock icons and no ring.
                if (cluster.width < cluster.height) {
                    logOnce.once("shadeNarrow:${System.identityHashCode(cluster)}") {
                        L.i("shade route attaching the narrow QS cluster " +
                            "(${cluster.width}x${cluster.height}) and waiting for the wide shade cluster")
                    }
                    // The QS surface is defined even when the header route only sees it: this is the
                    // explicit QS root R4/D8 says the old code never had.
                    adoptSurfaceRoot(StatusSurface.QS, cluster, cluster.isAttachedToWindow)
                    // R32: the QS root exists here even before the header is ready; hold its battery
                    // from birth regardless of the row's visibility.
                    holdSurfaceStock("qs header", cluster)
                    // R33: the QS row's Wi-Fi/mobile ignored-slot hide is applied at birth too.
                    applyRowHide("qs header", cluster)
                    if (element != null && extras.none { it.name == "qs header" }) {
                        runCatching {
                            attachShadeSlot(
                                cluster, cluster, battery = null, source = "header-qs",
                                slotName = "qs header", birth = true
                            )
                        }
                    }
                    markSurface("qs header")
                    scheduleShadeRetry(header, window)
                    return false
                }
                val attached = attachGenericShadeCluster(cluster, header)
                if (!attached) scheduleShadeRetry(header, window)
                return attached
            }
            val area = finder.findShadeIconsArea(header)
            if (area == null) {
                logOnce.once("missing:shade header") {
                    L.w("shade header: no icon area found in ${header.javaClass.simpleName}")
                }
                scheduleShadeRetry(header, window)
                return false
            }
            val quick = finder.isQuickQsCluster(area)
            adoptSurfaceRoot(StatusSurface.SHADE_HEADER, area, area.isAttachedToWindow)
            // R32: hold the shade header's battery as soon as the header area is resolved. The area
            // (and its row) can still be INVISIBLE/0x0 here; the hold must not wait for the expansion.
            holdSurfaceStock("shade header", area)
            // R33: the shade row's Wi-Fi/mobile ignored-slot hide is applied at birth too.
            applyRowHide("shade header", area)
            var previous = extras.firstOrNull { it.name == "shade header" }
            if (previous != null && previous.container === area) {
                val slot = previous
                val pinned = geometry.slotBasePx
                if (pinned > 0 && slot.basePx != pinned) {
                    // M15: the main bar re-pinned its width; rebuild instead of resizing this view (C2).
                    L.i("shade header size owner changed (${slot.basePx} -> $pinned) - rebuilding")
                    dropSlot(slot)
                    previous = null
                } else if (slotElementAttached(slot, area)) {
                    clearShadeRetry()
                    markSurface("shade header")
                    return true
                } else {
                    dropSlot(slot)
                    previous = null
                }
            }
            // Measured on the CPH2747: `quick_qs_status_icons` is 0x0 until the shade expands. R33:
            // the element is created at birth even while the row is hidden; only an actually detached
            // area defers. The birth attach is independent of VISIBLE/isShown/box-ready.
            if (!shadeClusterReady(area.width, area.visibility, area.isAttachedToWindow, area.isShown) &&
                !birthClusterReady(area)
            ) {
                ShadeProbe.log(
                    "shadeProbe retry: shade icon area not usable " +
                        "(${ShadeProbe.describe(area)}) - waiting for the shade to expand"
                )
                scheduleShadeRetry(header, window)
                return false
            }
            // R33: a tall/narrow cluster is the QS surface. It must still get its own persistent
            // element from birth (the old skip left the QS root to a vendor hook, so slow QS showed
            // stock icons and no ring). Keep retrying for the wide shade header, but never skip the
            // QS row.
            if (area.width in 1 until area.height) {
                ShadeProbe.log(
                    "shadeProbe generic: header cluster is narrow " +
                        "(${ShadeProbe.describe(area)}) - attaching the QS row and waiting for the wide shade"
                )
                adoptSurfaceRoot(StatusSurface.QS, area, area.isAttachedToWindow)
                holdSurfaceStock("qs header", area)
                applyRowHide("qs header", area)
                if (element != null && extras.none { it.name == "qs header" }) {
                    runCatching {
                        attachShadeSlot(
                            area, header, battery = null, source = "generic-qs",
                            slotName = "qs header", birth = true
                        )
                    }
                }
                markSurface("qs header")
                scheduleShadeRetry(header, window)
                return false
            }
            if (element == null) {
                ShadeProbe.log("shadeProbe generic: main bar not attached yet - waiting")
                scheduleShadeRetry(header, window)
                return false
            }
            // The resolved area may change inside the same shade window (header re-inflation). Reuse
            // the attached slot there instead of replacing it; only a stale view from the old window
            // or a detached one is dropped before the one new surface is created below.
            if (previous != null) {
                val ui = previous.element?.ui
                val liveParent = ui?.parent as? ViewGroup
                val pinned = geometry.slotBasePx
                val sizeOwnerChanged = pinned > 0 && previous.basePx != pinned
                if (!sizeOwnerChanged && ui != null && liveParent != null &&
                    slotSharesWindow(ui.isAttachedToWindow, ui.rootView, area.rootView)
                ) {
                    previous.container = liveParent
                    previous.bar = header
                    applyExtraLayout(previous)
                    syncExtraIndicators(previous)
                    clearShadeRetry()
                    markSurface("shade header")
                    logOnce.once("reuse:shade header:${System.identityHashCode(liveParent)}") {
                        L.i("shade header reuse attached slot parent=${liveParent.javaClass.simpleName}")
                    }
                    return true
                }
                L.i("shade header dropping stale slot before one replacement")
                dropSlot(previous)
                previous = null
            }
            // Centred on the header, not the icon area: the area is a 0x0 strip at the header's end
            // (measured - it is laid out later), and the header is what has a real height to cap against.
            val attached = replaceSlot(previous) {
                attachExtraView(
                    "shade header", area, header, center = false, qsCluster = quick, birth = true
                )
            }
            if (attached) {
                clearShadeRetry()
                markSurface("shade header")
            } else {
                scheduleShadeRetry(header, window)
            }
            attached
        } catch (t: Throwable) {
            L.e("shade header attach: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * A panel expansion is a new attach event: reset the bounded retry and schedule it again.
     *
     * The shade header is not shown until the panel expands, so a retry started at boot is already
     * expired by the first open. Re-arming here gives that first open the same 3 s window a later
     * settings apply used to get by accident.
     */
    fun rearmShadeAttach(header: View, window: View?) {
        clearShadeRetry()
        scheduleShadeRetry(header, window)
        // R33: every open re-runs the birth pass, so a row that was rebuilt while collapsed gets its
        // element/hide again without waiting for a layout callback. R32b: the header identity keeps the
        // same-window/same-header rearm from invalidating the cache or walking the window again.
        window?.let { ensureShadeRowsBirth(it, marker = header) }
    }

    /**
     * Window-only route: resolves the laid-out QS cluster from the shade window when the vendor header
     * controller has not produced a header yet (the live enable-from-off path runs after the vendor
     * `onInit`, so the cluster is already in the window). Never falls back to the header search here.
     */
    fun attachShadeWindow(window: View): Boolean {
        return try {
            // R33: the window route runs after the vendor init, so the rows and their hides are born here.
            ensureShadeRowsBirth(window)
            // R32b: same O(1) idle pass as the header route; never walk the window for a born, live row.
            if (panelStateKnown && shadeBirthSettled(window, null)) return true
            val cluster = finder.findVisibleShadeArea(window)
            if (cluster == null) {
                ShadeProbe.logOnce(
                    "shadeProbe:attachShadeWindow:absent",
                    "attachShadeWindow: no visible shade area in ${ShadeProbe.describe(window)}"
                )
                false
            } else {
                attachShadeCluster(cluster, battery = null, source = "window")
            }
        } catch (t: Throwable) {
            L.e("shade window attach: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * R33 birth pass: every header row in the shade window gets its persistent Duo element and its
     * stock Wi-Fi/mobile hide-ignore list from birth, independent of VISIBLE/isShown/box-ready.
     *
     * Rows are discovered by [IosV3RowDiscovery], which deliberately includes a laid-out but hidden
     * header (the measured collapsed shade header). Each row is named with the same rule as the live
     * routes (`isShadeSurface`). An element is created once and kept: an existing live slot is never
     * dropped, reparented or resized here. The call runs from the existing attach hooks, never from a
     * layout/draw pass, so it never adds or removes a view inside layout.
     */
    internal fun ensureShadeRowsBirth(
        window: View,
        marker: View? = null,
        attachElements: Boolean = true
    ) {
        if (element == null && attachElements) return
        // R32b: the birth cache. A repeat call for the same window and header is O(1) and does no
        // discovery, hold or hide. Only a new window or a new header instance (a real birth) re-scans;
        // the 500 ms layout tick and a panel-edge rearm pass the same instances and therefore never walk
        // the whole shade window again. A re-inflated row is handled by the attach route that resolved it.
        val windowChanged = birthWindow !== window
        val headerChanged = marker != null && birthHeader !== marker
        if (marker != null) birthHeader = marker
        if (!windowChanged && !headerChanged && birthWindowScanned) return
        val rows = try {
            shadeRowDiscoveryCount++
            IosV3RowDiscovery.rows(window)
        } catch (t: Throwable) {
            L.w("shade rows: ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        birthWindow = window
        birthWindowScanned = true
        for (node in rows) {
            runCatching {
                val row = node.row
                // The home strip is never a shade-window row; never adopt it as QS/shade.
                if (row === host || row === hideStrip || row === flowHost) return@runCatching
                val name = birthRowSlotName(row) ?: return@runCatching
                if (!surfaceEnabled(name)) return@runCatching
                // The stock battery hold and the row's Wi-Fi/mobile ignore list are applied before
                // (and independently of) any element/box decision.
                holdSurfaceStock(name, row)
                applyRowHide(name, row)
                if (!attachElements) return@runCatching
                // One element per surface, created once and kept. A live slot is left exactly where it
                // is; a detached stale slot is dropped by attachShadeSlot's own same-window check and
                // rebuilt.
                if (extras.any { it.name == name && slotElementAttached(it, it.container) }) {
                    return@runCatching
                }
                attachShadeSlot(row, row, battery = null, source = "birth", slotName = name, birth = true)
            }.onFailure {
                L.w("shade row birth: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    /**
     * R32b: true once the birth row that matters for this window/header has a live element (or every
     * born row, while the panel is collapsed). The attach routes then return without the full-window
     * header search, so a 500 ms layout pass is O(1). Only consulted while the panel state is
     * authoritative; before that the attach route still has to set the bootstrap owner, so the old
     * fallback is left untouched.
     */
    private fun shadeBirthSettled(window: View, header: View?): Boolean {
        if (!birthWindowScanned || birthWindow !== window) return false
        if (header != null && birthHeader != null && birthHeader !== header) return false
        // A ROM whose discovery finds no row still attaches through the generic route; once that route
        // has a live owner extra, the idle pass is O(1) as well.
        if (birthRows.isEmpty()) {
            val named = panelOwner
            return extras.any { slot ->
                (if (named != null) slot.name == named
                else slot.name == "qs header" || slot.name == "shade header") &&
                    slotElementAttached(slot, slot.container)
            }
        }
        // While the panel names an owner, only that row has to be live; another row that was not laid
        // out at birth is attached when it becomes the owner. While collapsed, every born row of this
        // window must be live (the measured collapsed header is discovered, so this still settles).
        val owner = panelOwner
        if (owner != null) {
            val row = birthRows[owner] ?: return false
            if (!isDescendantOf(row, window)) return false
            return !surfaceEnabled(owner) ||
                extras.any { it.name == owner && slotElementAttached(it, it.container) }
        }
        return birthRows.all { (name, row) ->
            !isDescendantOf(row, window) ||
                !surfaceEnabled(name) ||
                extras.any { it.name == name && slotElementAttached(it, it.container) }
        }
    }

    /**
     * The surface a birth row belongs to. `header_container` (when the ROM has it) is the measured
     * shade marker; otherwise the generic dimension rule names a narrow row QS, and a row that *is*
     * the measured QS cluster is QS. A wide row is the shade header, which is the same fallback the
     * generic attach path uses, so no vendor literal drives the decision.
     */
    internal fun birthRowSlotName(row: ViewGroup): String? {
        if (isShadeSurface(row, null)) return "shade header"
        if (finder.isQuickQsCluster(row)) return "qs header"
        if (row.width in 1 until row.height) return "qs header"
        if (row.width > 0) return "shade header"
        return null
    }

    /**
     * Applies the v3 row hide for a shade-window row: the row container's own ignored-slot list gets
     * exactly `wifi,mobile`, independent of visibility, and any visible leaves are also GONE. The row
     * is remembered for the surface's life so [reassertShadeRows] can answer a vendor reset.
     */
    private fun applyRowHide(name: String, row: ViewGroup) {
        if (!surfaceEnabled(name)) return
        val surface = when (name) {
            "qs header" -> IosV3Surface.QS
            "shade header" -> IosV3Surface.SHADE
            else -> return
        }
        birthRowSurfaces[name] = surface
        val remembered = birthRows[name]
        // Keep the row this surface was born on; only replace it when that row left the window (a
        // vendor re-inflate is a new row life), so a duplicate dead view can never steal the surface.
        if (remembered == null || remembered === row || !remembered.isAttachedToWindow) {
            birthRows[name] = row
        }
        val hider = rowHiders.getOrPut(name) { IosV3ViewHider() }
        // R32b: a reassert on an unchanged row is a no-op. The hider has already cached this row's
        // container, so an idle pass only reads its ignore list (and the visible leaves) instead of
        // running findRowContainer/hideRowSlots/requestLayout again.
        if (hider.rowHideIsCurrent(surface, row)) return
        shadeRowHideApplyCount++
        runCatching { hider.hideRowSlots(surface, row) }
            .onFailure { L.w("$name row hide: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /** Re-applies the remembered row ignore lists after a vendor reset (no add/remove, no re-host). */
    private fun reassertShadeRows() {
        for ((name, row) in birthRows) {
            if (extras.none { it.name == name }) continue
            val surface = birthRowSurfaces[name] ?: continue
            val hider = rowHiders[name] ?: continue
            // Same cached no-op check: only a real vendor reset reaches hideRowSlots.
            if (hider.rowHideIsCurrent(surface, row)) continue
            shadeRowHideApplyCount++
            runCatching { hider.hideRowSlots(surface, row) }
                .onFailure { L.w("$name row reassert: ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    /** Releases one shade-window row hide when its surface is disabled or its slot is dropped. */
    private fun releaseShadeRow(name: String) {
        birthRows.remove(name)
        birthRowSurfaces.remove(name)
        runCatching { rowHiders.remove(name)?.restoreAll() }
    }

    /** Releases the shade-window row hides and forgets the rows (teardown / disabled surface). */
    private fun releaseShadeRows() {
        for (hider in rowHiders.values) runCatching { hider.restoreAll() }
        rowHiders.clear()
        birthRows.clear()
        birthRowSurfaces.clear()
        // R32b: a teardown/new lifetime must re-discover from scratch.
        birthWindow = null
        birthHeader = null
        birthWindowScanned = false
    }

    /**
     * Applies the owner after a QS/shade attach. Before panel state arrives the attach route is the
     * fallback; afterwards the panel owner wins so a late attach cannot flip the visible copy.
     */
    private fun markSurface(slotName: String) {
        // Before the panel reports a state, the attach route is the best information. After that,
        // the panel state is authoritative: a late QS/shade attach must not flip the visible copy.
        if (!panelStateKnown) {
            shadeOpen = slotName == "shade header"
        }
        showSurfaceOwner()
        val effective = if (panelStateKnown) panelOwner ?: "none" else slotName
        if (lastSurfaceOwner != effective) {
            lastSurfaceOwner = effective
            L.i("shade surface owner -> $effective (attach=$slotName, panelState=$panelStateKnown)")
        }
    }

    /**
     * Panel callback entry: "qs header", "shade header", or null when collapsed. [fraction] is
     * SystemUI's expansion fraction; the default keeps the live value for attach-order callers, so a
     * rebuild mid-slide stays EXPANDING instead of settling the panel early.
     */
    fun setPanelOwner(
        owner: String?,
        // Attach/rebuild callers have no fraction; keep the live one so a late attach cannot settle a
        // moving panel early. With no callback yet this is null, which stays EXPANDING (extra hidden)
        // instead of defaulting to a settled 1.0 that would show the target extra mid-slide.
        fraction: Float? = PanelSingleOwner.rebuildFraction(owner, panelFraction)
    ) {
        val previous = panelOwner
        panelStateKnown = true
        panelOwner = owner
        panelFraction = fraction
        shadeOpen = owner == "shade header"
        panelMode = PanelSingleOwner.next(panelMode, owner, fraction)
        applyPanelMode(panelMode)
        if (previous != owner) L.i("panel owner -> ${owner ?: "collapsed"}")
    }

    /**
     * Aggregate collapse entry for ROMs without the per-panel fraction callback. The caller cannot
     * report a fraction, so this is the collapse-settled edge: hide the extra and show the home copy
     * once, immediately.
     */
    fun onPanelCollapsed() {
        panelOwner = null
        panelFraction = 0f
        shadeOpen = false
        panelMode = PanelSingleOwner.next(
            panelMode, owner = null, fraction = 0f, collapsedSignal = true
        )
        applyPanelMode(panelMode, force = true)
    }

    /**
     * Applies exactly one owner's visibility in this frame. Alpha is written immediately: a panel
     * hand-off never fades, cross-fades or slides a copy. The four row elements are only toggled,
     * never added, removed or re-parented.
     */
    private fun applyPanelMode(mode: PanelMode, force: Boolean = false) {
        if (!force && mode == appliedPanelMode && panelOwner == appliedPanelOwner) return
        val keyguardOwns = keyguardOwnsSeat()
        val visibility = PanelSingleOwner.visibility(
            mode,
            panelOwner,
            keyguardOwns,
            targetExtraReady(panelOwner)
        )
        // On the collapsed home screen the keyguard row is GONE, but its alpha must be back at 1 for
        // the next lock screen (there is no keyguard-state callback to restore it later).
        val keyguardTarget = keyguardOwns || mode == PanelMode.COLLAPSED || mode == PanelMode.EXPANDING
        // R32b: a settle/layout pass that produces the same owner, mode and visibility must not touch a
        // view or a renderer. In particular `force` no longer re-writes the same alpha/render state on
        // every hide pass, which used to start/stop Rive once per pass.
        val previousVisibility = appliedVisibility
        val previousKeyguardTarget = appliedKeyguardTarget
        if (mode == appliedPanelMode && panelOwner == appliedPanelOwner &&
            visibility == previousVisibility && keyguardTarget == previousKeyguardTarget
        ) {
            return
        }
        appliedPanelMode = mode
        appliedPanelOwner = panelOwner
        appliedVisibility = visibility
        appliedKeyguardTarget = keyguardTarget
        panelApplyWritesForTest++
        // R32b: only the surface whose bit actually changed is written. A mode change that keeps the
        // same alpha no longer stops/starts the Rive renderer of an untouched row.
        if (previousVisibility == null || previousVisibility.main != visibility.main) {
            applyMainVisibility(visibility.main)
        }
        if (previousVisibility == null || previousVisibility.qs != visibility.qs) {
            setSurfaceAlpha("qs header", if (visibility.qs) 1f else 0f)
        }
        if (previousVisibility == null || previousVisibility.shade != visibility.shade) {
            setSurfaceAlpha("shade header", if (visibility.shade) 1f else 0f)
        }
        if (previousKeyguardTarget == null || previousKeyguardTarget != keyguardTarget) {
            setSurfaceAlpha("keyguard bar", if (keyguardTarget) 1f else 0f)
        }
    }

    /**
     * R33 one-ring continuity: true only when [name]'s extra element is attached, laid out and ready,
     * so the same frame can write main alpha 0 and target alpha 1 without a blank (or a cross-fade).
     *
     * The element is created at row birth, so a fast pull finds it before the panel settles; until it
     * binds/lays out this stays false and [PanelSingleOwner.visibility] keeps the outgoing home copy.
     */
    private fun targetExtraReady(name: String?): Boolean {
        if (name == null) return false
        if (!surfaceEnabled(name)) return false
        val slot = extras.firstOrNull { it.name == name } ?: return false
        val element = slot.element ?: return false
        val ui = element.ui
        // The element may draw in an overlay parent (slot.container stays the stock strip), so the
        // readiness test is the view's own box, not a parent identity.
        return try {
            element.isReady && ui.isAttachedToWindow && ui.width > 0 && ui.height > 0
        } catch (t: Throwable) {
            L.w("target ready: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /** True only when the lock-screen row is live and actually shown; it then owns the one ring. */
    private fun keyguardOwnsSeat(): Boolean {
        val slot = extras.firstOrNull { it.name == "keyguard bar" } ?: return false
        val view = slot.element?.ui ?: return false
        return try {
            slot.element?.isReady == true && view.isShown && view.visibility == View.VISIBLE
        } catch (t: Throwable) {
            L.w("keyguard owner: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /** Writes the main ring's alpha directly. No animator, no translation, no layout write. */
    private fun applyMainVisibility(visible: Boolean) {
        mainBarVisible = visible
        for (view in mainViews()) {
            try {
                view.animate().cancel()
                view.alpha = if (visible) 1f else 0f
            } catch (t: Throwable) {
                L.w("main visibility: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        element?.setRenderActive(visible)
        indicators?.setRenderActive(visible)
    }

    /**
     * Hides/shows the main status-bar copy and its split indicator; extras are untouched.
     *
     * Visibility is immediate on both edges (no 100 ms hide fade, no 320 ms reveal, no slide): the
     * single-owner transition relies on the fake copy while the panel moves, and must never overlap two
     * Duo surfaces for even one frame.
     */
    fun setMainBarVisible(visible: Boolean) {
        if (panelStateKnown) {
            // The panel fraction is authoritative on both edges; recompute instead of writing blind
            // on a mid-slide attach. A settled panel hides the home copy and shows the owner extra in
            // this frame; a collapsed panel shows the home copy once.
            panelMode = PanelSingleOwner.next(panelMode, panelOwner, panelFraction)
            applyPanelMode(panelMode, force = true)
            return
        }
        applyMainVisibility(visible)
    }

    private fun mainViews(): List<View> = listOfNotNull(element?.ui, indicators?.ui)

    /** The surface Duo is expected to be drawing in, or null while the panel is collapsed. */
    private fun activeSurfaceOwner(): String? = when {
        panelStateKnown -> panelOwner
        shadeOpen -> "shade header"
        else -> null
    }

    private fun panelIsOpen(): Boolean = activeSurfaceOwner() != null

    /** Whether the user allows Duo in one of the optional header surfaces. */
    private fun surfaceEnabled(name: String): Boolean = surfaceEnabled(name, settings)

    /** The copy the panel is expected to show; only the attach-order fallback still needs it. */
    private fun displaySurfaceOwner(): String? = when {
        panelStateKnown -> panelOwner
        shadeOpen -> "shade header"
        else -> "qs header"
    }

    /**
     * Re-applies the current owner. When the per-panel callback is live it is authoritative and the
     * single-owner phase decides everything; otherwise the attach route is the old ROM fallback.
     */
    fun showSurfaceOwner() {
        if (panelStateKnown) {
            applyPanelMode(panelMode, force = true)
            return
        }
        val owner = displaySurfaceOwner()
        val qs = owner == "qs header" && settings.showInQs
        val shade = owner == "shade header" && settings.showInShade
        setSurfaceAlpha("qs header", if (qs) 1f else 0f)
        setSurfaceAlpha("shade header", if (shade) 1f else 0f)
    }

    /**
     * Applies a live QS/shade enable toggle.
     *
     * A disabled surface is dropped completely: its views, its element and every hidden stock icon
     * (A6). Keeping an invisible slot behind restored stock icons was a leak: the next layout pass
     * could not tell whether the surface was off or merely hidden. Enabling it again re-creates the
     * slot on the next attach/layout from the same attach routes.
     */
    private fun applySurfaceSettings() {
        val drop = surfacesToDrop(extras.map { it.name }, settings)
        for (slot in extras.toList()) {
            if (slot.name !in drop) continue
            try {
                logOnce.once("surface-disabled:${slot.name}") {
                    L.i("${slot.name}: surface disabled - dropping its element and restoring its stock icons")
                }
                dropSlot(slot)
                releaseShadeRow(slot.name)
            } catch (t: Throwable) {
                L.w("${slot.name} surface setting: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        showSurfaceOwner()
    }

    /**
     * Applies the same alpha to the ring and its split indicator view for one extra surface. The write
     * is immediate and unconditional: the panel transition never cross-fades two copies.
     */
    private fun setSurfaceAlpha(name: String, alpha: Float) {
        val target = if (surfaceEnabled(name)) alpha else 0f
        for (slot in extras) {
            if (slot.name != name) continue
            val views = listOfNotNull(slot.element?.ui, slot.indicators?.ui)
            if (views.isEmpty()) continue
            for (view in views) {
                try {
                    view.animate().cancel()
                    view.alpha = target
                } catch (t: Throwable) {
                    L.w("${slot.name} alpha: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            // Keep the renderer in step with the copy: a zero-alpha QS/shade copy that keeps restarting
            // on every status change is the same drain as an off-screen main bar.
            val renderActive = target > 0f
            slot.element?.setRenderActive(renderActive)
            slot.indicators?.setRenderActive(renderActive)
        }
    }

    /** Alpha a freshly attached row must start with under the current panel owner. */
    private fun initialSurfaceAlpha(name: String): Float {
        if (!panelStateKnown) return 1f
        val visibility = PanelSingleOwner.visibility(
            panelMode,
            panelOwner,
            keyguardOwnsSeat(),
            targetExtraReady(name)
        )
        return when (name) {
            "qs header" -> if (visibility.qs) 1f else 0f
            "shade header" -> if (visibility.shade) 1f else 0f
            "keyguard bar" -> if (visibility.keyguard) 1f else 0f
            else -> 1f
        }
    }

    /**
     * OnePlus/QS route: attaches Duo to the cluster a vendor hook handed over, with the battery that
     * hook read (the split header keeps it beside the cluster, not inside it). The cluster must have
     * been laid out; at 0x0 a bounded retry runs instead of hiding anything.
     */
    fun attachShadeCluster(cluster: ViewGroup, battery: View?, source: String): Boolean {
        return try {
        // Never remove/reparent a live Duo from a layout/hook callback; leave stock and log instead.
        // The measured CPH2747 squeezes the QS cluster to 9x63 inside the wide header; draw in the
        // header instead so the ring and the Wi-Fi/cell dots are not squeezed into 9 px. The slot name
        // is chosen from the *original* cluster, before that normalization: 9x63 is the QS surface and
        // 386x101 is the shade, so the two routes can never consume one another's slot.
        // The measured QS cluster is wide too (297x56), so dimensions alone are not enough: the
        // shade surface is the one under `header_container`. Everything else (the QS panel and the
        // vendor simple header) owns "qs header", so a QS owner can no longer block the shade.
        val slotName = if (isShadeSurface(cluster, source)) "shade header" else "qs header"
        adoptSurfaceRoot(surfaceForSlot(slotName), cluster, cluster.isAttachedToWindow)
        holdSurfaceStock(slotName, cluster, battery)
        // R33: the row's Wi-Fi/mobile ignored-slot list is applied from birth, before any box proof.
        applyRowHide(slotName, cluster)
        val target = finder.usableShadeHost(cluster)
        logOnce.once("shadeRoute:$slotName:${System.identityHashCode(target)}") {
            L.i("shade route slot=$slotName cluster=${cluster.width}x${cluster.height} " +
                "target=${target.javaClass.name}[${target.width}x${target.height}] source=$source")
        }
        if (target === host) return true
        // One owner per host: QS and shade can both normalize to the same header. A second view in
        // that header is the duplicate TextureView this change set exists to remove.
        dropDetachedSlotsFor(target)
        val owner = liveSlotIn(target)
        if (owner != null) {
            if (!slotSizeChanged(owner, owner.name)) {
                logOnce.once("shadeOwner:$slotName:${System.identityHashCode(target)}") {
                    L.i("shade host already owned by ${owner.name} " +
                        "at ${target.javaClass.simpleName}[${target.width}x${target.height}] - " +
                        "not adding a second Duo")
                }
                if (battery != null) owner.stockBattery = battery
                holdSurfaceStock(owner.name, target, owner.stockBattery)
                clearShadeRetry()
                markSurface(owner.name)
                return true
            }
            dropSlot(owner)
        }
        // A live same-name slot wins even when its container is not this target: adopt its live parent,
        // never create a second element or re-add the same view.
        liveSlotFor(slotName, cluster)?.let { slot ->
            if (slotSizeChanged(slot, slotName)) {
                dropSlot(slot)
            } else {
                val liveParent = slot.element?.ui?.parent as? ViewGroup
                if (liveParent != null) slot.container = liveParent
                if (battery != null) slot.stockBattery = battery
                applyExtraLayout(slot)
                syncExtraIndicators(slot)
                clearShadeRetry()
                markSurface(slot.name)
                logOnce.once("reuse:$slotName:${System.identityHashCode(liveParent)}") {
                    L.i("$slotName reuse attached slot parent=${liveParent?.javaClass?.simpleName}")
                }
                return true
            }
        }
        // A live same-name slot wins. A detached one is only bookkeeping; it may be discarded before
        // this safe rebuild, but a live Duo is never removed or reparented. Still update the owner:
        // the QS slot can live in an overlay parent while this route's target is the stock strip, so
        // liveSlotIn(target) above does not always find it.
        if (!ensureSlotAvailable(slotName, cluster)) {
            markSurface(slotName)
            return true
        }
        when {
            element == null -> {
                ShadeProbe.log("shadeProbe $source: main bar not attached yet - waiting")
                scheduleShadeRetryForCluster(target, battery, source)
                false
            }
            // The host can be a wider ancestor while the original cluster is still 0x0. R33: the
            // element is born while the row is hidden; only a detached cluster defers.
            !shadeClusterReady(cluster.width, cluster.visibility, cluster.isAttachedToWindow, cluster.isShown) &&
                !birthClusterReady(cluster) -> {
                ShadeProbe.log(
                    "shadeProbe $source: cluster not laid out " +
                        "(${ShadeProbe.describe(cluster)}) - waiting"
                )
                scheduleShadeRetryForCluster(target, battery, source)
                false
            }
            !containerUsable(target, birth = true) -> {
                ShadeProbe.log("shadeProbe $source: shade target not usable - waiting")
                scheduleShadeRetryForCluster(target, battery, source)
                false
            }
            else -> attachShadeSlot(target, target, battery, source, slotName, birth = true)
        }
    } catch (t: Throwable) {
        L.e("shade cluster attach: ${t.javaClass.simpleName}: ${t.message}")
        false
    }
    }

    /** Generic header fallback: the controller's header and the wide shade cluster found in its window. */
    private fun attachGenericShadeCluster(cluster: ViewGroup, header: View): Boolean {
        val target = finder.usableShadeHost(cluster)
        val slotName = if (isShadeSurface(cluster, null)) "shade header" else "qs header"
        adoptSurfaceRoot(surfaceForSlot(slotName), cluster, cluster.isAttachedToWindow)
        // R33: the row hide and battery hold are born before the element/box decision.
        holdSurfaceStock(slotName, cluster)
        applyRowHide(slotName, cluster)
        logOnce.once("shadeRoute:generic:${System.identityHashCode(target)}") {
            L.i("shade route slot=$slotName cluster=${cluster.width}x${cluster.height} " +
                "target=${target.javaClass.name}[${target.width}x${target.height}] source=generic")
        }
        if (target === host) return true
        // A wide QS cluster (297x56) is still the QS surface; only `header_container` owns the shade.
        dropDetachedSlotsFor(target)
        val owner = liveSlotIn(target)
        if (owner != null) {
            if (!slotSizeChanged(owner, owner.name)) {
                holdSurfaceStock(owner.name, target, owner.stockBattery)
                markSurface(owner.name)
                return true
            }
            dropSlot(owner)
        }
        liveSlotFor(slotName, cluster)?.let { slot ->
            if (slotSizeChanged(slot, slotName)) {
                dropSlot(slot)
            } else {
                val liveParent = slot.element?.ui?.parent as? ViewGroup
                if (liveParent != null) slot.container = liveParent
                applyExtraLayout(slot)
                syncExtraIndicators(slot)
                markSurface(slot.name)
                logOnce.once("reuse:$slotName:${System.identityHashCode(liveParent)}") {
                    L.i("$slotName reuse attached slot parent=${liveParent?.javaClass?.simpleName}")
                }
                return true
            }
        }
        if (!ensureSlotAvailable(slotName, cluster)) {
            markSurface(slotName)
            return true
        }
        return attachShadeSlot(
            target, header, battery = null, source = null, slotName = slotName, birth = true
        )
    }

    /**
     * The shared shade slot attach. [cap] is what the element's height is capped by (the vendor cluster
     * for the OnePlus routes, the header for the generic fallback) and [battery] is passed only when a
     * hook read it outside the cluster; otherwise it is resolved inside [cluster]. [slotName] is the
     * owner this route writes to ("qs header" or "shade header"). [birth] bypasses the VISIBLE/isShown
     * gate so the element is created while the row is still hidden.
     */
    private fun attachShadeSlot(
        cluster: ViewGroup,
        cap: View,
        battery: View?,
        source: String?,
        slotName: String,
        birth: Boolean = false
    ): Boolean {
        if (!surfaceEnabled(slotName)) {
            L.i("$slotName disabled by setting - leaving stock header")
            releaseSurfaceStock(slotName)
            return true
        }
        if (cluster === host) return true
        // R27-A1: the QS/shade cluster is its own surface; record and seed it from the stock icons
        // it actually contains (the header route can see the QS cluster before the wide shade one).
        adoptSurfaceIfMissing(surfaceForSlot(slotName), cluster)
        // R32: hold this surface's battery from birth, not after the box/ready proof.
        holdSurfaceStock(slotName, cluster, battery)
        // R33: the per-row Wi-Fi/mobile ignore list is applied at birth, independent of visibility.
        applyRowHide(slotName, cluster)
        if (!shadeClusterReady(cluster.width, cluster.visibility, cluster.isAttachedToWindow, cluster.isShown) &&
            !(birth && birthClusterReady(cluster))
        ) {
            ShadeProbe.log(
                "shadeProbe ${source ?: "shade"}: cluster not laid out " +
                    "(${ShadeProbe.describe(cluster)}) - waiting"
            )
            if (source != null) scheduleShadeRetryForCluster(cluster, battery, source)
            return false
        }
        // One owner per host: a live Duo in this exact cluster wins, whichever slot name it used.
        liveSlotIn(cluster)?.let { owner ->
            if (battery != null) owner.stockBattery = battery
            clearShadeRetry()
            markSurface(owner.name)
            return true
        }
        // A live same-name slot wins even when its container is not this target.
        liveSlotFor(slotName, cluster)?.let { slot ->
            val liveParent = slot.element?.ui?.parent as? ViewGroup
            if (liveParent != null) slot.container = liveParent
            if (battery != null) slot.stockBattery = battery
            holdSurfaceStock(slotName, cluster, slot.stockBattery)
            applyExtraLayout(slot)
            syncExtraIndicators(slot)
            clearShadeRetry()
            markSurface(slot.name)
            logOnce.once("reuse:$slotName:${System.identityHashCode(liveParent)}") {
                L.i("$slotName reuse attached slot parent=${liveParent?.javaClass?.simpleName}")
            }
            return true
        }
        // A live same-name slot wins. A detached one is only bookkeeping; drop it and rebuild.
        // Update the owner even when the live slot is in an overlay parent rather than this target.
        if (!ensureSlotAvailable(slotName, cluster)) {
            markSurface(slotName)
            return true
        }
        // One size owner: the measured QS header is only 63 high, but Duo keeps the main-bar size
        // (114 at 133%) and overflows the header rather than shrinking to a tiny ring. Cap against
        // the window, not the 63 px stock strip.
        val capView = (cluster.rootView as? View) ?: cap
        val attached = attachExtraView(
            slotName, cluster, capView, center = false, qsCluster = true,
            battery = battery, source = source, birth = birth
        )
        if (attached) {
            clearShadeRetry()
            markSurface(slotName)
        }
        return attached
    }

    /** Attaches into an already-known container (the shade header's icon area). */
    private fun attachExtraView(
        slotName: String,
        target: ViewGroup,
        cap: View? = null,
        center: Boolean = true,
        qsCluster: Boolean = false,
        battery: View? = null,
        source: String? = null,
        birth: Boolean = false
    ): Boolean {
        if (!surfaceEnabled(slotName)) return true
        // R27-A1: the container this slot attaches into is the surface it owns; record and seed it so
        // QS/shade never stays `missing` in the tint ledger.
        adoptSurfaceIfMissing(surfaceForSlot(slotName), target)
        // R32: hold this surface's stock battery at birth, before any ready/box decision. The QS and
        // shade rows can still be hidden here; the hold is keyed on the stock container, never on the
        // element and never on a visibility check.
        holdSurfaceStock(slotName, target, battery)
        // R33: the same row's Wi-Fi/mobile ignored-slot hide from birth, independent of the element.
        applyRowHide(slotName, target)
        // The measured QS chain puts the cluster inside a custom `OplusQuickStatusBarHeader`; a
        // foreign child there measured 0 px wide. Draw in the nearest plain frame instead, while the
        // stock icons are still hidden inside the original container.
        val base = if (geometry.slotBasePx > 0) geometry.slotBasePx else geometry.measuredWidth(target)
        val capView = (cap as? View) ?: target
        val desired = geometry.sidePx(target, capView, base)
        var elementParent = if (finder.isStandardLayout(target)) target
        else finder.findOverlayContainer(target, target.rootView)
        // The QS status strip is 63 px high but Duo keeps its 114 px main-bar size (129 px drawing
        // height). A 63 px parent measured the view 63 px high - the tiny, squashed QS ring. Move
        // just this surface to the nearest taller QS ancestor; it is still hidden with the QS panel.
        // Only move out for a real shortfall. The shade header is 140 px while the main bar is 141 px;
        // a 1 px difference used to select the 688 px QS container, which changed both size and
        // position. A 1 px overflow is harmless and keeps the stock header as the anchor.
        if (target.height > 0 && target.height * 10 < desired * 9) {
            val parent = target.parent as? ViewGroup
            if (parent != null && parent.height >= desired) elementParent = parent
        }
        dropDetachedSlotsFor(target)
        if (elementParent !== target) dropDetachedSlotsFor(elementParent)
        liveSlotIn(target)?.let { markSurface(it.name); return true }
        if (elementParent !== target) {
            liveSlotIn(elementParent)?.let { markSurface(it.name); return true }
        }
        liveSlotFor(slotName, target)?.let { slot ->
            val liveParent = slot.element?.ui?.parent as? ViewGroup
            if (liveParent != null) slot.container = liveParent
            applyExtraLayout(slot)
            syncExtraIndicators(slot)
            markSurface(slot.name)
            logOnce.once("reuse:$slotName:${System.identityHashCode(liveParent)}") {
                L.i("$slotName reuse attached slot parent=${liveParent?.javaClass?.simpleName}")
            }
            return true
        }
        if (!ensureSlotAvailable(slotName, target)) {
            markSurface(slotName)
            return true
        }
        if (element == null) {
            // The shade header and the QS cluster are built before the main bar binds; keep the bounded
            // retry alive on every route instead of giving up on the first early callback.
            if (source != null) scheduleShadeRetryForCluster(target, battery, source)
            else scheduleShadeRetry(cap ?: target, null)
            return false
        }
        return try {
            val stage = appliedStage
            if (stage == DuoGuard.OFF) return false
            if (elementParent === host) return true
            if (elementParent.height <= 0 || target.height <= 0) {
                if (source != null) scheduleShadeRetryForCluster(target, battery, source)
                else scheduleShadeRetry(cap ?: target, null)
                return false
            }
            attachInto(
                slotName, elementParent, cap, center, elementRoot = elementParent, stage = stage,
                logClass = target.javaClass.simpleName, qsCluster = qsCluster,
                battery = battery, source = source, stockTarget = target, birth = birth
            )
        } catch (t: Throwable) {
            L.e("$slotName attach: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * The shared body of every extra-bar attach: inject the element, hide that bar's stock icons once it
     * is drawing, and drop it cleanly if it never binds.
     *
     * [elementRoot] is what the renderer's hardware-acceleration check reads (the window for the
     * keyguard bar, the icon area for the shade header); [logClass] is the class name the success line
     * reports, which differs per bar and must stay stable.
     */
    private fun attachInto(
        name: String,
        target: ViewGroup,
        cap: View?,
        center: Boolean,
        elementRoot: View,
        stage: Int,
        logClass: String,
        qsCluster: Boolean = false,
        battery: View? = null,
        source: String? = null,
        stockTarget: ViewGroup? = null,
        birth: Boolean = false
    ): Boolean {
        // Reuse a live same-named slot instead of creating a second element/re-adding the view.
        liveSlotFor(name, target)?.let { slot ->
            // M15: the main bar owns the size. A re-pinned width rebuilds this slot (never a live
            // resize of its view, C2).
            val pinned = geometry.slotBasePx
            if (pinned > 0 && slot.basePx != pinned) {
                L.i("$name size owner changed (${slot.basePx} -> $pinned) - rebuilding")
                dropSlot(slot)
            } else {
                val liveParent = slot.element?.ui?.parent as? ViewGroup
                if (liveParent != null) slot.container = liveParent
                if (battery != null) slot.stockBattery = battery
                holdSurfaceStock(name, stockTarget ?: slot.stockContainer ?: target, slot.stockBattery)
                applyExtraLayout(slot)
                syncExtraIndicators(slot)
                logOnce.once("reuse:$name:${System.identityHashCode(liveParent)}") {
                    L.i("$name reuse attached slot parent=${liveParent?.javaClass?.simpleName}")
                }
                return true
            }
        }
        // One Duo per surface: the main element may already draw in this parent, or another slot may
        // own this keyguard/shade strip under a different name. Reuse it, never add a second element.
        if (target === host || target === hideStrip || element?.ui?.parent === target) {
            logOnce.once("same-surface:$name:${System.identityHashCode(target)}") {
                L.i("$name: main Duo already draws on ${target.javaClass.simpleName} - " +
                    "not adding a second")
            }
            return true
        }
        liveSlotIn(target)?.let { owner ->
            logOnce.once("live-slot:$name:${System.identityHashCode(target)}") {
                L.i("$name: live slot ${owner.name} already on ${target.javaClass.simpleName} - " +
                    "not adding a second")
            }
            adoptLiveSlot(owner, stockTarget ?: target)
            return true
        }
        val stock = stockTarget ?: target
        if (stock !== target) {
            if (stock === host || stock === hideStrip || element?.ui?.parent === stock) {
                logOnce.once("same-surface:$name:${System.identityHashCode(stock)}") {
                    L.i("$name: main Duo already draws on ${stock.javaClass.simpleName} - " +
                        "not adding a second")
                }
                return true
            }
            liveSlotIn(stock)?.let { owner ->
                logOnce.once("live-slot:$name:${System.identityHashCode(stock)}") {
                    L.i("$name: live slot ${owner.name} already on ${stock.javaClass.simpleName} - " +
                        "not adding a second")
                }
                adoptLiveSlot(owner, stock)
                return true
            }
        }
        if (!containerUsable(target, birth) || !containerUsable(stock, birth)) {
            ShadeProbe.log(
                "shadeProbe attach: $name target not usable " +
                    "(${ShadeProbe.describe(target)} / stock ${ShadeProbe.describe(stock)}) - waiting"
            )
            return false
        }
        // R27-A1: the stock container is this slot's surface; record and seed it before the element
        // exists, so a callback on its icons updates this bar and not the home one.
        adoptSurfaceIfMissing(surfaceForSlot(name), stock)
        // The birth hold (if any) becomes this live slot's claim, so dropping the slot releases the
        // exact claim it inherited instead of leaving an orphan hold behind.
        val slot = ExtraBar(name, center, birthStockOwners.remove(name) ?: Any())
        val candidate = createElement(elementRoot, stage, ringPart())
        slot.container = target
        slot.stockContainer = stock
        slot.bar = cap ?: stock
        slot.qsCluster = qsCluster
        if (qsCluster) {
            slot.stockStatusIcons = finder.findShadeStatusIcons(stock)
            slot.stockBattery = battery ?: finder.findShadeBattery(stock)
                ?: resolveStockBattery(stock)
            ShadeProbe.log(
                "shadeProbe container: ${ShadeProbe.describe(target)} stock=${ShadeProbe.describe(stock)} " +
                    "statusIcons=${ShadeProbe.describe(slot.stockStatusIcons)} " +
                    "battery=${ShadeProbe.describe(slot.stockBattery)} " +
                    "source=${source ?: "generic"}"
            )
        }
        if (slot.stockBattery == null) {
            slot.stockBattery = battery ?: resolveStockBattery(stock)
        }
        // The slot's owner is the same identity the birth hold used, so this is a refresh, not a
        // second claim. It happens before the element is created/drawn.
        slot.stockBattery?.let { runCatching { DuoStockHold.hold(it, slot.stockOwner) } }
        // One size for every bar: reuse the width pinned for the main bar at attach, so the lock screen
        // and the shade header cannot draw the ring at a different size than the home bar (reported: "the
        // icon is bigger on the lock screen"). Falls back to this bar's own measurement only when the main
        // bar never captured one. The bar-height cap in [SlotGeometry.sidePx] still applies per bar.
        slot.basePx = if (geometry.slotBasePx > 0) geometry.slotBasePx else geometry.measuredWidth(stock)
        slot.element = candidate
        // Start hidden unless this row is the current single owner: a target extra attaching mid-slide
        // must never draw beside the fake copy for one frame.
        candidate.ui.alpha = initialSurfaceAlpha(name)
        // R32b: set the new renderer's state once here, so a settled same-visibility panel pass can be a
        // genuine no-op instead of re-writing every row to start/stop Rive.
        candidate.setRenderActive(candidate.ui.alpha > 0f)
        extras.add(slot)
        claimSurface(surfaceForSlot(name), candidate)
        try {
            allowOverflow(target)
            // A 0-height cap is the boot-time header; fall back to the stock container's height so a
            // 114 px element is never laid out inside the measured 63 px QS header.
            val capView = slot.bar?.takeIf { it.height > 0 } ?: stock
            val side = geometry.extraSidePx(target, capView, slot.basePx)
            candidate.ui.layoutParams = layoutParamsFor(target, side)
            ensureInjectedViewId(candidate.ui, target)
            // R9: a re-inflated container can still hold Duo views orphaned by an earlier attach. Drop
            // them (except the live elements we own) before adding this one, so they cannot pile up.
            removeOrphanDuoViews(
                target,
                allElements().map { it.ui } + listOfNotNull(indicators?.ui)
            )
            target.addView(candidate.ui)
            applyExtraLayout(slot)
            syncExtraIndicators(slot)
            candidate.onReady {
                candidate.ui.post {
                    // Re-seat before the proof: the container width or the child left may have changed
                    // while the element was binding (BUG-2: an off-window box used to pass and hide stock).
                    applyExtraLayout(slot)
                    when (val outcome = judgeBox(
                        candidate.ui,
                        candidate.ui.parent === target,
                        name,
                        {
                            applyExtraLayout(slot)
                            syncExtraIndicators(slot)
                        },
                        { slot.stock.restore() }
                    )) {
                        is BoxOutcome.Ready -> {
                            if (slot.element !== candidate) return@post
                            val width = candidate.ui.width
                            val height = candidate.ui.height
                            L.i(
                                "$name layout target=${target.javaClass.name}[${target.width}x${target.height}] " +
                                    "stock=${stock.javaClass.simpleName}[${stock.width}x${stock.height}] " +
                                    "view=${width}x$height side=$side parent=" +
                                    "${candidate.ui.parent?.javaClass?.simpleName ?: "none"}"
                            )
                            if (!commitExtraReady(slot, candidate)) return@post
                            ShadeProbe.log(
                                "shadeProbe attach qs=$qsCluster source=${source ?: "generic"}: $name " +
                                    "container=${target.javaClass.simpleName} side=${side}px"
                            )
                            val sourceText = source?.let { " source=$it" } ?: ""
                            L.i("Duo injected into $name ($logClass, ${side}px$sourceText) - FR-03b")
                        }
                        // Not shown: keep the element and leave this slot's stock icons visible.
                        is BoxOutcome.Pending, is BoxOutcome.Position -> return@post
                        is BoxOutcome.Failed -> verifyExtraBox(slot, target, 0)
                    }
                }
            }
            candidate.onFailed {
                // Optional bar: drop the element and leave its stock icons alone.
                try {
                    L.w("$name element did not bind - leaving its stock icons")
                    runCatching { (candidate.ui.parent as? ViewGroup)?.removeView(candidate.ui) }
                    runCatching { candidate.teardown() }
                    if (slot.element === candidate) {
                        slot.stock.restore()
                        surfaces.releaseElement(surfaceForSlot(name), candidate)
                        extras.remove(slot)
                    }
                } catch (t: Throwable) {
                    L.w("$name failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            // R9: bounded readiness guard. An element that never binds must not leak in the tree for the
            // lifetime of the window; after one survival window it is removed and stock is restored.
            // The timer is scheduled on the attached parent, not the candidate, because a view that was
            // never attached may never run its own callback.
            // R33: a birth element is intentionally created while its row is hidden/not-yet-laid-out, so
            // the survival window would remove exactly the persistent row element this change adds. The
            // row owns its element for the row's life; teardown/dropSlot releases it.
            if (!birth) target.postDelayed({
                try {
                    if (slot.element === candidate && extras.contains(slot) &&
                        shouldRemoveUnready(
                            candidate.isReady,
                            candidate.ui.isAttachedToWindow,
                            candidate.ui.width,
                            candidate.ui.height
                        )
                    ) {
                        L.w("$name element never became ready in ${SURVIVAL_MS}ms - removed; stock kept")
                        runCatching { (candidate.ui.parent as? ViewGroup)?.removeView(candidate.ui) }
                        runCatching { candidate.teardown() }
                        slot.stock.restore()
                        surfaces.releaseElement(surfaceForSlot(name), candidate)
                        extras.remove(slot)
                    }
                } catch (t: Throwable) {
                    L.w("$name survival: ${t.javaClass.simpleName}: ${t.message}")
                }
            }, SURVIVAL_MS)
            return true
        } catch (t: Throwable) {
            // The slot must never outlive a failed injection: it would hide the stock icons with no Duo
            // drawing over them. Roll it back completely.
            L.e("$name attach body: ${t.javaClass.simpleName}: ${t.message}")
            runCatching { target.removeView(candidate.ui) }
            dropSlot(slot)
            return false
        }
    }

    /** Hides an extra slot's stock icons only after its box was proven; true when it ran. */
    private fun commitExtraReady(slot: ExtraBar, candidate: DuoElement): Boolean {
        if (slot.element !== candidate) return false
        val container = slot.stockContainer ?: slot.container ?: return false
        return try {
            // R27: this surface's own ownership, so its stock airplane follows the renderer that
            // actually draws it (Rive) and stays for Canvas. A changed set restores before re-hiding.
            val previousOwned = slot.owned
            slot.owned = ownedStockKinds(lastMiddleMode, drawsMiddleAirplaneForSurface(slot))
            if (previousOwned != slot.owned) slot.stock.restore()
            hideSlotStock(slot, container, candidate.ui)
            // A6: the arrival follows its own feature; extra surfaces do not animate it when it is off
            // (their alpha is owned by the panel hand-off).
            if (settings.animationsEnabled && settings.arrivalEnabled) {
                candidate.reveal(settings.revealMs)
            }
            // Enforce the single owner on the frame this copy becomes live: a target extra must stay
            // hidden while the panel is still moving, and the settled owner must not wait for a fade.
            if (panelStateKnown) applyPanelMode(panelMode, force = true)
            // Hiding the stock battery keeps its INVISIBLE frame, but the cluster may still have moved;
            // re-anchor every slot (not only the QS cluster) so a reused shade header cannot keep the
            // pre-hide right seat.
            applyExtraLayout(slot)
            syncExtraIndicators(slot)
            true
        } catch (t: Throwable) {
            L.w("${slot.name} ready: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * Bounded past-the-ready proof for an extra bar. The element is kept while the slot is not shown
     * (pending) or was re-seated (position); a shown failure retries for six frames and only then
     * removes the element, restores that slot's stock icons and records one proof line.
     */
    private fun verifyExtraBox(slot: ExtraBar, target: ViewGroup, frame: Int) {
        val candidate = slot.element ?: return
        if (!extras.contains(slot) || slot.element !== candidate) return
        if (candidate.ui.parent === target) applyExtraLayout(slot)
        val outcome = judgeBox(
            candidate.ui,
            candidate.ui.parent === target,
            slot.name,
            {
                applyExtraLayout(slot)
                syncExtraIndicators(slot)
            },
            { slot.stock.restore() }
        )
        when (outcome) {
            is BoxOutcome.Ready -> {
                if (commitExtraReady(slot, candidate)) {
                    L.i("${slot.name} box verified after retry (${target.javaClass.simpleName})")
                }
                return
            }
            is BoxOutcome.Pending, is BoxOutcome.Position -> return
            is BoxOutcome.Failed -> Unit
        }
        when (extraBoxNext(outcome.proof.failure, outcome.proof.pending, frame)) {
            BoxNext.DEFER -> return
            BoxNext.HIDE -> {
                commitExtraReady(slot, candidate)
                return
            }
            BoxNext.RETRY -> {
                target.requestLayout()
                candidate.ui.requestLayout()
                candidate.ui.postOnAnimation { verifyExtraBox(slot, target, frame + 1) }
            }
            BoxNext.REMOVE -> {
                // ONE line for this surface/process, then the element goes and its stock returns.
                BoxProofReport.record(outcome.proof)
                runCatching { (candidate.ui.parent as? ViewGroup)?.removeView(candidate.ui) }
                runCatching { candidate.teardown() }
                if (slot.element === candidate) {
                    L.w("${slot.name} element never proved a box - removed; stock kept")
                    slot.stock.restore()
                    surfaces.releaseElement(surfaceForSlot(slot.name), candidate)
                    extras.remove(slot)
                }
            }
        }
    }

    /**
     * The container decides the LayoutParams type: the strips are LinearLayouts, the shade header is not.
     * Height is taller than [side] so the percentage can draw above the ring without moving the ring.
     */
    /** The ring's layout: full drawing size, with the strip keeping only the edge-spacing setting. */
    private fun layoutParamsFor(container: ViewGroup, side: Int): ViewGroup.LayoutParams =
        layoutParamsFor(
            container,
            side,
            RingGeometry.elementHeightPx(side),
            edgeInsetPx(side, settings.edgePadding)
        )

    /**
     * [inset] is the start margin, zero or negative. 0 keeps [width] in the strip. A negative margin
     * hands that much back, so icons Duo does not replace (sound, vibrate, alarm) can sit closer to
     * the screen edge. The icon cluster passes the full negative width and reserves nothing.
     */
    private fun layoutParamsFor(
        container: ViewGroup,
        width: Int,
        height: Int,
        inset: Int
    ): ViewGroup.LayoutParams {
        // Ask the container for its own params type. This is what keeps a ConstraintLayout parent (the
        // measured QS cluster) from being handed a base ViewGroup.LayoutParams it casts and rejects.
        val lp = try {
            container.generateLayoutParams(null as AttributeSet?).apply {
                this.width = width
                this.height = height
            }
        } catch (_: Throwable) {
            when (container) {
                is LinearLayout -> LinearLayout.LayoutParams(width, height)
                is FrameLayout -> FrameLayout.LayoutParams(width, height)
                else -> ViewGroup.LayoutParams(width, height)
            }
        }
        // Fresh params start at 0, so a zero inset is already correct. Only a flowing strip uses it.
        if (inset != 0 && container is LinearLayout && lp is ViewGroup.MarginLayoutParams) {
            if (container.layoutDirection == View.LAYOUT_DIRECTION_RTL) lp.rightMargin = inset
            else lp.leftMargin = inset
        }
        return lp
    }

    /** False when [lp] belongs to a different parent type (a cross-container move kept stale params). */
    private fun paramsFit(container: ViewGroup, lp: ViewGroup.LayoutParams): Boolean = when (container) {
        is LinearLayout -> lp is LinearLayout.LayoutParams
        is FrameLayout -> lp is FrameLayout.LayoutParams
        else -> try {
            lp.javaClass == container.generateLayoutParams(null as AttributeSet?)?.javaClass
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * Gives [view] its drawing size and the strip margin [inset].
     *
     * Re-assigning [View.layoutParams] requests a layout pass, and a layout pass that resizes the Rive
     * view is what used to take System UI down. The size is therefore touched only when it changed.
     * A spacing change updates the margin alone, which does not resize the drawing.
     */
    private fun assignBox(view: View, container: ViewGroup, side: Int, inset: Int) {
        val height = RingGeometry.elementHeightPx(side)
        val lp = view.layoutParams
        if (lp == null || !paramsFit(container, lp) || lp.width != side || lp.height != height) {
            view.layoutParams = layoutParamsFor(container, side, height, inset)
            view.requestLayout()
            return
        }
        if (container !is LinearLayout || lp !is ViewGroup.MarginLayoutParams) return
        val rtl = container.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val leading = if (rtl) lp.rightMargin else lp.leftMargin
        val trailing = if (rtl) lp.leftMargin else lp.rightMargin
        if (leading == inset && trailing == 0) return
        lp.leftMargin = if (rtl) 0 else inset
        lp.rightMargin = if (rtl) inset else 0
        view.layoutParams = lp
    }

    private fun applyExtraLayout(slot: ExtraBar) {
        val target = slot.container ?: return
        val view = slot.element?.ui ?: return
        try {
            val side = geometry.extraSidePx(target, slot.bar, slot.basePx)
            assignBox(view, target, side, ringInset(side))
            val battery = slot.stockBattery
            if (slot.qsCluster && battery != null) {
                // Same size as the main bar (slot.basePx is pinned there), never the cluster's 386 px.
                // The battery stays INVISIBLE with its real frame, so the element can sit on its end.
                anchorOnBattery(view, target, side, settings.offsetX, battery, alignEnd = true)
            } else if (slot.name == "shade header") {
                // No battery to anchor over: seat the shade copy on the physical right like the main
                // bar instead of the flow/left fallback, which put it at the header's start.
                place(view, target, slot.bar, side, settings.offsetX, slot.center, rightSeat = true)
            } else {
                place(view, target, slot.bar, side, settings.offsetX, slot.center)
            }
        } catch (t: Throwable) {
            L.w("${slot.name} layout: ${t.message}")
        }
    }

    /** FR-16: whether the percentage should be drawn — asked by the state monitor on every render. */
    val showPercent: Boolean get() = settings.showPercent

    /** 0 is the original percentage seat; 100 is fully raised. Asked on every render, so it moves live. */
    val percentHeight: Int get() = settings.percentHeight

    /** FR-15b: "auto", "black" or "white" — asked by the state monitor on every render. */
    val iconColor: String get() = settings.iconColor

    /** Whether Airplane mode may take the middle of the ring. Asked on every render. */
    val showAirplane: Boolean get() = settings.showAirplane

    /** How Do Not Disturb is drawn: "off", "middle", or "dots". Asked on every render. */
    val dndMode: String get() = settings.dndMode

    /** Whether Do Not Disturb may take the middle of the ring. Asked on every render. */
    val showDnd: Boolean get() = settings.showDnd

    /** Which cellular line the spheres follow on a dual-SIM phone: "auto", "sim1" or "sim2". */
    val simChoice: String get() = settings.simChoice

    /** When true, airplane mode turns the spheres into Wi-Fi, hiding them if Wi-Fi is off too. */
    val wifiDots: Boolean get() = settings.wifiDots

    /** Whether the Wi-Fi glyph inside the ring is drawn at all. */
    val showWifiGlyph: Boolean get() = settings.showWifiGlyph

    /** Whether the four cellular dots inside the ring are drawn at all. */
    val showCellDots: Boolean get() = settings.showCellDots

    /**
     * Resolves the stock battery host on [container] without looking at whether it - or its row - is
     * shown. The keyguard row is legitimately INVISIBLE at attach, so a visibility check here would
     * skip exactly the battery this hold exists for. A laid-out host wins; the exact battery id is the
     * fallback for a row that has not been measured yet.
     */
    private fun resolveStockBattery(container: View?): View? {
        val group = container as? ViewGroup ?: return null
        val ours = ourViews()
        val host = try {
            finder.findBatteryHost(group)
        } catch (t: Throwable) {
            L.w("stock battery host: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (host != null && ours.none { it === host }) return host
        val exact = try {
            finder.findBattery(group)
        } catch (t: Throwable) {
            L.w("stock battery id: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        return exact?.takeUnless { candidate -> ours.any { it === candidate } }
    }

    /** The owner holding [name]'s stock battery: the live slot, else the pending birth owner. */
    private fun stockOwner(name: String): Any =
        extras.firstOrNull { it.name == name }?.stockOwner
            ?: birthStockOwners.getOrPut(name) { Any() }

    /**
     * Applies the stock-battery hold for one surface from birth. It runs at attach and on every hide
     * pass (the row/container is the only thing consulted), never on the Rive view and never after an
     * `isReady`/box decision. A re-inflated battery replaces the previous identity instead of stacking.
     */
    private fun holdSurfaceStock(name: String, container: View?, known: View? = null) {
        if (!surfaceEnabled(name)) return
        // A re-inflated strip leaves the previous identity detached; only reuse the known view while
        // it still belongs to this container, otherwise adopt the row's current battery.
        val knownLive = known?.takeIf {
            it.isAttachedToWindow && (container == null || it === container ||
                isDescendantOf(it, container))
        }
        val battery = knownLive
            ?: resolveStockBattery(container)
            ?: surfaceStockBatteries[name]
            ?: known
            ?: return
        val ours = ourViews()
        if (ours.any { it === battery }) return
        val owner = stockOwner(name)
        val previous = surfaceStockBatteries[name]
        if (previous != null && previous !== battery) {
            runCatching { DuoStockHold.release(previous, owner) }
        }
        surfaceStockBatteries[name] = battery
        runCatching { DuoStockHold.hold(battery, owner) }
        logOnce.once("stockHold:$name:${System.identityHashCode(battery)}") {
            L.i(
                "Duo $name stock battery held: ${battery.javaClass.simpleName} " +
                    "id=${idNameOf(battery)} ${battery.width}x${battery.height} " +
                    "visibility=${battery.visibility}"
            )
        }
    }

    /** Releases one surface's hold (surface disabled or detached). */
    private fun releaseSurfaceStock(name: String) {
        val owner = extras.firstOrNull { it.name == name }?.stockOwner ?: birthStockOwners[name]
        if (owner == null) return
        birthStockOwners.remove(name)
        runCatching { DuoStockHold.releaseOwner(owner) }
        surfaceStockBatteries.remove(name)
    }

    /**
     * Test seam: runs the same birth-hold path an attach uses and returns the battery it held.
     * Production never calls this; it exists because the attach hooks around it are ROM-bound.
     */
    internal fun holdStockBatteryForTest(name: String, container: View): View? {
        holdSurfaceStock(name, container)
        return surfaceStockBatteries[name]
    }

    /**
     * Test seam: runs the birth row pass against a fake shade window. Production calls it from the
     * existing shade attach hooks only; it never runs from a layout/draw pass.
     */
    internal fun ensureShadeRowsBirthForTest(window: View, marker: View? = null) {
        // Element creation is ROM-bound; the idle test only needs the discovery/hold/hide cache.
        ensureShadeRowsBirth(window, marker = marker, attachElements = false)
    }

    /** Test seam: drives the panel path that a shade layout pass calls on every tick. */
    internal fun showSurfaceOwnerForTest() {
        showSurfaceOwner()
    }

    /** Test seam: clear the R32b counters so a test can measure one phase on its own. */
    internal fun resetIdleWorkCountersForTest() {
        shadeRowDiscoveryCount = 0
        shadeRowHideApplyCount = 0
        panelApplyWritesForTest = 0
    }

    /** Test seam: applies only the per-row Wi-Fi/mobile hide, exactly as a row's birth does. */
    internal fun hideShadeRowAtBirthForTest(name: String, row: ViewGroup) {
        applyRowHide(name, row)
    }

    /** Test seam: reads the ignored-slot list the birth hide put on [row]'s container. */
    internal fun rowIgnoredSlotsForTest(row: ViewGroup): Set<String>? {
        val container = IosV3IgnoredSlots.findRowContainer(row) ?: row
        return IosV3IgnoredSlots.readIgnored(container)
    }

    /** Test seam: the row remembered for [name] (null until a birth pass saw it). */
    internal fun birthRowForTest(name: String): ViewGroup? = birthRows[name]

    /** Test seam: the v3 surface the row hide was applied for [name]. */
    internal fun birthRowSurfaceForTest(name: String): IosV3Surface? = birthRowSurfaces[name]

    /** Test seam: the live extra element for [name], so a test can assert its identity is stable. */
    internal fun extraElementForTest(name: String): DuoElement? =
        extras.firstOrNull { it.name == name }?.element

    /** Test seam: the same readiness decision [applyPanelMode] uses for one-ring continuity. */
    internal fun targetExtraReadyForTest(name: String?): Boolean = targetExtraReady(name)

    /** Test seam: drives the same panel entry the SystemUI callback uses. */
    internal fun setPanelForTest(owner: String?, fraction: Float) {
        setPanelOwner(owner, fraction)
    }

    /** Test seam: the current single-owner visibility, without touching any view. */
    internal fun panelVisibilityForTest(): PanelVisibility =
        PanelSingleOwner.visibility(panelMode, panelOwner, keyguardOwnsSeat(), targetExtraReady(panelOwner))

    /**
     * Keeps the hold alive on the row/container after a vendor re-show, a re-inflate or a layout pass.
     * The battery is re-resolved from the same stock container; the Rive view is never touched.
     */
    private fun reassertStockHolds() {
        val strip = hideStrip ?: host
        val fresh = resolveStockBattery(strip)
        val previous = mainStockBattery
        if (fresh != null && fresh !== previous) {
            previous?.let { runCatching { DuoStockHold.release(it, this) } }
            mainStockBattery = fresh
        }
        mainStockBattery?.let { runCatching { DuoStockHold.hold(it, this) } }
        for (slot in extras.toList()) {
            holdSurfaceStock(slot.name, slot.stockContainer ?: slot.container, slot.stockBattery)
        }
        // R33: answer a vendor reset of a shade-window row's ignored-slot list without any add/remove.
        reassertShadeRows()
    }

    /**
     * FR-08/08b: hides the stock views per the user's choice — everything, or only what Duo replaces.
     * One place so the main bar, the keyguard bar and the shade header can never disagree.
     */
    private fun hideStock(
        container: ViewGroup,
        keep: View?,
        keepLayout: View? = null,
        owner: StockIconHider = hider,
        composeAnchor: View? = null,
        owned: Set<StockIconKind> = emptySet()
    ) {
        val ours = ourViews()
        // A Compose status bar: the stock battery may be a generic ComposeView rather than a `battery`
        // View. Resolve it structurally so the pass keeps its layout (INVISIBLE) instead of walking past it.
        val batteryHost = try {
            (composeAnchor ?: finder.findBatteryHost(container))?.takeUnless { it === keep }
        } catch (t: Throwable) {
            L.w("battery host resolve: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        logOnce.once("batteryHost:${System.identityHashCode(container)}") {
            if (batteryHost != null) {
                L.i("battery host hidden: ${batteryHost.javaClass.simpleName} " +
                    "id=${idNameOf(batteryHost)} ${batteryHost.width}x${batteryHost.height}")
            } else {
                L.i("battery host: none")
            }
        }
        if (settings.hideOtherIcons) {
            // The Compose anchor is never a View strip child; keep its layout so the bar it draws in
            // does not collapse.
            owner.hideAllExcept(container, keep, keepLayout ?: batteryHost, ours)
        } else {
            owner.hideReplaced(container, keep, keepLayout, ours, hiddenStockKeys, batteryHost, owned)
        }
        // The pass ignores a generic ComposeView by class, and a host resolved outside the strip is not
        // a child the passes reach; hide the resolved anchor with its layout kept in both modes.
        batteryHost?.let { owner.hideKeepLayout(it) }
    }

    /** The resource entry name for the battery-host log, or `-`/the hex id when it is unreadable. */
    private fun idNameOf(view: View): String {
        if (view.id == View.NO_ID) return "-"
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Throwable) {
            "0x${Integer.toHexString(view.id)}"
        }
    }

    /**
     * Hides a ROM's stock signal cluster that lives outside the icon strip (R11/R14).
     *
     * Honor and ColorOS keep the Wi-Fi/cellular cluster in a sibling of the strip, so [hideStock] never
     * reaches it. [ExtraStockScope] filters out ids that do not resolve, containers already `GONE`, and
     * any target that is (or contains) the strip/element. Only the hider's visibility/`0x0` path is
     * used - these are shared parents, so no sizing or fitting may run on them.
     *
     * Runs on the status-bar window only: the shipped hideContainerIds are status-bar siblings, so
     * shade/keyguard targets are not in this scope.
     */
    private fun hideExtraStockTargets() {
        val barRoot = root ?: return
        val exclude = hideStrip ?: host
        val targets = ExtraStockScope.targets(
            barRoot,
            rom,
            { name -> RomResources.id(context, rom, name) },
            exclude
        )
        for (view in targets) {
            try {
                hider.hide(view)
                logOnce.once("extra-stock:${view.id}:${view.javaClass.simpleName}") {
                    L.i("hid stock signal cluster outside the strip: ${view.javaClass.simpleName} " +
                        "id=0x${Integer.toHexString(view.id)}")
                }
            } catch (t: Throwable) {
                L.w("extra stock hide ${view.javaClass.simpleName}: " +
                    "${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /**
     * Hides the stock views of one extra bar.
     *
     * The QS cluster is not a strip whose every child Duo replaces: it holds the `statusIcons`
     * container and the battery (`batteryRemainingIcon`). Both are hidden explicitly through the
     * slot's own [StockIconHider], so each is restored exactly when the slot is dropped. The battery is
     * kept laid out (`INVISIBLE`) because its end is what the element is anchored to; the icons are
     * `GONE` + 0x0 like the main bar. A tree where neither view resolves falls back to the normal pass
     * rather than covering stock icons the module cannot restore.
     */
    private fun hideSlotStock(slot: ExtraBar, container: ViewGroup, keep: View?) {
        if (!slot.qsCluster) {
            // The battery may be a ComposeView on a Compose status bar, so resolve it structurally and
            // keep its layout instead of allowing the pass to walk past it and leave it visible.
            val batteryHost = try {
                finder.findBatteryHost(container)
                    ?: (slot.bar as? ViewGroup)?.let { finder.findBatteryHost(it) }
            } catch (t: Throwable) {
                L.w("slot battery host: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
            // The hide pass is Ready-gated; this binding keeps the birth hold's identity current so a
            // later re-show is answered on the same view. It is still a hold, not a visibility-only hide.
            batteryHost?.let {
                slot.stockBattery = it
                runCatching { DuoStockHold.hold(it, slot.stockOwner) }
            }
            hideStock(container, keep, keepLayout = batteryHost, owner = slot.stock, owned = slot.owned)
            return
        }
        val icons = (slot.stockStatusIcons ?: finder.findShadeStatusIcons(container).also {
            slot.stockStatusIcons = it
        }) as? ViewGroup
        val battery = slot.stockBattery ?: finder.findShadeBattery(container) ?: try {
            finder.findBatteryHost(container)
        } catch (t: Throwable) {
            L.w("shade battery host: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (battery != null) {
            slot.stockBattery = battery
            runCatching { DuoStockHold.hold(battery, slot.stockOwner) }
        }
        // Never hide the whole `statusIcons` container: it carries every icon in the cluster, so a
        // GONE container removes icons the user did not select and cannot be restored per icon.
        // Run the same per-icon pass as the main bar inside it instead.
        if (icons != null && icons !== keep) {
            hideStock(icons, keep, keepLayout = battery, owner = slot.stock, owned = slot.owned)
        }
        if (battery != null && battery !== keep) slot.stock.hideKeepLayout(battery)
        logOnce.once("shadeStock:${System.identityHashCode(container)}") {
            L.i("shade stock hidden statusIcons=${icons != null} battery=${battery != null} " +
                "container=${container.javaClass.simpleName}[${container.width}x${container.height}]")
        }
        if (icons == null || battery == null) {
            // Keep a resolved battery laid out: the element is anchored to its end, so the fallback
            // pass must not turn it GONE + 0x0 while the other view could not be resolved.
            hideStock(container, keep, keepLayout = battery, owner = slot.stock, owned = slot.owned)
        }
        // R3 A6: remember the outer cluster too, so the per-layout predicate can skip the nested
        // `statusIcons` walk when neither container nor a remembered hidden view changed.
        slot.stock.notePass(container)
    }

    /**
     * Adopts a live slot found on the same surface: point it at the new stock strip and hide that
     * strip's stock with the slot's own hider, keeping its layout. Without this a reused element can
     * leave the new bar's stock icons visible over it. The element itself is never moved or recreated.
     */
    private fun adoptLiveSlot(slot: ExtraBar, stock: ViewGroup) {
        if (slot.stockContainer !== stock) {
            slot.stockContainer = stock
            try {
                hideSlotStock(slot, stock, slot.element?.ui)
            } catch (t: Throwable) {
                L.w("adopt live slot stock: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        markSurface(slot.name)
    }

    /** FR-25: how long an arrival takes, in ms — asked by the monitor when it fires one. */
    val revealMs: Int get() = settings.revealMs

    // The Animations section (FR-25). The master gates the three individual switches.
    val animationsEnabled: Boolean get() = settings.animationsEnabled
    val arrivalEnabled: Boolean get() = settings.animationsEnabled && settings.arrivalEnabled
    val departureEnabled: Boolean get() = settings.animationsEnabled && settings.departureEnabled
    val chargingEnabled: Boolean get() = settings.animationsEnabled && settings.chargingEnabled

    /** FR-15: whether the charging bolt is drawn at all. Asked by the monitor on every render. */
    val showChargingBolt: Boolean get() = settings.showChargingBolt

    /** Whether a Punch Hole download may take over the ring. Asked by the monitor on every render. */
    val downloadProgressEnabled: Boolean get() = settings.downloadProgressEnabled

    /** Whether the main ring alternates its seat by one pixel each hour. Asked on every clock tick. */
    val burnInEnabled: Boolean get() = settings.burnInEnabled

    /** The main element's current burn-in nudge, derived from the wall clock and the toggle. */
    private fun burnInShiftNow(): Float =
        burnInShiftPx(settings.burnInEnabled, System.currentTimeMillis() / BURN_IN_HOUR_MS)

    /**
     * Re-applies the main ring's horizontal seat for the current burn-in hour.
     *
     * Called from the existing `ACTION_TIME_TICK` (and when the toggle changes), so the one-pixel
     * move costs one translation write and needs no timer, wake lock or render loop. It writes only
     * the translation: the view is never resized or reparented, and the QS/shade extras are untouched.
     */
    fun refreshBurnIn() {
        val view = element?.ui ?: return
        val target = host ?: return
        try {
            val side = geometry.sidePx(hideStrip ?: target, root)
            val frame = lockFrame
            if (ringLocked() && frame != null) {
                placeLocked(view, frame, side, settings.offsetX)
            } else {
                place(view, target, root, side, settings.offsetX, center = true, burnIn = true, rightSeat = true)
            }
        } catch (t: Throwable) {
            L.w("burn-in: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Shows or hides every element's view outright.
     *
     * The always-on display is a different thing from the lock screen, and the element was trying to be
     * both: the AOD cycles doze -> suspend -> off -> on several times a second, and each cycle re-laid
     * out the bar the element lives in, so it flickered. The AOD has its own minimal status bar, so the
     * honest answer is to take the element off the display while it is dozing rather than leave it
     * half-drawn.
     */
    fun setElementsVisible(on: Boolean) {
        val wasHidden = elementsHidden
        logOnce.once(if (on) "elements-visible" else "elements-hidden") {
            L.i("element views ${if (on) "shown" else "hidden"} on ${allElements().size} surface(s)")
        }
        if (!on) {
            // Drop a pending re-hide: the next show schedules a fresh one.
            if (rehidePosted) {
                element?.ui?.let { view ->
                    try {
                        view.removeCallbacks(rehideRunnable)
                    } catch (t: Throwable) {
                        L.w("rehide cancel: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
                rehidePosted = false
            }
            // Mark hidden first: a layout pass during the transition must not restore the stock icons.
            elementsHidden = true
        }
        for (target in allElements()) {
            try {
                target.ui.visibility = if (on) View.VISIBLE else View.GONE
                // Off screen means no drawing at all: a looping Rive idle animation would otherwise keep
                // advancing and drawing into a hidden view for the whole process lifetime (battery).
                target.setRenderActive(on)
            } catch (t: Throwable) {
                L.w("visibility: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        if (HidePassPolicy.resetOnShow(wasHidden, on)) {
            // Coming back after a screen-off/AOD cycle is a real change: give the guard a fresh budget
            // and re-hide the stock views the ROM re-inflated while the element was off the display.
            elementsHidden = false
            resetThrash()
            val view = element?.ui
            if (view != null && !rehidePosted) {
                rehidePosted = true
                try {
                    view.post(rehideRunnable)
                } catch (t: Throwable) {
                    rehidePosted = false
                    L.w("rehide schedule: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
    }

    /** FR-25: fires the arrival on every bar, so the lock screen wakes with the rest of the element. */
    fun revealAll(ms: Int) {
        for (target in allElements()) {
            try {
                target.reveal(ms)
            } catch (t: Throwable) {
                L.w("reveal: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /**
     * RIV-003: a 200 ms shake when charging first reaches 20 %. It is applied to the view, not to the
     * artboard, so Rive and Canvas shake by exactly the same amount; the per-state motion (the bolt's
     * journey and settle pulse) remains Rive's.
     */
    fun shakeAll() {
        // The 20 % charge shake is part of both the animation master and the charging-motion feature.
        if (!settings.animationsEnabled || !settings.chargingEnabled) return
        val amp = ChargeMotion.SHAKE_AMPLITUDE_DP * context.resources.displayMetrics.density
        for (target in allElements()) {
            val view = target.ui
            try {
                shakes.remove(view)?.cancel()
                val shake = ObjectAnimator.ofFloat(
                    view,
                    "translationX",
                    0f, -amp, amp, -amp * 0.6f, amp * 0.6f, 0f
                ).apply {
                    duration = ChargeMotion.SHAKE_MS
                    interpolator = LinearInterpolator()
                }
                shakes[view] = shake
                shake.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        view.translationX = 0f
                        if (shakes[view] === animation) shakes.remove(view)
                        // A layout that arrived during the shake was deferred; re-check it now.
                        flushSeatDirty()
                    }
                })
                shake.start()
            } catch (t: Throwable) {
                view.translationX = 0f
                L.w("charge shake: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /**
     * The live stock-icon inventory as the compact JSON the app lists (A4), or null before a bar
     * exists. The strip is preferred over the whole bar so the list is exactly what the hiding pass
     * walks; [root] is only a fallback for the first attach.
     */
    private fun stockIconInventory(): String? {
        val container = hideStrip ?: root ?: return null
        return try {
            StockIconKey.inventorySummary(container)
        } catch (t: Throwable) {
            L.w("stock icon inventory: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /**
     * Publishes [stockIconInventory] to the app once it changes. Every caller (attach, settings
     * refresh, hiding pass) may run on each layout, so the cached JSON is what keeps the channel quiet.
     */
    private fun publishStockIcons() {
        val now = SystemClock.uptimeMillis()
        if (now - lastStockPublishAt < 750L) return
        lastStockPublishAt = now
        val json = stockIconInventory() ?: return
        if (json == lastStockIconJson) return
        lastStockIconJson = json
        DuoSettingsClient.reportStockIcons(context, json)
    }

    /**
     * Applies the user's settings from the session that triggered this apply. [snapshot] is the same
     * immutable session the caller already read; when null (tests/legacy callers) one session is made.
     * A LAST_GOOD/NONE snapshot resolves through [DuoGuard.resolveRefresh], so a NONE answer keeps the
     * settings already in force instead of assigning [ModuleSettings.DEFAULT].
     */
    fun refreshSettings(applySavedSize: Boolean = false, snapshot: SettingsSnapshot? = null): ModuleSettings {
        val snap = snapshot ?: DuoGuard(context).session(IosAvailability.effective())
        val fresh = DuoGuard.resolveRefresh(settings, snap) ?: settings
        val previous = settings
        val changed = fresh != previous
        val hideModeChanged = changed &&
            (fresh.hideOtherIcons != previous.hideOtherIcons ||
                fresh.hiddenStockIcons != previous.hiddenStockIcons)
        // R27: the airplane choice and the middle occupant decide whether a renderer owns the stock
        // airplane. Either change must put the stock icons back before the next render decides again.
        val ownershipChanged = changed &&
            (fresh.showAirplane != previous.showAirplane ||
                fresh.middleSlot != previous.middleSlot)
        val surfaceModeChanged = changed &&
            (fresh.showInQs != previous.showInQs || fresh.showInShade != previous.showInShade)
        val burnInChanged = changed && fresh.burnInEnabled != previous.burnInEnabled
        // Pure decision: DESIGN always rebuilds, ENGINE always rebuilds, SIZE only live when asked for.
        val rebuild = LiveApply.plan(
            previous.designStyle, fresh.designStyle,
            appliedEngineMode, fresh.engineMode,
            appliedSizePercent, fresh.sizePercent,
            fresh.liveApply, element != null, applySavedSize
        )
        settings = fresh
        hiddenStockKeys = DuoPrefs.parseHiddenStockIcons(fresh.hiddenStockIcons).toSet()
        if (changed) {
            resetThrash()
            L.i("settings rev ${fresh.revision}: size ${fresh.sizePercent}%, offset ${fresh.offsetX}dp, " +
                    "percent=${fresh.showPercent}, percentHeight=${fresh.percentHeight}%, " +
                    "split=${fresh.splitIndicators}, lock=${fresh.lockRing}, icons=${fresh.indicatorsOffsetX}dp, " +
                    "edge=${fresh.edgePadding}%, " +
                    "rive=${fresh.useRive}, live=${fresh.liveApply}"
            )
        }
        if (rebuild != LiveRebuild.NONE) {
            // The live element loaded this drawing/engine/size once. A fresh attach is the only way to
            // change them without resizing a live Rive TextureView; DuoHook performs the rebuild in the
            // same settings apply. Nothing here restarts System UI.
            pendingRebuild = rebuild
            L.i("live change pending: $rebuild - the element will be rebuilt in place")
            return fresh
        }
        if (element == null) {
            // No main element yet: any extra created from now on must use the current drawing,
            // otherwise a QS/shade copy can be built with the default classic art and sit/size
            // differently from the main bar.
            geometry.applyDesignStyle(fresh.designStyle)
            appliedDesignStyle = DuoPrefs.normalizeDesignStyle(fresh.designStyle)
            appliedEngineMode = DuoPrefs.normalizeEngine(fresh.engineMode)
            appliedSizePercent = fresh.sizePercent
        }
        if (changed) {
            // A drag must not resize the Rive view (a live resize is what took System UI down); a
            // changed size with live apply on rebuilds through the host instead (see LiveApply).
            // Rotation is one saved size for the orientation now on screen, so it is applied here.
            if (applySavedSize) {
                geometry.applySize(fresh.sizePercent)
                appliedSizePercent = fresh.sizePercent
            }
            if (fresh.liveApply || applySavedSize) {
                applyLayout()
                syncIndicators()
                for (slot in extras) {
                    applyExtraLayout(slot)
                    syncExtraIndicators(slot)
                }
            } else {
                // The safe path: size and position are saved but wait for the next start. Gestures and
                // the clock's font are not geometry, so they can still change live.
                installAllGestures()
                L.i("live apply off - size/position take effect on the next start")
            }
            // The toggle is a translation-only change, so it can take effect even when size and
            // position are waiting for the next start.
            if (burnInChanged && !(fresh.liveApply || applySavedSize)) refreshBurnIn()
            clock.apply(root, settings.systemClockFont)
            if (hideModeChanged) applyHidingMode()
            if (ownershipChanged) resetOwnedHiding()
            if (surfaceModeChanged) applySurfaceSettings()
        }
        publishStockIcons()
        return fresh
    }

    /**
     * FR-08b: re-applies hiding after the user changed whether the other icons stay visible. The stock
     * views are put back first, so an icon that should now show is not left hidden, then the new pass
     * runs; the element stays exactly where it is.
     */
    private fun applyHidingMode() {
        if (!(element?.isReady ?: false)) return
        L.i("hiding mode changed (hideOtherIcons=${settings.hideOtherIcons}) - re-applying")
        hider.restore()
        extras.forEach { it.stock.restore() }
        reapplyHiding()
        publishStockIcons()
    }

    /**
     * R27: a live settings change that can change which stock kinds a renderer owns (the airplane
     * choice or the middle occupant) must not re-hide with the set the previous drawing owned. Put the
     * stock views back, then re-apply with empty owned sets so the next render recomputes from the new
     * middle mode: a stock airplane that Duo no longer draws is restored immediately, while Rive hides
     * it again only when it still draws it.
     */
    private fun resetOwnedHiding() {
        ownedMain = emptySet()
        extras.forEach { it.owned = emptySet() }
        airplaneOwnedHide = false
        hider.restore()
        extras.forEach { it.stock.restore() }
        if (element?.isReady == true) reapplyHiding()
        publishStockIcons()
    }

    /** Size and offset come from the settings, so reshaping the element needs no re-injection (FR-03/17). */
    private fun applyLayout() {
        val view = element?.ui ?: return
        val measureFrom = hideStrip ?: host ?: return
        try {
            val side = geometry.sidePx(measureFrom, root)
            geometry.noteMainSide(side)
            // assignBox only rewrites layoutParams when the box actually changed. Re-assigning them
            // (even to the same numbers) requests a layout pass, and a layout pass on the Rive
            // TextureView is what took System UI down on rotation.
            if (!ringLocked() || !holdRing(view, side)) {
                releaseRing(view, side)
                val target = host ?: return
                assignBox(view, target, side, ringInset(side))
                place(view, target, root, side, settings.offsetX, center = true, burnIn = true, rightSeat = true)
            }
            installRingGestures(view)
            indicators?.ui?.let { installIndicatorGestures(it) }
        } catch (t: Throwable) {
            L.w("applyLayout: ${t.message}")
        }
    }

    /**
     * Centers the ring in the status bar and leaves a spacer in the strip.
     *
     * The translation is written once, from the bar's own center. Nothing on the clock tick reads it
     * back: the bar does not move when the clock gets wider, so the ring does not either.
     * Returns false when that frame is not available yet, and the caller leaves the ring in the strip.
     */
    private fun holdRing(view: View, side: Int): Boolean {
        val barRoot = root ?: return false
        val strip = hideStrip
        holding = true
        try {
            return holdRingNow(view, side, barRoot, strip)
        } finally {
            holding = false
            // A layout that arrived during the lock attempt was deferred; re-check it now.
            flushSeatDirty()
        }
    }

    private fun holdRingNow(view: View, side: Int, barRoot: View, strip: ViewGroup?): Boolean {
        val frame = finder.findLockFrame(strip ?: view, barRoot)
        if (frame == null) {
            if (barRoot.width > 0) {
                lockAttempted = true
                logOnce.once("lock-frame") {
                    L.w("lock ring: no full-width status bar frame - the ring stays in the icon strip")
                }
            }
            return false
        }
        lockFrame = frame
        lockAttempted = true
        // The locked ring owns its own seat; no strip right-seat listener may move it back.
        forgetSeat(view)
        host = frame
        allowOverflow(frame)
        if (view.parent !== frame) {
            (view.parent as? ViewGroup)?.removeView(view)
            assignLockedBox(view, side)
            ensureInjectedViewId(view, frame)
            frame.addView(view)
        } else {
            assignLockedBox(view, side)
        }
        if (overlay) dropSpacer() else strip?.let { ensureSpacer(it, side) }
        placeLocked(view, frame, side, settings.offsetX)
        logOnce.once("lock-on") {
            L.i("ring locked to ${frame.javaClass.simpleName} ${frame.width}x${frame.height}")
        }
        return true
    }

    /** Puts the ring back in the icon strip and removes the spacer that was holding its slot. */
    private fun releaseRing(view: View, side: Int) {
        dropSpacer()
        lockFrame = null
        // A failed lock while the switch is still on must keep [lockAttempted], or the clock-tick
        // listener would retry the move forever. Turning the lock off is what clears it.
        if (!ringLocked()) lockAttempted = false
        val parent = flowHost ?: hideStrip ?: host ?: return
        if (view.parent !== parent) {
            (view.parent as? ViewGroup)?.removeView(view)
            // The lock frame used FrameLayout params; the strip is a LinearLayout. Regenerate before the
            // cross-container add or the strip receives params of the wrong type.
            view.layoutParams = layoutParamsFor(parent, side, RingGeometry.elementHeightPx(side), ringInset(side))
            ensureInjectedViewId(view, parent)
            parent.addView(view)
        }
        host = parent
        flowHost = parent
    }

    /** Top-left gravity, so the locked translation is measured from a stable edge in both LTR and RTL. */
    private fun assignLockedBox(view: View, side: Int) {
        val height = RingGeometry.elementHeightPx(side)
        val gravity = Gravity.LEFT or Gravity.TOP
        val lp = view.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.width == side && lp.height == height && lp.gravity == gravity &&
            lp.leftMargin == 0 && lp.rightMargin == 0 && lp.topMargin == 0 && lp.bottomMargin == 0
        ) return
        view.layoutParams = FrameLayout.LayoutParams(side, height).apply { this.gravity = gravity }
    }

    private fun placeLocked(view: View, frame: FrameLayout, side: Int, offsetDp: Int) {
        if (frame.width <= 0 || frame.height <= 0) return
        val density = context.resources.displayMetrics.density
        view.translationX = lockedTranslationX(
            0, frame.width, 0, frame.paddingLeft, side, offsetDp * density
        ) + burnInShiftNow()
        view.translationY = lockedTranslationY(
            0, frame.height, 0, frame.paddingTop, side
        )
    }

    /** An invisible slot with the ring's width and edge inset, inserted ahead of the icon cluster. */
    private fun ensureSpacer(strip: ViewGroup, side: Int) {
        val spacer = ringSpacer ?: View(context).also { created ->
            created.visibility = View.INVISIBLE
            created.isClickable = false
            created.isFocusable = false
            created.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            ringSpacer = created
        }
        if (spacer.parent !== strip) {
            (spacer.parent as? ViewGroup)?.removeView(spacer)
            // A rebuilt strip can differ in type from the one the spacer last lived in; give it params
            // generated by this parent before adding it.
            spacer.layoutParams = layoutParamsFor(
                strip, side, RingGeometry.elementHeightPx(side), iconSlotInset(side)
            )
            val cluster = indicators?.ui
            val index = if (cluster != null && cluster.parent === strip) strip.indexOfChild(cluster) else -1
            ensureInjectedViewId(spacer, strip)
            if (index >= 0) strip.addView(spacer, index) else strip.addView(spacer)
        }
        assignBox(spacer, strip, side, iconSlotInset(side))
    }

    /**
     * Updates the strip margin for the current middle occupant, without moving or resizing the ring.
     */
    private fun applyMiddleSlotSpace() {
        try {
            val measureFrom = hideStrip ?: host
            val main = element?.ui
            if (measureFrom != null && main != null) {
                val side = geometry.sidePx(measureFrom, root)
                if (ringLocked()) hideStrip?.let { ensureSpacer(it, side) }
                else host?.let { assignBox(main, it, side, ringInset(side)) }
            }
            for (slot in extras) {
                val target = slot.container ?: continue
                val view = slot.element?.ui ?: continue
                val side = geometry.extraSidePx(target, slot.bar, slot.basePx)
                assignBox(view, target, side, ringInset(side))
            }
        } catch (t: Throwable) {
            L.w("middle slot space: ${t.message}")
        }
    }

    /**
     * The ring's own strip margin.
     *
     * With a middle icon showing, this is the edge-spacing setting. With the slot empty, the margin
     * outside the ring's ink is handed back as well: that padding belonged to the icon.
     */
    private fun ringInset(side: Int): Int {
        val base = edgeInsetPx(side, settings.edgePadding)
        return if (middleSlotEmpty()) base - RingGeometry.outerSlackPx(side) else base
    }

    /**
     * The spacer left in the strip while the ring is centered.
     *
     * It exists to hold the middle icon. An empty slot keeps none of it, so the other status icons
     * close up instead of sitting beside a blank gap. A visible icon keeps the edge-spacing setting.
     */
    private fun iconSlotInset(side: Int): Int =
        edgeInsetPx(side, if (middleSlotEmpty()) 0 else settings.edgePadding)

    private fun middleSlotEmpty(): Boolean = laidOutMiddle == DuoMapping.MIDDLE_OFF

    /**
     * How far the icon cluster has to slide to stay put when [iconSlotInset] stops reserving the spacer.
     *
     * The cluster is the next child after the spacer and overlaps it with a negative margin. Collapsing
     * the spacer moves that child by the width that was reserved; this puts the drawing back. It is
     * passed to [place] as an absolute hold, never added to a previous translation.
     */
    private fun iconSlotHoldPx(side: Int): Int {
        if (!middleSlotEmpty() || ringSpacer?.parent == null) return 0
        return side * settings.edgePadding.coerceIn(0, 100) / 100
    }

    private fun dropSpacer() {
        val spacer = ringSpacer ?: return
        (spacer.parent as? ViewGroup)?.removeView(spacer)
        ringSpacer = null
    }

    /**
     * Records the pair a right-seat translation was computed from and installs the view's re-seat
     * listener. Reusing the same view/container updates the pair and the saved arguments; a view that
     * moved to a new container loses its old listener and gets a new one.
     */
    private fun rememberSeat(
        view: View,
        container: ViewGroup,
        windowRoot: View?,
        side: Int,
        offsetDp: Int,
        center: Boolean,
        burnIn: Boolean,
        holdPx: Int,
        clipRight: Int
    ) {
        val existing = seats[view]
        if (existing != null && existing.container === container) {
            existing.windowRoot = windowRoot
            existing.side = side
            existing.offsetDp = offsetDp
            existing.center = center
            existing.burnIn = burnIn
            existing.holdPx = holdPx
            existing.clipRight = clipRight
            existing.stamp = SeatStamp(container.width, view.left, clipRight)
            return
        }
        if (existing != null) {
            existing.container.removeOnLayoutChangeListener(existing.listener)
            seats.remove(view)
        }
        val target = SeatTarget(view, container, windowRoot, side, offsetDp, center, burnIn, holdPx,
            clipRight, SeatStamp(container.width, view.left, clipRight))
        seats[view] = target
        container.addOnLayoutChangeListener(target.listener)
    }

    /** Drops the seat, its listener and any pending flush for [view]; a view owns at most one seat. */
    private fun forgetSeat(view: View) {
        seatDirty.remove(view)
        val target = seats.remove(view) ?: return
        target.container.removeOnLayoutChangeListener(target.listener)
    }

    /** Drops every seat listener and pending flush (teardown). */
    private fun forgetAllSeats() {
        for (target in seats.values) {
            target.container.removeOnLayoutChangeListener(target.listener)
        }
        seats.clear()
        seatDirty.clear()
    }

    /**
     * The one re-seat owner. A layout that changed the (width, child left) pair re-runs [place] with the
     * saved arguments, translation only. While the ring is being moved onto the bar or a charge shake
     * owns translationX the view is remembered in [seatDirty] and re-applied by [flushSeatDirty].
     */
    private fun onSeatLayout(target: SeatTarget) {
        if (seats[target.view] !== target) return
        val stale = seatIsStale(
            target.stamp,
            target.container.width,
            target.view.left,
            nearestClipRight(target.view) ?: Int.MAX_VALUE
        )
        when (seatDecision(holding, shakes[target.view]?.isRunning == true, stale)) {
            SeatDecision.NONE -> seatDirty.remove(target.view)
            SeatDecision.DEFER -> seatDirty.add(target.view)
            SeatDecision.RESEAT -> {
                seatDirty.remove(target.view)
                place(
                    target.view,
                    target.container,
                    target.windowRoot,
                    target.side,
                    target.offsetDp,
                    target.center,
                    target.burnIn,
                    rightSeat = true,
                    holdPx = target.holdPx
                )
            }
        }
    }

    /** Re-applies seats whose layout arrived while holding/shaking owned translationX. */
    private fun flushSeatDirty() {
        if (seatDirty.isEmpty()) return
        for (view in seatDirty.toList()) {
            val target = seats[view]
            if (target == null || seats[target.view] !== target) {
                seatDirty.remove(view)
                continue
            }
            val stale = seatIsStale(
                target.stamp,
                target.container.width,
                view.left,
                nearestClipRight(view) ?: Int.MAX_VALUE
            )
            when (seatDecision(holding, shakes[view]?.isRunning == true, stale)) {
                SeatDecision.NONE -> seatDirty.remove(view)
                // Still owned by an animation/hold: keep it for the next flush; never write now.
                SeatDecision.DEFER -> Unit
                SeatDecision.RESEAT -> {
                    seatDirty.remove(view)
                    place(
                        target.view,
                        target.container,
                        target.windowRoot,
                        target.side,
                        target.offsetDp,
                        target.center,
                        target.burnIn,
                        rightSeat = true,
                        holdPx = target.holdPx
                    )
                }
            }
        }
    }

    /**
     * Screen right edge of the nearest clipping ancestor, or null. A clipping ancestor that clips to
     * padding bounds its children by [ViewGroup.getPaddingRight] too; take the tightest edge.
     */
    private fun nearestClipRight(view: View): Int? {
        var clipRight: Int? = null
        var parent = view.parent
        while (parent is ViewGroup) {
            if (parent.clipChildren) {
                val location = IntArray(2)
                try {
                    parent.getLocationOnScreen(location)
                } catch (_: Throwable) {
                    location[0] = parent.left
                    location[1] = parent.top
                }
                var right = location[0] + parent.width
                if (parent.clipToPadding) right -= parent.paddingRight
                val current = clipRight
                clipRight = if (current == null) right else minOf(current, right)
            }
            parent = parent.parent
        }
        return clipRight
    }

    /**
     * Moves [view] by [offsetDp] and, unless this is an overlay, centres it the way the ring is centred.
     * The ring and the icon cluster share this so a split layout cannot drift from the original one.
     */
    private fun place(
        view: View,
        container: ViewGroup,
        windowRoot: View?,
        side: Int,
        offsetDp: Int,
        center: Boolean,
        /** Only the main ring asks for this; extra surfaces keep their fixed seat. */
        burnIn: Boolean = false,
        /** Explicit right-seat (physical right edge) instead of the flow nudge. */
        rightSeat: Boolean = false,
        /** Icon-cluster spacer hold, folded into the one absolute seat (never added afterwards). */
        holdPx: Int = 0
    ) {
        val burnInShift = if (burnIn) burnInShiftNow() else 0f
        if (overlay && container === host) {
            // The parent is a plain FrameLayout that places children top-left, so the element is moved
            // onto the battery by translation. On One UI 8 the anchor is not a child of the hidden
            // strip, so this is what actually removes the stock cluster.
            forgetSeat(view)
            hideOverlayAnchor()
            anchorOnBattery(view, container, side, offsetDp, burnIn = burnInShift)
            return
        }
        // Normal mode is right-anchored: 0 sits on the physical right edge, negatives move left.
        // The seat is computed from the parent's actual width and the view's current left (a delta, so
        // an already flow-positioned view is not double-counted); the edge spacing is carried as the
        // right-hand padding. burnIn stays additive.
        val density = context.resources.displayMetrics.density
        val offsetPx = (offsetDp * density).toInt()
        val rtl = container.layoutDirection == View.LAYOUT_DIRECTION_RTL
        // edgeInsetPx is <= 0; flip it to a positive right-hand padding for the seat formula.
        val endPadding = -(if (container is LinearLayout) 0 else edgeInsetPx(side, settings.edgePadding))
        val parentWidth = container.width
        // The right seam (parent-width based seat) applies only when explicitly requested.
        // Indicators, and QS/shade extras that are battery-anchored, keep their flow nudge and never
        // recompute against the parent width.
        var seat: Int = if (rightSeat && parentWidth > 0) {
            rightSeatTranslationX(parentWidth, side, endPadding, offsetPx, view.left, rtl)
        } else {
            // Keep the unmeasured-parent fallback for the main view, and the old flow nudge for
            // non-main views (indicators/QS/shade extras). A right seat with no width yet is recorded
            // and re-derived by the layout listener once the container has a real width.
            offsetPx + (if (container is LinearLayout) 0 else edgeInsetPx(side, settings.edgePadding))
        }
        // Clipping is a hard bound: fit the translated view inside the nearest ancestor that clips it.
        // getLocationOnScreen includes the current translation, so subtract it to recover the view's
        // untranslated screen left. Translation only; nothing here resizes or reparents (C2).
        val clipRight = nearestClipRight(view)
        if (clipRight != null && view.width > 0) {
            val location = IntArray(2)
            try {
                view.getLocationOnScreen(location)
            } catch (_: Throwable) {
                location[0] = view.left
                location[1] = view.top
            }
            val viewScreenLeft = location[0] - view.translationX.toInt()
            seat = fitTranslationToClip(seat, viewScreenLeft, view.width, clipRight)
        }
        if (rightSeat) {
            rememberSeat(
                view,
                container,
                windowRoot,
                side,
                offsetDp,
                center,
                burnIn,
                holdPx,
                clipRight ?: Int.MAX_VALUE
            )
        } else {
            forgetSeat(view)
        }
        applySeat(view, seat.toFloat(), burnInShift, holdPx, rtl)
        // The strip sits low in the window, so centring on it wastes the space above. Centre the
        // ring in the whole status bar instead, which is what lets it grow to the window height.
        // The view is taller than the ring; the extra shift keeps the ring put and leaves the
        // raised percentage in the space above it.
        view.translationY = (if (center) geometry.windowCenterShiftY(container, windowRoot) else 0f) +
            RingGeometry.ringAnchorShiftY(side)
    }

    private fun installRingGestures(view: View) {
        ringGestures.install(
            view,
            settings.tapAction,
            settings.doubleTapAction,
            settings.longPressAction,
            singleTapOverrideActive = downloadTapActive
        )
    }

    private fun installIndicatorGestures(view: View) {
        indicatorGestures.install(
            view,
            settings.indicatorsTapAction,
            settings.indicatorsDoubleTapAction,
            settings.indicatorsLongPressAction
        )
    }

    private fun installAllGestures() {
        element?.ui?.let(::installRingGestures)
        indicators?.ui?.let(::installIndicatorGestures)
        for (slot in extras) {
            slot.element?.ui?.let(::installRingGestures)
            slot.indicators?.ui?.let(::installIndicatorGestures)
        }
    }

    /** While a download is visible, a ring single-tap belongs to the battery/download toggle. */
    fun setDownloadTap(active: Boolean, onTap: () -> Unit) {
        onDownloadRingTap = onTap
        if (downloadTapActive == active) return
        downloadTapActive = active
        installAllGestures()
    }

    private fun handleDownloadRingTap(): Boolean {
        if (!downloadTapActive) return false
        onDownloadRingTap?.invoke() ?: return false
        return true
    }

    /** The part the ring's view should draw for the current settings. */
    private fun ringPart(): DuoPart = if (settings.splitIndicators) DuoPart.RING else DuoPart.ALL

    /**
     * Adds or removes the icon-cluster view on the main bar. The ring's view stays where it was;
     * only its [DuoPart] changes, so turning the mode on does not rebuild the Rive surface that
     * already survived attach.
     */
    private fun syncIndicators() {
        val ring = element ?: return
        val container = clusterHome() ?: return
        ring.part = ringPart()
        if (!settings.splitIndicators) {
            drop(indicators, container)
            indicators = null
            return
        }
        val stageRoot = root ?: return
        indicators = ensureCluster(
            indicators,
            container,
            ring.ui,
            root,
            stageRoot,
            basePx = 0,
            center = true
        ) { indicators = it }
        // A settings change can create this view while QS is open; do not let its default alpha
        // show a second main-bar cluster over the QS surface.
        indicators?.ui?.alpha = if (mainBarVisible) 1f else 0f
        indicators?.setRenderActive(mainBarVisible)
    }

    /** The same cluster, for a keyguard bar or the shade header. */
    private fun syncExtraIndicators(slot: ExtraBar) {
        val ring = slot.element ?: return
        val container = slot.container ?: return
        ring.part = ringPart()
        if (!settings.splitIndicators) {
            drop(slot.indicators, container)
            slot.indicators = null
            return
        }
        val stageRoot = slot.bar ?: container
        slot.indicators = ensureCluster(
            slot.indicators,
            container,
            ring.ui,
            slot.bar,
            stageRoot,
            slot.basePx,
            slot.center,
            alignOverlay = true,
            clampSize = slot.name != "qs header"
        ) { slot.indicators = it }
        // The split view is a second drawing of the same row; it must never outlive the row's alpha.
        val rowAlpha = slot.element?.ui?.alpha ?: 0f
        slot.indicators?.ui?.alpha = rowAlpha
        slot.indicators?.setRenderActive(rowAlpha > 0f)
    }

    /**
     * Returns the icon-cluster view for one bar, creating it the first time the split layout is on.
     * [assign] publishes it before the ready callback, so a hiding pass can already see the view.
     */
    private fun ensureCluster(
        existing: DuoElement?,
        container: ViewGroup,
        ringView: View,
        windowRoot: View?,
        stageRoot: View,
        basePx: Int,
        center: Boolean,
        alignOverlay: Boolean = false,
        clampSize: Boolean = false,
        assign: (DuoElement?) -> Unit
    ): DuoElement? {
        fun sideFor(container: ViewGroup, windowRoot: View?): Int =
            if (clampSize) geometry.extraSidePx(container, windowRoot, basePx)
            else geometry.sidePx(container, windowRoot, basePx)

        existing?.let { cluster ->
            val ui = cluster.ui
            val liveParent = ui.parent as? ViewGroup
            if (liveParent != null && slotInSameWindow(ui.rootView, container.rootView)) {
                // Live element in this window: do not seatBeside/remove/add. Adopt its current parent
                // and only place/align. `seatBeside` is the only path that may reorder, so it is never
                // used for a cached Rive view.
                val liveContainer = liveParent
                val side = sideFor(liveContainer, windowRoot)
                place(
                    ui,
                    liveContainer,
                    windowRoot,
                    side,
                    settings.indicatorsOffsetX,
                    center,
                    rightSeat = false,
                    holdPx = iconSlotHoldPx(side)
                )
                if (alignOverlay) alignIndicatorOverlay(ui, ringView, liveContainer)
                installIndicatorGestures(ui)
                logOnce.once("reuse:cluster:${System.identityHashCode(liveParent)}") {
                    L.i("cluster reuse attached slot parent=${liveParent.javaClass.simpleName}")
                }
                return cluster
            }
            // Detached, or left in the old rotation window: a cached Rive view is never reparented.
            // Drop it once and fall through to create exactly one replacement in this window.
            L.i(
                "cluster dropping stale view (attached=${ui.isAttachedToWindow}, " +
                    "parent=${liveParent?.javaClass?.simpleName ?: "none"})"
            )
            drop(cluster, container)
            assign(null)
        }
        val side = sideFor(container, windowRoot)
        val stage = appliedStage
        if (stage == DuoGuard.OFF) return null
        val candidate = createElement(stageRoot, stage, DuoPart.INDICATORS)
        // A LinearLayout would otherwise reserve a second slot and shove the clock. The cluster keeps
        // no strip space of its own; edge spacing belongs to the ring. Overlay parents stack children,
        // so the margin is only for the strip.
        candidate.ui.layoutParams = layoutParamsFor(
            container, side, RingGeometry.elementHeightPx(side), edgeInsetPx(side, 0)
        )
        val index = container.indexOfChild(ringView)
        ensureInjectedViewId(candidate.ui, container)
        if (index >= 0) container.addView(candidate.ui, index + 1) else container.addView(candidate.ui)
        assign(candidate)
        allowOverflow(container)
        place(
            candidate.ui,
            container,
            windowRoot,
            side,
            settings.indicatorsOffsetX,
            center,
            rightSeat = false,
            holdPx = iconSlotHoldPx(side)
        )
        if (alignOverlay) alignIndicatorOverlay(candidate.ui, ringView, container)
        installIndicatorGestures(candidate.ui)
        candidate.onReady {
            if (settings.animationsEnabled && settings.arrivalEnabled) {
                candidate.reveal(settings.revealMs)
            }
            L.i(
                "icon cluster injected (${side}px, offset ${settings.indicatorsOffsetX}dp, " +
                    "split=${settings.splitIndicators}, view=${candidate.ui.width}x${candidate.ui.height})"
            )
        }
        candidate.onFailed {
            L.w("icon cluster did not bind - drawing it with Canvas")
            val canvas = try {
                DuoCanvasView(context, DuoPart.INDICATORS, appliedDesignStyle).also { it.start() }
            } catch (t: Throwable) {
                L.e("icon cluster fallback failed: ${t.javaClass.simpleName}: ${t.message}")
                drop(candidate, container)
                assign(null)
                return@onFailed
            }
            swap(container, candidate, canvas, ringView)
            assign(canvas)
            place(canvas.ui, container, windowRoot, side, settings.indicatorsOffsetX, center, rightSeat = false)
            if (alignOverlay) alignIndicatorOverlay(canvas.ui, ringView, container)
            installIndicatorGestures(canvas.ui)
            canvas.onReady {
                if (settings.animationsEnabled && settings.arrivalEnabled) {
                    canvas.reveal(settings.revealMs)
                }
            }
        }
        return candidate
    }

    /**
     * On an overlay parent the Rive indicator cluster must share the ring's position; a flow parent
     * seats it beside the ring. Without this the QS 5G/cell icons drew at the left edge over the
     * carrier name (measured on CPH2747).
     */
    private fun alignIndicatorOverlay(view: View, ring: View, container: ViewGroup) {
        // Extras are anchored, not flowed: the QS/shade indicator view must sit exactly on the ring
        // even when the parent is a LinearLayout (the shade header is one). Setting x/y after layout
        // is what removes the measured 30 px offset (QS) and the left-edge 5G (shade).
        val align = Runnable {
            try {
                if (view.isAttachedToWindow && ring.isAttachedToWindow && view.parent === ring.parent) {
                    view.x = ring.x
                    view.y = ring.y
                } else {
                    view.translationX = ring.translationX +
                        settings.indicatorsOffsetX * context.resources.displayMetrics.density
                    view.translationY = ring.translationY
                }
            } catch (t: Throwable) {
                L.w("indicator align: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        view.post(align)
        // The ring may be anchored once more after this first post (the QS hide pass runs after
        // layout), which left the indicator view exactly 31 px behind it in the measured QS tree.
        // One delayed pass after that final anchor aligns both; it is not a per-frame tracker.
        view.postDelayed(align, 120L)
    }

    /** Replaces [from] with [to] in [container], keeping it next to the ring. */
    private fun swap(container: ViewGroup, from: DuoElement, to: DuoElement, ringView: View) {
        val index = container.indexOfChild(from.ui).takeIf { it >= 0 }
            ?: (container.indexOfChild(ringView) + 1).takeIf { it > 0 }
        try {
            from.teardown()
            container.removeView(from.ui)
        } catch (t: Throwable) {
            L.w("cluster swap remove: ${t.message}")
        }
        to.ui.layoutParams = from.ui.layoutParams
        ensureInjectedViewId(to.ui, container)
        if (index != null && index <= container.childCount) container.addView(to.ui, index)
        else container.addView(to.ui)
    }

    private fun drop(view: DuoElement?, container: ViewGroup?) {
        view ?: return
        forgetSeat(view.ui)
        try {
            (view.ui.parent as? ViewGroup ?: container)?.removeView(view.ui)
            view.teardown()
        } catch (_: Throwable) {
        }
    }

    /**
     * A container this host may inject into. The normal path needs a laid-out, VISIBLE, attached
     * container. The birth path only needs it attached: the measured collapsed shade header is laid
     * out while INVISIBLE, and its element must exist before the panel opens (R33).
     */
    private fun containerUsable(container: ViewGroup?, birth: Boolean = false): Boolean =
        container != null && container.width > 0 && container.isAttachedToWindow &&
            (birth || container.visibility == View.VISIBLE)

    /** A shade-window row that exists in the window; visibility/isShown/box-ready are not required. */
    private fun birthClusterReady(container: ViewGroup?): Boolean =
        container != null && container.isAttachedToWindow

    /** True only while the slot's element is still the container's child and attached to a window. */
    private fun slotElementAttached(slot: ExtraBar?, container: ViewGroup?): Boolean {
        val ui = slot?.element?.ui ?: return false
        if (container == null) return false
        return slotOwnsHost(container, ui.parent as? View, ui.isAttachedToWindow, container)
    }

    /** The one *live* slot currently on [target], whether it draws there or hides that stock surface. */
    private fun liveSlotIn(target: ViewGroup): ExtraBar? {
        val window = target.rootView
        return extras.firstOrNull {
            val ui = it.element?.ui
            liveSlotSurface(
                containerMatch = it.container === target,
                stockMatch = it.stockContainer === target,
                elementAttached = ui?.isAttachedToWindow == true,
                sameWindow = slotInSameWindow(ui?.rootView, window)
            )
        }
    }

    /**
     * A same-named slot whose element is still attached to [windowRoot]'s window, regardless of its
     * container inside that window. A view left in the old rotation window is not live for this one;
     * [ensureSlotAvailable] drops it so the new window can build its one replacement.
     */
    private fun liveSlotFor(name: String, windowRoot: View?): ExtraBar? {
        val window = windowRoot?.rootView ?: return null
        val slot = extras.firstOrNull { it.name == name } ?: return null
        val ui = slot.element?.ui ?: return null
        val parent = ui.parent as? ViewGroup ?: return null
        if (!slotSharesWindow(ui.isAttachedToWindow, ui.rootView, window)) return null
        // Adopt the live parent instead of reparenting or recreating.
        slot.container = parent
        return slot
    }

    /** Drop only detached bookkeeping slots bound to [target]; never a live Duo. */
    private fun dropDetachedSlotsFor(target: ViewGroup) {
        for (slot in extras.toList()) {
            if (slot.container === target && !slotElementAttached(slot, target)) {
                L.i("shade dropping detached slot ${slot.name} from " +
                    "${target.javaClass.simpleName} - no live Duo touched")
                dropSlot(slot)
            }
        }
    }

    /**
     * Ensure a same-named slot is available: true if none or dropped; false if still live in this
     * window. A slot attached to another (old rotation) window is stale here and must be dropped, or
     * it would block the new window forever and leave its ring in the dead window.
     */
    private fun ensureSlotAvailable(slotName: String, windowRoot: View?): Boolean {
        val slot = extras.firstOrNull { it.name == slotName } ?: return true
        val ui = slot.element?.ui
        val liveParent = ui?.parent as? ViewGroup
        val window = windowRoot?.rootView
        if (ui != null && liveParent != null &&
            slotSharesWindow(ui.isAttachedToWindow, ui.rootView, window)
        ) {
            // Live in this window regardless of the resolved target: adopt the live parent.
            slot.container = liveParent
            logOnce.once("reuse:$slotName:${System.identityHashCode(liveParent)}") {
                L.i("$slotName reuse attached slot parent=${liveParent.javaClass.simpleName}")
            }
            return false
        }
        L.i("shade dropping stale slot $slotName - no live Duo in this window")
        dropSlot(slot)
        return true
    }

    /** Removes a slot completely: its views, its element, its hidden stock views and its bookkeeping. */
    private fun dropSlot(slot: ExtraBar) {
        val element = slot.element
        try {
            drop(slot.indicators, slot.container)
            slot.indicators = null
            drop(slot.element, slot.container)
            slot.element = null
            slot.stock.restore()
        } finally {
            // Release this slot's exact hold claim. If a replacement slot already took the same
            // battery with its own owner, the stock view stays held for that slot.
            runCatching { DuoStockHold.releaseOwner(slot.stockOwner) }
            if (birthStockOwners[slot.name] === slot.stockOwner) birthStockOwners.remove(slot.name)
            if (surfaceStockBatteries[slot.name] === slot.stockBattery) {
                surfaceStockBatteries.remove(slot.name)
            }
            if (element != null) surfaces.releaseElement(surfaceForSlot(slot.name), element)
            extras.remove(slot)
        }
    }

    /**
     * Runs [attach] for a replacement while keeping the working slot available: the old slot leaves the
     * bookkeeping only for the attempt, is torn down once the new one is in place, and is put back when
     * the attempt fails. That way a failed replacement can neither hide stock icons nor lose the old one.
     */
    private fun replaceSlot(previous: ExtraBar?, attach: () -> Boolean): Boolean {
        previous ?: return attach()
        extras.remove(previous)
        val attached = try {
            attach()
        } catch (t: Throwable) {
            L.w("${previous.name} replacement: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        if (attached) {
            logOnce.once("slot-replaced:${previous.name}") {
                L.i("${previous.name}: replaced by a new slot - dropping the previous element and restoring its stock icons")
            }
            dropSlot(previous)
        } else {
            extras.add(previous)
        }
        return attached
    }

    /** Lets the element draw outside the 61 px icon strip, up to the status bar window's bounds. */
    private fun allowOverflow(view: View) {
        var v: View? = view
        while (v is ViewGroup) {
            v.clipChildren = false
            v.clipToPadding = false
            v = v.parent as? View
        }
    }

    /**
     * Feeds a status-bar touch to the element's gestures when it lands on the element (FR-05/18).
     *
     * Called from a `dispatchTouchEvent` hook on the status bar, above the point where the bar swallows
     * touches, because the injected view never receives them. See [ElementGestures.handle].
     */
    fun handleElementTouch(event: MotionEvent): Boolean {
        val ringViews = listOfNotNull(element?.ui)
        val indicatorViews = listOfNotNull(indicators?.ui)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // The two views can overlap at their transparent artboard edges. The detached icon view
            // is visually on top, so it owns that overlap and a ring action cannot also run there.
            touchPart = when {
                settings.splitIndicators && indicatorGestures.contains(
                    event,
                    indicatorViews,
                    ElementGestures.HitRegion.INDICATORS
                ) ->
                    DuoPart.INDICATORS
                ringGestures.contains(
                    event,
                    ringViews,
                    if (settings.splitIndicators) ElementGestures.HitRegion.RING
                    else ElementGestures.HitRegion.VIEW
                ) -> DuoPart.RING
                else -> null
            }
        }
        val handled = when (touchPart) {
            DuoPart.INDICATORS -> indicatorGestures.handle(event, indicatorViews)
            DuoPart.RING -> ringGestures.handle(event, ringViews)
            else -> false
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touchPart = null
        }
        return handled
    }

    /**
     * Records a surface root in the shared registry. Any re-adoption (a new window, a re-inflated
     * strip, a root that is no longer attached) re-arms the hide/re-assert budget (D9) so a transient
     * boot failure cannot silence a piece for the rest of the process.
     */
    private fun adoptSurfaceRoot(
        surface: StatusSurface,
        root: View,
        live: Boolean
    ): SurfaceRegistry.Adoption {
        // R27-A1: every adopted surface also owns a tint fact, seeded from its own stock icons.
        BarTint.registerSurface(root)
        val adoption = surfaces.adopt(surface, root, live)
        if (adoption.action != SurfaceRegistry.Action.SAME) {
            resetThrash()
            // First attachment and a liveness transition are covered by the existing attach logs; only
            // a real root replacement is news, so a healthy steady OxygenOS session gains no new line.
            if (adoption.action == SurfaceRegistry.Action.CHANGED) {
                L.i("surface ${surface.wire} root changed (generation ${adoption.generation})")
            }
        }
        return adoption
    }

    /**
     * R27-A1: fills a surface entry only when the hook has not already adopted a root for it, so a
     * downstream attach cannot churn the root the hook recorded. The actual container is always
     * registered and seeded for its tint.
     */
    private fun adoptSurfaceIfMissing(surface: StatusSurface, root: View) {
        if (surfaces.root(surface) == null) {
            adoptSurfaceRoot(surface, root, root.isAttachedToWindow)
        }
        BarTint.registerSurface(root)
        BarTint.seedSurface(root)
    }

    /**
     * M15/C2: the main bar owns the slot width. A re-pinned width while an extra slot is being reused
     * means the extra must be rebuilt, never resized live (a live Rive resize took System UI down).
     */
    private fun slotSizeChanged(slot: ExtraBar, name: String): Boolean {
        val pinned = geometry.slotBasePx
        if (pinned <= 0 || slot.basePx == pinned) return false
        L.i("$name size owner changed (${slot.basePx} -> $pinned) - rebuilding")
        return true
    }

    /**
     * One element per surface. The registry returns the previous owner when a different element claims
     * the same surface; it is removed and torn down so two copies can never draw (doubled icons).
     */
    private fun claimSurface(surface: StatusSurface, element: DuoElement) {
        val previous = surfaces.claim(surface, element)
        if (previous == null || previous === element) return
        // The registry records the one owner. Removal stays with the existing drop paths: a
        // `replaceSlot` attempt deliberately holds its old slot out of `extras` while the new element
        // is built, and tearing that orphan down here would double-drop it on success.
        L.w("surface ${surface.wire}: a new element replaced the previous owner")
    }

    /**
     * Finds `system_icons`, injects the Duo element, hides what it replaces. True on success.
     *
     * How far this goes is decided by the guard, not by the caller: stage 0 does nothing at all, stage 1
     * draws with plain Canvas (no native code in the path), stage 2 uses Rive when the runtime and the
     * window both allow it and falls back to Canvas when they do not. The stock icons are hidden only for
     * an element that reports itself ready, so a failure leaves the stock status bar untouched rather
     * than empty (FR-21).
     */
    fun attach(statusBarRoot: View, snapshot: SettingsSnapshot? = null): Boolean {
        Breadcrumb.step("attach:begin")
        // One session owns the stage for this attach; extra bars reuse [appliedStage] afterwards.
        val snap = snapshot ?: guard.session(IosAvailability.effective())
        // R4/A1: the root identity, not `element != null`, decides whether the live element may be
        // kept. The registry records every re-adoption and the caller re-arms the hide budget.
        val windowRoot = statusBarRoot.rootView
        adoptSurfaceRoot(StatusSurface.HOME, windowRoot, statusBarRoot.isAttachedToWindow)
        // R27-A1: seed the home surface before the element is added, so the first frame already
        // matches the icons that are on screen (never the day/night guess).
        BarTint.seedSurface(windowRoot)
        val liveUi = element?.ui
        val sameWindow = liveUi != null && liveUi.isAttachedToWindow &&
            liveUi.rootView === windowRoot
        when (LiveApply.attachAction(element != null, pendingRebuild, sameWindow)) {
            LiveAttachAction.KEEP -> return true
            // Consume the deferred plan through the one safe rebuild path. Its teardown nulls the
            // element before it calls attach() again, so the nested attach takes CREATE, not REBUILD.
            LiveAttachAction.REBUILD -> return rebuildForLiveSettings(statusBarRoot, snapshot = snapshot)
            // The element is still attached to the previous rotation/second window. Drop it (and its
            // stock restore) before the fresh attach; CREATE below would otherwise leave the old view
            // in the dead tree and the dump would still say "attached" (A1).
            LiveAttachAction.STALE -> {
                L.i("attach: element belongs to a previous window - replacing it")
                teardown(restoreStock = true, resetGeometry = true)
            }
            LiveAttachAction.CREATE -> Unit
        }
        return try {
            val stage = snap.stage
            if (stage == DuoGuard.OFF) {
                logOnce.once("gate") {
                    L.i("gated off - enable with: ${guard.enableHint}")
                }
                Breadcrumb.step("attach:failed")
                return false
            }
            appliedStage = stage
            // A fresh attach is a real change: clear any previous suppress/restore backoff (IOS-LAG).
            resetThrash()
            composeStockAnchor = null
            var target = finder.findStatusIconsHost(statusBarRoot)
            var composeAnchor: View? = null
            if (target == null) {
                // Android 17 AOSP draws the status bar icons with Compose: there is no View strip to
                // inject into, only a `ComposeView`. The element is drawn in the surrounding ViewGroup
                // and anchored on that Compose view, which is hidden with INVISIBLE so it keeps its place.
                val compose = finder.findComposeIconView(statusBarRoot)
                val parent = compose?.parent as? ViewGroup
                if (compose != null && parent != null) {
                    L.i("Compose status bar: no View strip; drawing in ${parent.javaClass.simpleName} " +
                            "and hiding ${compose.javaClass.simpleName}")
                    composeAnchor = compose
                    composeStockAnchor = compose
                    target = parent
                }
            }
            if (target == null) {
                L.w("system_icons not found - status bar left untouched")
                Breadcrumb.step("attach:failed")
                return false
            }
            Breadcrumb.step("attach:host")
            root = statusBarRoot
            hideStrip = target
            // Pin the slot width now, while the battery view still has its real width: once the stock
            // icons are hidden it reads 0 and the fallback would change the size mid-session.
            val basePx = geometry.measuredWidth(target)
            refreshSettings(snapshot = snap)
            // The drawing is captured for this run just like the slot base: the Rive view loads its
            // artwork once, so the optical scale must match the art it was created with.
            geometry.applyDesignStyle(settings.designStyle)
            appliedDesignStyle = DuoPrefs.normalizeDesignStyle(settings.designStyle)
            appliedEngineMode = DuoPrefs.normalizeEngine(settings.engineMode)
            val candidate = createElement(statusBarRoot, stage, ringPart())
            Breadcrumb.step("attach:create")
            // Capture the size for this element. A live size change rebuilds through the host instead
            // (see LiveApply); resizing the Rive view live used to take System UI down.
            geometry.capture(settings.sizePercent, basePx)
            appliedSizePercent = settings.sizePercent
            logOnce.once("facts") {
                DuoSbFacts.report(context, statusBarRoot, target, geometry.widthPx(target))
            }
            // The element's real parent: the strip, unless the ROM's strip is a custom container that
            // refuses foreign children. HyperOS 3's MiuiStatusBatteryContainer measured it 0x0 - the icons
            // hid and nothing drew - so there the element goes into a plain FrameLayout ancestor and is
            // anchored over the battery.
            var parent = finder.chooseElementParent(target, statusBarRoot)
            overlay = parent !== target
            // Anchor on the battery when there is one; on a Compose bar there is no battery id, so the
            // Compose icon view is the anchor instead (it keeps its layout, hidden with INVISIBLE).
            anchorBattery = if (overlay) (finder.findBattery(target) ?: composeAnchor) else null
            if (overlay && anchorBattery == null) {
                // No battery to anchor to: fall back to the strip rather than draw at a random spot.
                overlay = false
            }
            // Samsung One UI 8 (Android 16): the AOSP `system_icons` is a dead stub and the real cluster is
            // a `CombinedStatusView` drawn beside it. Injecting into the stub drew a 0x0 element and hid
            // nothing (SM-S948N). When the strip is a stub and that view exists, anchor on it and draw in
            // the bar's own FrameLayout layer. Gated on both conditions, so no other ROM reaches this path.
            val combined = finder.findCombinedStatusView(statusBarRoot)
            if (combined != null && finder.isStubStrip(target)) {
                parent = finder.findOverlayContainer(target, statusBarRoot)
                overlay = true
                overlayOnCombined = true
                anchorBattery = combined
                L.i("One UI 8 layout: strip ${target.javaClass.simpleName} is a stub - drawing in " +
                        "${parent.javaClass.simpleName} anchored over ${combined.javaClass.simpleName}")
            }
            L.i("element container: ${parent.javaClass.simpleName}" +
                    if (overlay) " (overlay on ${anchorBattery?.javaClass?.simpleName}, strip ${target.javaClass.simpleName})" else "")
            // Capture the anchor's visibility before the first hide, not after it has been set INVISIBLE.
            rememberAnchorVisibility()
            // Hold the stock battery from birth, independently of the element's ready/box state. The
            // hold preserves the slot, so the ring keeps the bounds it was about to be given.
            resolveStockBattery(target)?.let { battery ->
                mainStockBattery?.takeIf { it !== battery }?.let {
                    runCatching { DuoStockHold.release(it, this) }
                }
                mainStockBattery = battery
                runCatching { DuoStockHold.hold(battery, this) }
                logOnce.once("stockHold:home:${System.identityHashCode(battery)}") {
                    L.i(
                        "Duo stock battery held: ${battery.javaClass.simpleName} " +
                            "id=${idNameOf(battery)} ${battery.width}x${battery.height}"
                    )
                }
            }
            val container = if (overlay) parent else target
            val side = geometry.sidePx(target, root)
            allowOverflow(container)
            candidate.ui.layoutParams = layoutParamsFor(container, side)
            ensureInjectedViewId(candidate.ui, container)
            container.addView(candidate.ui)
            host = container
            flowHost = container
            element = candidate
            claimSurface(StatusSurface.HOME, candidate)
            container.requestLayout()
            candidate.ui.requestLayout()
            candidate.ui.alpha = if (mainBarVisible) 1f else 0f
            candidate.setRenderActive(candidate.ui.alpha > 0f)
            applyLayout()
            syncIndicators()
            clock.apply(root, settings.systemClockFont)
            // The stock icons are hidden and the first reveal fires only once the element reports itself
            // live. A Rive state machine binds *after* this method returns (it needs the view attached to a
            // window), so hiding here would cover an empty slot; Canvas reports ready immediately.
            candidate.onReady {
                Breadcrumb.step("attach:ready")
                if (candidate is DuoRiveView) Breadcrumb.step("rive:bind")
                when (judgeBox(
                    candidate.ui,
                    candidate.ui.parent === container || candidate.ui.parent === target ||
                        mainParentOk(candidate.ui),
                    "main",
                    { applyLayout() },
                    { restoreStockGuarded("Duo main position proof failed") }
                )) {
                    is BoxOutcome.Ready -> onElementReady(candidate, target)
                    is BoxOutcome.Pending, is BoxOutcome.Position -> Unit
                    is BoxOutcome.Failed -> verifyAttachedBox(candidate, target, 0)
                }
            }
            candidate.onFailed { onElementFailed(candidate, target) }
            verifyAttachedBox(candidate, target, 0)
            forgetAttemptsAfterSurvival(candidate)
            // A fresh element reads the current settings itself, so any pending rebuild is resolved.
            pendingRebuild = LiveRebuild.NONE
            Breadcrumb.step("attach")
            true
        } catch (t: Throwable) {
            L.e("attach failed: ${t.javaClass.simpleName}: ${t.message}")
            Breadcrumb.step("attach:failed")
            false
        }
    }

    /** True when [refreshSettings] found a change that needs a fresh element (see [LiveApply]). */
    fun hasPendingRebuild(): Boolean = pendingRebuild != LiveRebuild.NONE

    /**
     * Records a reason for the next [attach] to rebuild instead of returning true on the live element.
     * Never clobbers an existing plan: the first reason wins until the rebuild consumes it.
     */
    internal fun requestRebuild(plan: LiveRebuild) {
        pendingRebuild = LiveApply.nextPendingRebuild(pendingRebuild, plan)
    }

    /**
     * Applies a pending design/engine/size change by replacing the live element in-process.
     *
     * [attach] remains the only creation path, so this is a teardown that preserves the hidden stock
     * state and the captured geometry, followed by a fresh view (never a resize of a live Rive
     * TextureView - C2). The old renderer is paused by its own teardown (C8). Nothing here kills or
     * restarts System UI: on failure the stock bar is put back and the caller retries the attach.
     *
     * [forced] lets a live renderer change (BUG-4) use the same safe path without a pending settings
     * plan: the fresh attach reads the current stage, so stage 1 creates Canvas instead of the live
     * Rive view. A live Rive is never resized (C2). [snapshot] is the session that triggered the
     * rebuild; it is carried into [attach] so the rebuild does not re-read the provider.
     */
    fun rebuildForLiveSettings(
        barRoot: View,
        forced: LiveRebuild = LiveRebuild.NONE,
        snapshot: SettingsSnapshot? = null
    ): Boolean {
        val pending = pendingRebuild
        val plan = if (pending != LiveRebuild.NONE) pending else forced
        if (plan == LiveRebuild.NONE) return true
        val forcedOnly = pending == LiveRebuild.NONE
        val oldDesign = DuoPrefs.normalizeDesignStyle(appliedDesignStyle)
        val oldEngine = DuoPrefs.normalizeEngine(appliedEngineMode)
        val oldSize = appliedSizePercent
        L.i("live rebuild: $plan")
        // Arm the reset before teardown so the fresh element sees it on its very first ready pass.
        rebuiltAwaitingHideReset = true
        teardown(restoreStock = false, resetGeometry = false)
        val attached = try {
            attach(barRoot, snapshot)
        } catch (t: Throwable) {
            L.w("live rebuild attach: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        if (!attached) {
            // The old element is already gone, so never leave its stock icons hidden behind nothing.
            L.w("live rebuild failed - restoring the stock bar and retrying the attach (no restart)")
            try {
                hider.restore()
            } catch (t: Throwable) {
                L.w("live rebuild restore: ${t.javaClass.simpleName}: ${t.message}")
            }
            rebuiltAwaitingHideReset = false
            restoreAnchorVisibility()
            try {
                clock.restore()
            } catch (t: Throwable) {
                L.w("live rebuild clock restore: ${t.javaClass.simpleName}: ${t.message}")
            }
            return false
        }
        pendingRebuild = LiveRebuild.NONE
        if (!forcedOnly) {
            when (plan) {
                LiveRebuild.DESIGN ->
                    L.i("design $oldDesign -> ${DuoPrefs.normalizeDesignStyle(appliedDesignStyle)} applied live")
                LiveRebuild.ENGINE ->
                    L.i("engine $oldEngine -> ${DuoPrefs.normalizeEngine(appliedEngineMode)} applied live")
                LiveRebuild.SIZE -> L.i("size $oldSize% -> $appliedSizePercent% applied live")
                LiveRebuild.NONE -> Unit
            }
        }
        publishStockIcons()
        return true
    }

    /** The element is live: now it is safe to take the stock icons out and fire the reveal (FR-08/25). */
    private fun onElementReady(candidate: DuoElement, target: ViewGroup) {
        if (element !== candidate) return
        if (rebuiltAwaitingHideReset) {
            // A live rebuild kept the old hide state on purpose while there was no element. Reset it
            // here, synchronously before the fresh hide pass: the new pass then applies the current
            // hide mode and keys, and icons the old mode hid are put back first.
            try {
                hider.restore()
            } catch (t: Throwable) {
                L.w("live rebuild hide reset: ${t.javaClass.simpleName}: ${t.message}")
            }
            rebuiltAwaitingHideReset = false
            L.i("live rebuild: hide state reset before the fresh element hides")
        }
        val outcome = judgeBox(
            candidate.ui,
            mainParentOk(candidate.ui),
            "main",
            { applyLayout() },
            { restoreStockGuarded("Duo main position proof failed") }
        )
        when (outcome) {
            is BoxOutcome.Ready -> Unit
            is BoxOutcome.Pending, is BoxOutcome.Position -> return
            is BoxOutcome.Failed -> {
                L.w("Duo box: ${candidate.ui.width}x${candidate.ui.height} parent=${candidate.ui.parent?.javaClass?.simpleName ?: "none"} - not ready; falling back to Canvas")
                L.w("Duo box detail: target=${target.javaClass.simpleName} host=${host?.javaClass?.simpleName ?: "none"} " +
                        "shown=${candidate.ui.isShown} vis=${candidate.ui.visibility} " +
                        "attached=${candidate.ui.isAttachedToWindow} ready=${candidate.isReady}")
                if (candidate is DuoCanvasView) failCanvas(candidate, target, outcome, "onElementReady")
                else onElementFailed(candidate, target, boxFailure = true)
                return
            }
        }
        try {
            // R27: decide this surface's owned kinds before hiding. A renderer swap changes the set,
            // so restore first (the stock airplane comes back for Canvas) and then hide with the new
            // set (Rive hides it again).
            val previousOwned = ownedMain
            ownedMain = ownedStockKinds(lastMiddleMode, drawsMiddleAirplaneForSurface(null))
            if (previousOwned != ownedMain) hider.restore()
            airplaneOwnedHide = StockIconKind.AIRPLANE in ownedMain
            // Capture the anchor before hideStock/hideOverlayAnchor can make it INVISIBLE.
            rememberAnchorVisibility()
            // In overlay mode the element is not a child of the strip, so nothing is "kept" there; the
            // battery keeps its layout instead so the anchor stays valid (and survives rotation).
            hideStock(
                target,
                if (candidate.ui.parent === target) candidate.ui else null,
                if (overlay) anchorBattery else null,
                composeAnchor = composeStockAnchor,
                owned = ownedMain
            )
            hideExtraStockTargets()
            hideOverlayAnchor()
            // Hiding may have changed the strip's layout, so the overlay anchor is re-read after it.
            applyLayout()
            // A6: the arrival is its own optional feature. With it off the element simply appears at
            // full alpha; it must not borrow the reveal animation just because the bar attached.
            if (settings.animationsEnabled && settings.arrivalEnabled) {
                candidate.reveal(settings.revealMs)
            } else {
                candidate.ui.alpha = if (mainBarVisible || !panelIsOpen()) 1f else 0f
            }
            publishStockIcons()
            val width = candidate.ui.layoutParams?.width ?: 0
            L.i("Duo injected into ${target.javaClass.simpleName} (${width}px wide, ${settings.sizePercent}%)" +
                    if (overlay) " - overlaid over the battery" else "")
        } catch (t: Throwable) {
            L.w("onReady: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * The element cannot draw: Rive never bound its view model, or a bound element's box failed on a
     * shown bar (wrong parent or 0x0). Rather than leave an empty slot, it is replaced by the no-native
     * Canvas element, which draws the ring and the percentage from the same mapping (FR-21).
     */
    private fun onElementFailed(candidate: DuoElement, target: ViewGroup, boxFailure: Boolean = false) {
        if (element !== candidate) return
        // Finding 2: a Canvas that failed is final. Taking the Rive->Canvas fallback here would build
        // another Canvas on every failed proof and loop; keep the stock bar instead.
        if (canvasFailureIsFinal(candidate is DuoCanvasView)) {
            if (candidate is DuoCanvasView) {
                val outcome = judgeBox(
                    candidate.ui,
                    mainParentOk(candidate.ui),
                    "main",
                    { applyLayout() },
                    { restoreStockGuarded("Duo main position proof failed") }
                )
                if (outcome is BoxOutcome.Failed) failCanvas(candidate, target, outcome, "onElementFailed")
            }
            return
        }
        // B3: name the stage. The view recorded the first real reason; a box/host failure that did not
        // come through DuoRiveView still gets a stable code instead of an empty parenthesis.
        if (boxFailure) {
            RiveBindReport.recordIfAbsent("box", "box ${candidate.ui.width}x${candidate.ui.height} shown=${candidate.ui.isShown}")
        } else {
            RiveBindReport.recordIfAbsent("bind", "element not bound")
        }
        val failure = RiveBindReport.last()
        val reason = failure?.reason ?: (if (boxFailure) "box" else "bind")
        if (boxFailure) {
            L.w("Rive element not drawable - falling back to Canvas (reason=$reason)")
        } else {
            L.w("Rive element did not bind - falling back to Canvas (reason=$reason)")
        }
        // Tell the app so it can ask the user to send the log; this is the failure we most need evidence for.
        DuoSettingsClient.reportFallback(
            context,
            fallbackReportText(boxFailure, android.os.Build.MODEL, failure)
        )
        val canvas = try {
            DuoCanvasView(context, ringPart(), appliedDesignStyle).also { it.start() }
        } catch (t: Throwable) {
            L.e("Canvas fallback failed: ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        Breadcrumb.step("render:canvas")
        val container = host ?: target
        try {
            candidate.teardown()
            (candidate.ui.parent as? ViewGroup)?.removeView(candidate.ui)
        } catch (t: Throwable) {
            L.w("fallback remove: ${t.message}")
        }
        val width = geometry.widthPx(target)
        canvas.ui.layoutParams = layoutParamsFor(
            container, width, ViewGroup.LayoutParams.MATCH_PARENT, edgeInsetPx(width, settings.edgePadding)
        )
        ensureInjectedViewId(canvas.ui, container)
        container.addView(canvas.ui)
        container.requestLayout()
        canvas.ui.requestLayout()
        element = canvas
        // DuoCanvasView.reveal() is a no-op, and setMainBarVisible() is edge/idempotent. Apply the
        // current visibility here or a fallback that happens while QS/shade is open stays alpha=1.
        // A fallback during collapse (main hidden, panel closed) must be visible; keep panel-open
        // behavior (alpha 0 then revealed) intact.
        canvas.ui.alpha = if (mainBarVisible || !panelIsOpen()) 1f else 0f
        canvas.setRenderActive(canvas.ui.alpha > 0f)
        applyLayout()
        syncIndicators()
        canvas.onReady {
            if (hasBox(canvas.ui) && (canvas.ui.parent === container || canvas.ui.parent === target)) {
                onElementReady(canvas, target)
            } else {
                ensureCanvasBox(canvas, target, 0)
            }
        }
        ensureCanvasBox(canvas, target, 0)
        L.i("element: Canvas (fallback after Rive ${if (boxFailure) "did not draw" else "did not bind"})")
    }

    /**
     * What the proof says about a view right now. [Pending] and [Position] both mean "keep the
     * element, do not swap the renderer"; [Position] has already restored the stock icons and written
     * the one proof line after a failed re-seat.
     */
    private sealed class BoxOutcome {
        abstract val proof: BoxProofResult

        class Ready(override val proof: BoxProofResult) : BoxOutcome()
        class Pending(override val proof: BoxProofResult) : BoxOutcome()
        class Position(override val proof: BoxProofResult) : BoxOutcome()
        class Failed(override val proof: BoxProofResult) : BoxOutcome()
    }

    /** The main element may live in the strip, the overlay parent, or the bar root. */
    private fun mainParentOk(view: View): Boolean =
        view.parent === host || view.parent === hideStrip || view.parent === root

    /**
     * Rule 2: one proof decides readiness, deferral and failure. A not-shown but attached bar is
     * pending for every renderer (BUG-3). A position fault is re-seated once and then restored and
     * named; the renderer is never swapped for it.
     */
    private fun judgeBox(
        view: View,
        parentOk: Boolean,
        surface: String,
        reseat: () -> Unit,
        onBadPosition: () -> Unit
    ): BoxOutcome {
        var result = BoxProofCollector.prove(view, parentOk, surface)
        if (result.ok) return BoxOutcome.Ready(result)
        // A zero-alpha copy is intentionally hidden (panel hand-off): keep it, never hide stock over it.
        if (result.pending || result.failure == BoxFailure.ALPHA0) return BoxOutcome.Pending(result)
        if (result.failure.isPositionFault) {
            reseat()
            result = BoxProofCollector.prove(view, parentOk, surface)
            if (result.ok) return BoxOutcome.Ready(result)
            if (result.pending || result.failure == BoxFailure.ALPHA0) return BoxOutcome.Pending(result)
            if (result.failure.isPositionFault) {
                BoxProofReport.record(result)
                onBadPosition()
                return BoxOutcome.Position(result)
            }
        }
        return BoxOutcome.Failed(result)
    }

    /** True only when the view is proven, or safely deferred/positionally named. Used for visibility. */
    private fun proofKeepsStock(view: View): Boolean = try {
        val result = BoxProofCollector.prove(view, mainParentOk(view), "main")
        result.ok || result.pending || result.failure == BoxFailure.ALPHA0
    } catch (_: Throwable) {
        false
    }

    /** Bounded post-layout validation for an attached element. Falls back to Canvas on a 0x0 box. */
    private fun verifyAttachedBox(candidate: DuoElement, target: ViewGroup, frame: Int) {
        if (element !== candidate) return
        val outcome = judgeBox(
            candidate.ui,
            candidate.ui.parent === host || candidate.ui.parent === target ||
                mainParentOk(candidate.ui),
            "main",
            { applyLayout() },
            { restoreStockGuarded("Duo main position proof failed") }
        )
        when (outcome) {
            is BoxOutcome.Ready -> {
                if (candidate.isReady) onElementReady(candidate, target)
                return
            }
            is BoxOutcome.Pending, is BoxOutcome.Position -> return
            is BoxOutcome.Failed -> Unit
        }
        if (frame < 6) {
            (host ?: target).requestLayout()
            candidate.ui.requestLayout()
            candidate.ui.postOnAnimation { verifyAttachedBox(candidate, target, frame + 1) }
        } else {
            L.w("Duo box: ${candidate.ui.width}x${candidate.ui.height} parent=${candidate.ui.parent?.javaClass?.simpleName ?: "none"}")
            L.w("Duo box detail: size=${candidate.ui.width}x${candidate.ui.height} parent=${candidate.ui.parent?.javaClass?.simpleName ?: "none"} target=${target.javaClass.simpleName} host=${host?.javaClass?.simpleName ?: "none"} " +
                    "shown=${candidate.ui.isShown} vis=${candidate.ui.visibility} " +
                    "attached=${candidate.ui.isAttachedToWindow} ready=${candidate.isReady}")
            // A failed Canvas is final: never build another Canvas from it.
            if (candidate is DuoCanvasView) failCanvas(candidate, target, outcome, "verifyAttachedBox")
            else onElementFailed(candidate, target, boxFailure = true)
        }
    }

    /**
     * Final Canvas failure: one detach line, remove + tear down, restore stock. It never creates another
     * element, so a failed proof cannot loop Rive->Canvas or Canvas->Canvas.
     */
    private fun failCanvas(
        canvas: DuoCanvasView,
        @Suppress("UNUSED_PARAMETER") target: ViewGroup,
        outcome: BoxOutcome,
        who: String
    ) {
        if (element !== canvas) return
        val proof = outcome.proof
        // One proof line for this surface/process names the real failing condition and culprit.
        BoxProofReport.record(proof)
        // One detach line per process; its reason is the proof's wire, not a canned canvas string.
        logOnce.once("detach:main") {
            L.w(
                BoxProof.detachLine(
                    surface = "main",
                    who = who,
                    reason = proof.failure.wire,
                    attached = proof.facts.attached,
                    shown = proof.facts.shown,
                    width = canvas.ui.width,
                    height = canvas.ui.height,
                    culprit = proof.culprit
                )
            )
        }
        Breadcrumb.step(detachBreadcrumb("main", proof.failure))
        try {
            (canvas.ui.parent as? ViewGroup)?.removeView(canvas.ui)
            canvas.teardown()
        } catch (_: Throwable) {
        }
        element = null
        L.w("Canvas fallback never got a box - restoring stock icons")
        restoreStockGuarded("Canvas fallback never got a box")
    }

    /** Bounded validation for the Canvas fallback; restores stock icons if it never gets a box. */
    private fun ensureCanvasBox(canvas: DuoCanvasView, target: ViewGroup, frame: Int) {
        if (element !== canvas) return
        val outcome = judgeBox(
            canvas.ui,
            canvas.ui.parent === host || canvas.ui.parent === target ||
                mainParentOk(canvas.ui),
            "main",
            { applyLayout() },
            { restoreStockGuarded("Duo main position proof failed") }
        )
        when (outcome) {
            is BoxOutcome.Ready -> {
                onElementReady(canvas, target)
                return
            }
            // BUG-3: attached but not shown is pending, exactly like Rive; keep the Canvas and stock.
            is BoxOutcome.Pending, is BoxOutcome.Position -> return
            is BoxOutcome.Failed -> Unit
        }
        if (frame < 6) {
            (host ?: target).requestLayout()
            canvas.ui.requestLayout()
            canvas.ui.postOnAnimation { ensureCanvasBox(canvas, target, frame + 1) }
        } else {
            L.w("fallback box: ${canvas.ui.width}x${canvas.ui.height} parent=${canvas.ui.parent?.javaClass?.simpleName ?: "none"}")
            L.w("fallback box detail: size=${canvas.ui.width}x${canvas.ui.height} parent=${canvas.ui.parent?.javaClass?.simpleName ?: "none"} target=${target.javaClass.simpleName} host=${host?.javaClass?.simpleName ?: "none"}")
            // BUG-7 + finding 2: one detach line, remove, restore; never another Canvas.
            failCanvas(canvas, target, outcome, "ensureCanvasBox")
        }
    }

    /** Triggers the Canvas fallback for the main element when it has no drawable box. */
    private fun ensureMainFallback() {
        val candidate = element ?: return
        if (candidate is DuoRiveView && candidate.isReady &&
            candidate.ui.isAttachedToWindow && !candidate.ui.isShown
        ) {
            L.i("Duo box: main copy not shown - keeping the bound Rive instead of falling back")
            return
        }
        val target = hideStrip ?: (host as? ViewGroup) ?: return
        onElementFailed(candidate, target, boxFailure = true)
    }

    private fun createElement(root: View, stage: Int, part: DuoPart = DuoPart.ALL): DuoElement {
        if (stage >= DuoGuard.RIVE) {
            riveElement(root, part, stage)?.let { rive ->
                L.i("element: Rive (stage $stage, $part)")
                return rive
            }
        }
        val canvas = DuoCanvasView(context, part, appliedDesignStyle)
        canvas.start()
        Breadcrumb.step("render:canvas")
        L.i("element: Canvas (stage $stage, $part)")
        return canvas
    }

    /**
     * Rive, with everything that can fail checked *before* the native call.
     *
     * `RiveAnimationView` draws into a Surface taken from a TextureView, so it needs a hardware
     * accelerated window — without one there is no surface, and no reason to try. The attempt is recorded
     * *before* the view is constructed, because a native fault kills the process before anything can be
     * caught: that record is what stops a crash loop from repeating itself on the next boot.
     */
    private fun riveElement(root: View, part: DuoPart, stage: Int): DuoElement? {
        if (!root.isHardwareAccelerated) {
            L.w("status bar window is not hardware accelerated - Rive needs a Surface, using Canvas")
            DuoSettingsClient.reportFallback(context, "no hardware acceleration on ${android.os.Build.MODEL}; using the simple drawing")
            return null
        }
        if (!guard.riveAllowed()) {
            DuoSettingsClient.reportFallback(context, "Rive disabled after earlier failures; using the simple drawing")
            return null
        }
        guard.noteRiveAttempt()
        Breadcrumb.step("rive:start")
        // Only a real Rive attempt starts a generation: a Canvas-only pass must not erase a failure
        // that still describes this runtime (see RiveBindReport).
        RiveBindReport.beginAttempt()
        val rive = DuoRiveView(context, part, appliedDesignStyle).also { it.diagnosticStage = stage }
        if (!rive.start()) {
            // A clean failure, not a death: hand the attempt back so the breaker only counts crashes.
            guard.clearRiveAttempts()
            rive.teardown()
            Breadcrumb.step("rive:failed")
            DuoSettingsClient.reportFallback(context, "Rive could not start on ${android.os.Build.MODEL}; using the simple drawing")
            return null
        }
        Breadcrumb.step("rive:created")
        return rive
    }

    /** Once the drawing has survived a few seconds, clear the counter: the breaker tracks deaths only. */
    private fun forgetAttemptsAfterSurvival(element: DuoElement) {
        if (element !is DuoRiveView) return
        cancelSurvivalTimer()
        val view = element.ui
        val check = object : Runnable {
            override fun run() {
                if (survivalRunnable !== this) return
                survivalView = null
                survivalRunnable = null
                try {
                    if (this@DuoIconHost.element === element && element.isReady) {
                        guard.clearRiveAttempts()
                    }
                } catch (t: Throwable) {
                    L.w("survival timer: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
        survivalView = view
        survivalRunnable = check
        try {
            view.postDelayed(check, SURVIVAL_MS)
        } catch (t: Throwable) {
            L.w("survival timer schedule: ${t.javaClass.simpleName}: ${t.message}")
            cancelSurvivalTimer()
        }
    }

    /** Invalidates the pending survival check; teardown must not leave it referencing a dead view. */
    private fun cancelSurvivalTimer() {
        val view = survivalView
        val check = survivalRunnable
        if (view != null && check != null) {
            try {
                view.removeCallbacks(check)
            } catch (t: Throwable) {
                L.w("survival timer cancel: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        survivalView = null
        survivalRunnable = null
    }

    /** A real change (attach, rotation, settings) earns a fresh suppress/restore budget. */
    internal fun resetThrash() {
        thrash.reset()
        thrashTripped = false
    }

    /**
     * R27: the merged hide ledger of the main bar and every live extra slot, for the diagnostics dump.
     * Each hider merges its own views per (surface, slot); this dedupes across a rebuilt slot and caps
     * the result so a broken tree cannot produce an unbounded dump.
     */
    internal fun hideFactsForDiagnostics(): List<HideSlotFact> {
        val merged = LinkedHashMap<String, HideSlotFact>()
        fun add(facts: List<HideSlotFact>) {
            for (fact in facts) {
                val key = fact.surface + "\u0000" + fact.slot
                if (!merged.containsKey(key) && merged.size >= MAX_HIDE_FACTS) return
                val previous = merged[key]
                merged[key] = if (previous == null) {
                    fact
                } else {
                    fact.copy(
                        reasserts = maxOf(previous.reasserts, fact.reasserts),
                        culprit = if (fact.culprit != "none") fact.culprit else previous.culprit,
                        atMs = maxOf(previous.atMs, fact.atMs)
                    )
                }
            }
        }
        add(hider.diagnosticsSnapshot())
        for (slot in extras.toList()) add(slot.stock.diagnosticsSnapshot())
        return merged.values.toList()
    }

    /** R27: the hook-owned surface registry snapshot, for the diagnostics dump. */
    internal fun surfaceSnapshotForDiagnostics(): List<SurfaceSnapshot> = surfaces.snapshot()

    /** Puts every stock icon this host hid back, reporting once per failing container. */
    private fun restoreAllStock() {
        try {
            hider.restore()
        } catch (t: Throwable) {
            L.w("restore: ${t.javaClass.simpleName}: ${t.message}")
        }
        extras.forEach {
            try {
                it.stock.restore()
            } catch (t: Throwable) {
                L.w("extra ${it.name} restore: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /**
     * The one guarded restore. A normal single restore is passed straight through; a repeat inside the
     * 10 s window trips [thrash] and backs off completely (no hide, no restore) until a real change.
     */
    private fun restoreStockGuarded(reason: String) {
        // PART C: off-screen hiding is intentional, not a suppress/restore event. Never count it.
        if (!HidePassPolicy.allowsStockRestore(elementsHidden)) return
        if (thrashTripped) return
        if (thrash.record(SystemClock.uptimeMillis())) {
            thrashTripped = true
            L.w(
                "anti-thrash: $reason - ${thrash.describe()} suppress/restore, restoring stock icons " +
                    "and backing off until a real change"
            )
            restoreAllStock()
            return
        }
        hider.restore()
    }

    /**
     * Re-applies the hiding pass: the ROM re-shows its icon views whenever the icon set changes, so
     * this runs again on layout changes rather than only once.
     */
    fun reapplyHiding() {
        if (!HidePassPolicy.allowsHidePass(elementsHidden, thrashTripped)) return
        // R32: the stock-battery hold is birth-state, not ready-state. Re-resolve/re-assert it before
        // any `isReady`/box gate below, so a keyguard row that is still hidden keeps its battery held.
        runCatching { reassertStockHolds() }
        // FR-03b: the keyguard bar and the shade header are re-shown on every shade/lock transition,
        // so they get the same pass.
        reapplyExtraHiding()
        // The clock is re-inflated with the strip on some ROMs, so its font is re-applied here too.
        clock.apply(root, settings.systemClockFont)
        // Never hide the stock icons over an element that is not drawing yet: a layout pass can arrive
        // before Rive has bound its view model, and hiding then would leave a blank stretch of status bar.
        if (!(element?.isReady ?: false)) return
        // A ready copy on a not-shown bar (main bar behind QS/keyguard) has no box, but that is not a
        // failure: keep the element and let it draw when the bar appears. Only a shown bad box restores.
        val live = element?.ui ?: return
        when (judgeBox(
            live,
            mainParentOk(live),
            "main",
            { applyLayout() },
            { restoreStockGuarded("Duo main position proof failed") }
        )) {
            is BoxOutcome.Ready -> Unit
            is BoxOutcome.Pending, is BoxOutcome.Position -> return
            is BoxOutcome.Failed -> {
                if (!thrashTripped) L.w("Duo box: 0x0 on reapply - restoring stock icons")
                restoreStockGuarded("Duo box stayed 0x0 on reapply")
                return
            }
        }
        if (!ensureElementAttached()) {
            // Never leave a hole: if the element cannot live in the rebuilt strip, the stock icons come back
            // rather than an empty stretch of status bar. The next hide pass remembers them again.
            L.w("element could not be re-attached - restoring the stock icons instead of leaving a gap")
            restoreStockGuarded("Duo element could not be re-attached")
            return
        }
        // Re-read after the re-attach: rotation replaces the strip, so the one captured before it points
        // at the dead container and the hide pass would miss the live icons.
        val strip = hideStrip ?: host
        if (strip == null) {
            L.w("no icon strip after re-attach - restoring the stock icons instead of leaving a gap")
            restoreStockGuarded("no icon strip after re-attach")
            return
        }
        try {
            rememberAnchorVisibility()
            // Hide in the strip, never in the element's own (overlay) parent.
            val ring = element?.ui
            hideStock(
                strip,
                if (ring != null && ring.parent === strip) ring else null,
                if (overlay) anchorBattery else null,
                composeAnchor = composeStockAnchor,
                owned = ownedMain
            )
            hideExtraStockTargets()
            hideOverlayAnchor()
            publishStockIcons()
        } catch (t: Throwable) {
            L.w("reapplyHiding: ${t.message}")
        }
    }

    /**
     * R3 A6 (plain Duo): the per-layout entry point. Runs the full [reapplyHiding] only when the hide
     * state may have been undone (a container/child-count change or a remembered view shown again);
     * otherwise the per-frame DFS walk is skipped. The shade settle still calls [reapplyHiding] itself,
     * so the full pass always follows a transition.
     */
    fun reapplyHidingIfNeeded() {
        if (!HidePassPolicy.allowsHidePass(elementsHidden, thrashTripped)) return
        val strip = hideStrip ?: host
        val mainNeeded = strip != null && hider.needsReapply(strip)
        val extraNeeded = extras.any { slot ->
            val container = slot.container
            container != null && slot.stock.needsReapply(container)
        }
        if (!mainNeeded && !extraNeeded) return
        reapplyHiding()
    }

    /**
     * Rotation (and a changed icon set on some ROMs) re-inflates the whole strip, so our view is gone from the
     * tree while `host` still points at the *old* container. Hiding the stock icons in the new strip at that
     * moment would produce an empty status bar — the one failure this module must never cause. So the element
     * is re-attached first, and if that is not possible the caller is told to put the stock icons back.
     */
    private fun ensureElementAttached(): Boolean {
        if (holding || repairing) return true
        val view = element?.ui ?: return true
        val target = host ?: return false
        val iconsDetached = indicators != null &&
            (indicators?.ui?.parent == null || indicators?.ui?.isAttachedToWindow == false)
        val spacerDetached = ringSpacer != null &&
            (ringSpacer?.parent == null || ringSpacer?.isAttachedToWindow == false)
        if (view.parent === target && view.isAttachedToWindow && !iconsDetached && !spacerDetached) {
            // The bar may not have been measured at attach. One retry, after it has a width, and then
            // stop: the layout listener runs on every clock tick and must not move the ring again.
            val bar = root
            if (ringLocked() && lockFrame == null && !lockAttempted && bar != null && bar.width > 0) {
                lockAttempted = true
                view.post { if (ringLocked() && lockFrame == null) applyLayout() }
            }
            publishStockIcons()
            return true
        }
        if (view.parent === target && view.isAttachedToWindow && (iconsDetached || spacerDetached)) {
            repairStrip()
            publishStockIcons()
            return true
        }
        return try {
            (view.parent as? ViewGroup)?.removeView(view)
            val barRoot = root
            val fresh = barRoot?.let { finder.findStatusIconsHost(it) } ?: hideStrip ?: target
            hideStrip = fresh
            // A rebuilt A17 bar carries a fresh Compose cluster: re-hide the new one, and keep the old
            // anchor when the bar cannot be resolved yet.
            if (composeStockAnchor != null) {
                composeStockAnchor = barRoot?.let { finder.findComposeIconView(it) } ?: composeStockAnchor
            }
            val combined = if (overlayOnCombined && barRoot != null) {
                finder.findCombinedStatusView(barRoot)
            } else {
                null
            }
            val parent = when {
                combined != null -> {
                    // A fresh CombinedStatusView after a rotation/re-inflate: re-anchor on it, in the bar's
                    // own layer, exactly as the first attach did.
                    if (anchorBattery !== combined) anchorOriginalVisibility = null
                    anchorBattery = combined
                    barRoot?.let { finder.findOverlayContainer(fresh, it) } ?: fresh
                }
                overlay && barRoot != null -> {
                    anchorBattery = finder.findBattery(fresh) ?: anchorBattery
                    finder.chooseElementParent(fresh, barRoot)
                }
                else -> fresh
            }
            host = parent
            flowHost = parent
            val side = geometry.sidePx(parent, barRoot)
            view.layoutParams = layoutParamsFor(
                parent, side, RingGeometry.elementHeightPx(side), ringInset(side)
            )
            ensureInjectedViewId(view, parent)
            parent.addView(view)
            indicators?.ui?.let { icon ->
                (icon.parent as? ViewGroup)?.removeView(icon)
                icon.layoutParams = layoutParamsFor(
                    parent, side, RingGeometry.elementHeightPx(side), edgeInsetPx(side, 0)
                )
                val index = parent.indexOfChild(view)
                ensureInjectedViewId(icon, parent)
                if (index >= 0) parent.addView(icon, index + 1) else parent.addView(icon)
            }
            rememberAnchorVisibility()
            applyLayout()
            syncIndicators()
            L.i("element re-attached into ${parent.javaClass.simpleName} after the strip was rebuilt")
            publishStockIcons()
            true
        } catch (t: Throwable) {
            L.w("re-attach failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * The locked ring stays on the status bar when the icon strip is rebuilt. Only the spacer and the
     * icon cluster lived in that strip, so they are put back and the ring's translation is left alone.
     */
    private fun repairStrip() {
        if (repairing) return
        repairing = true
        try {
            val barRoot = root ?: return
            val fresh = finder.findStatusIconsHost(barRoot) ?: return
            if (!fresh.isAttachedToWindow) return
            hideStrip = fresh
            if (!overlay) flowHost = fresh
            if (ringLocked() && !overlay) ensureSpacer(fresh, geometry.sidePx(fresh, barRoot))
            val icons = indicators
            if (icons != null && (icons.ui.parent == null || !icons.ui.isAttachedToWindow)) {
                logOnce.once("repair:indicator-recreate") {
                    L.i("strip repaired - split indicator view was detached; recreating it")
                }
                try {
                    icons.teardown()
                } catch (_: Throwable) {
                }
                indicators = null
            }
            syncIndicators()
        } finally {
            repairing = false
        }
    }

    /**
     * Removes the element and puts the stock icons back exactly as they were.
     *
     * [restoreStock] = false keeps the main hide state, the overlay anchor's remembered visibility and
     * the clock font: an in-place rebuild (see [rebuildForLiveSettings]) replaces the element and then
     * re-hides with the fresh settings. Extra bars are always dropped with their own stock pass.
     * [resetGeometry] = false keeps the captured slot base and size for that rebuild.
     */
    fun teardown(restoreStock: Boolean = true, resetGeometry: Boolean = true) {
        L.i("teardown: removing Duo element and restoring stock icons (element=${element != null}, extras=${extras.size}, restoreStock=$restoreStock)")
        // A stopped/off runtime must not keep printing a stale Rive failure in the status or the dump.
        RiveBindReport.clear()
        // A pending re-hide and the "hidden for AOD" latch belong to the element that is going away.
        // The caller saved the rebuild plan before this call (see [rebuildForLiveSettings]), so clearing
        // it here cannot swallow a live change; it only stops stale state from leaking into the next
        // attach.
        try {
            element?.ui?.removeCallbacks(rehideRunnable)
            root?.removeCallbacks(rehideRunnable)
        } catch (t: Throwable) {
            L.w("teardown rehide cancel: ${t.javaClass.simpleName}: ${t.message}")
        }
        rehidePosted = false
        elementsHidden = false
        pendingRebuild = LiveRebuild.NONE
        // A rebuild teardown keeps the armed hide reset for the fresh element; any other teardown ends
        // that cycle and drops it.
        if (restoreStock) rebuiltAwaitingHideReset = false
        clearShadeRetry()
        cancelSurvivalTimer()
        // Each step is guarded on its own: a failed drop or remove must never skip
        // `element.teardown()`, which pauses the renderer (C8) and restores native state.
        try {
            drop(indicators, host)
        } catch (t: Throwable) {
            L.w("teardown indicators: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            indicators = null
        }
        try {
            element?.let { host?.removeView(it.ui) }
        } catch (t: Throwable) {
            L.w("teardown remove: ${t.javaClass.simpleName}: ${t.message}")
        }
        try {
            element?.teardown()
        } catch (t: Throwable) {
            L.w("teardown element: ${t.javaClass.simpleName}: ${t.message}")
        }
        for (slot in extras) {
            // Each step is guarded on its own: a failed drop or remove must never skip the stock
            // restore, or the stock icons stay hidden after the element is gone (R17).
            try {
                drop(slot.indicators, slot.container)
                slot.indicators = null
            } catch (t: Throwable) {
                L.w("extra ${slot.name} teardown indicators: ${t.javaClass.simpleName}: ${t.message}")
            }
            try {
                slot.element?.let { slot.container?.removeView(it.ui) }
            } catch (t: Throwable) {
                L.w("extra ${slot.name} teardown remove: ${t.javaClass.simpleName}: ${t.message}")
            }
            try {
                slot.element?.teardown()
            } catch (t: Throwable) {
                L.w("extra ${slot.name} teardown view: ${t.javaClass.simpleName}: ${t.message}")
            }
            try {
                slot.stock.restore()
            } catch (t: Throwable) {
                L.w("extra ${slot.name} teardown restore: ${t.javaClass.simpleName}: ${t.message}")
            }
            // This slot is going away: release exactly its hold claim. A live replacement that took
            // the same battery with its own owner keeps the subtree held.
            runCatching { DuoStockHold.releaseOwner(slot.stockOwner) }
            if (birthStockOwners[slot.name] === slot.stockOwner) birthStockOwners.remove(slot.name)
            if (surfaceStockBatteries[slot.name] === slot.stockBattery) {
                surfaceStockBatteries.remove(slot.name)
            }
        }
        extras.clear()
        // R33: release the shade-window row ignore lists (their own tracked slots only) before the
        // surface state is forgotten, so a disabled/stopped module leaves the stock rows visible.
        releaseShadeRows()
        birthStockOwners.clear()
        surfaceStockBatteries.clear()
        surfaces.releaseAllElements()
        panelStateKnown = false
        panelOwner = null
        panelFraction = null
        panelMode = PanelMode.COLLAPSED
        appliedPanelMode = null
        appliedPanelOwner = null
        appliedVisibility = null
        appliedKeyguardTarget = null
        shadeOpen = false
        lastSurfaceOwner = null
        mainBarVisible = true
        dropSpacer()
        forgetAllSeats()
        element = null
        if (restoreStock) {
            hider.restore()
            composeStockAnchor = null
            // The One UI 8 anchor is hidden directly (it is not in the strip the hider restores), so its
            // own visibility is put back here or the stock cluster would be left invisible after teardown.
            restoreAnchorVisibility()
            // Master-key/teardown: the Duo subtree holds own the true birth visibility, so release them
            // after the visibility-only hider/anchor restores (never before, or the old write wins).
            runCatching { DuoStockHold.releaseAll() }
            mainStockBattery = null
            clock.restore()
        }
        if (resetGeometry) geometry.reset()
        host = null
        hideStrip = null
        overlay = false
        overlayOnCombined = false
        anchorBattery = null
        flowHost = null
        lockFrame = null
        lockAttempted = false
        repairing = false
        holding = false
        lastStockIconJson = null
        // A torn-down element owns nothing; the next attach recomputes from its own renderer.
        ownedMain = emptySet()
        lastMiddleMode = DuoMapping.MIDDLE_OFF
        root = null
    }

    /** FR-03b: the same hide pass for every extra bar, once its own element is drawing. */
    private fun reapplyExtraHiding() {
        val stale = ArrayList<ExtraBar>()
        for (slot in extras) {
            val target = slot.container ?: continue
            val keep = slot.element?.ui ?: continue
            // A rebuilt bar (or a detached shade window) leaves the old element behind; never hide for it.
            if (keep.parent !== target || !keep.isAttachedToWindow) {
                stale.add(slot)
                continue
            }
            if (!(slot.element?.isReady ?: false)) continue
            if (!surfaceEnabled(slot.name)) {
                // The user disabled this surface; leave the stock header exactly as it was, not a
                // hidden-stock hole behind an invisible Duo. Hard-zero: no fade may re-show it.
                slot.element?.ui?.animate()?.cancel()
                slot.indicators?.ui?.animate()?.cancel()
                slot.element?.ui?.alpha = 0f
                slot.indicators?.ui?.alpha = 0f
                logOnce.once("surface-disabled:${slot.name}") {
                    L.i("${slot.name}: surface disabled - hiding its element and restoring its stock icons")
                }
                slot.stock.restore()
                continue
            }
            when (judgeBox(
                keep,
                keep.parent === target,
                slot.name,
                {
                    applyExtraLayout(slot)
                    syncExtraIndicators(slot)
                },
                { slot.stock.restore() }
            )) {
                is BoxOutcome.Ready -> {
                    // R33: the target just became legal to draw at alpha 1; switch the one ring in the
                    // same frame as the stock hide (main 0, target 1) even without a new fraction event.
                    // R32b: the force flag re-evaluates readiness; applyPanelMode writes only if the
                    // resulting visibility actually changed, so repeated hide passes do not toggle Rive.
                    if (panelStateKnown && slot.name == panelOwner) applyPanelMode(panelMode, force = true)
                }
                is BoxOutcome.Pending, is BoxOutcome.Position -> continue
                is BoxOutcome.Failed -> {
                    // Never hide this surface's stock icons behind a view that is not proven.
                    slot.stock.restore()
                    continue
                }
            }
            try {
                hideSlotStock(slot, target, keep)
                // Do not re-anchor here. This pass runs on every layout tick while the shade/QS is
                // dragged; re-anchoring the ring alone made it follow the battery while the split
                // indicator view stayed put (reported: ring moves, 5G does not). The ring keeps the
                // box it got at attach; the surface is hidden during the drag and shown at settle.
            } catch (t: Throwable) {
                L.w("${slot.name} hiding: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        // Drop outside the iteration: dropSlot mutates the list this loop walks.
        for (slot in stale) {
            try {
                dropSlot(slot)
            } catch (t: Throwable) {
                L.w("${slot.name} stale drop: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    // ----------------------------------------------------------------------------- internals

    /**
     * Records the overlay anchor's visibility before anything hides it. The stock hider may hide the
     * same battery afterwards; capturing here, before both passes, keeps the original (a post-hide
     * INVISIBLE here would leave the battery missing after teardown).
     */
    private fun rememberAnchorVisibility() {
        if (!overlay) return
        val anchor = anchorBattery ?: return
        if (anchorOriginalVisibility != null) return
        try {
            anchorOriginalVisibility = anchor.visibility
        } catch (t: Throwable) {
            L.w("anchor remember: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Puts the overlay anchor back from the one value captured before the first hide. */
    private fun restoreAnchorVisibility() {
        try {
            anchorOriginalVisibility?.let { anchorBattery?.visibility = it }
        } catch (t: Throwable) {
            L.w("anchor restore: ${t.javaClass.simpleName}: ${t.message}")
        }
        anchorOriginalVisibility = null
    }

    /**
     * Keeps the overlay anchor out of sight without tearing down its layout.
     *
     * On the One UI 8 path the anchor (`CombinedStatusView`) is not a child of the hidden strip, so the
     * strip's hide pass never reaches it — this is what actually removes the stock cluster. On the other
     * overlay paths the anchor is a child of the strip and is already set INVISIBLE by the hide pass, so
     * this is a harmless re-assertion.
     */
    private fun hideOverlayAnchor() {
        if (!overlay) return
        val anchor = anchorBattery ?: return
        try {
            rememberAnchorVisibility()
            // The ROM can re-show the stock battery/cluster on its own - an OEM charging animation
            // re-inflates the bar when the charger is plugged in - and this is the only moment we see it.
            // The line is the evidence for "the battery appears over Duo while charging".
            if (anchor.visibility == View.VISIBLE) {
                logOnce.once("anchorReshown") {
                    L.i("stock anchor ${anchor.javaClass.simpleName} was re-shown by the ROM - hiding it again")
                }
            }
            anchor.visibility = View.INVISIBLE
        } catch (t: Throwable) {
            L.w("anchor hide: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Moves [view] so its centre sits on the battery's centre, measured in the element parent's
     * coordinates. The battery is hidden with INVISIBLE (not GONE) in overlay mode, so its frame is real
     * and survives a rotation; [offsetDp] is the user's horizontal nudge.
     */
    private fun anchorOnBattery(
        view: View,
        parent: ViewGroup,
        side: Int,
        offsetDp: Int,
        battery: View? = anchorBattery,
        alignEnd: Boolean = false,
        /** Physical-pixel burn-in nudge; only the main ring passes a non-zero value. */
        burnIn: Float = 0f
    ) {
        battery ?: return
        try {
            val parentLocation = IntArray(2)
            val batteryLocation = IntArray(2)
            parent.getLocationInWindow(parentLocation)
            battery.getLocationInWindow(batteryLocation)
            val density = context.resources.displayMetrics.density
            val height = RingGeometry.elementHeightPx(side)
            // The overlay parent is a FrameLayout, so a start margin is ignored: the edge-spacing
            // setting is applied as translation here instead. Default 100 % is a zero inset, so an
            // untouched device does not move; on HyperOS 3 a lower value now actually pulls the element
            // left off the battery (reported: "icon is all the way to the right", with no effect).
            // The QS cluster asks for [alignEnd]: its element must end where the battery ends, not be
            // centred, because the cluster is 386 px wide and Duo keeps the main bar's size.
            val seat: Float = if (alignEnd) {
                (batteryLocation[0] + battery.width - side - parentLocation[0]).toFloat()
            } else {
                batteryLocation[0] + battery.width / 2f - parentLocation[0] - side / 2f
            }
            view.translationX = seat + offsetDp * density + edgeInsetPx(side, settings.edgePadding) +
                burnIn
            // height/2 is the view centre; the ring sits below that, so the anchor shift brings the
            // ring (not the empty space above it) onto the battery.
            view.translationY = batteryLocation[1] + battery.height / 2f - parentLocation[1] -
                    height / 2f + RingGeometry.ringAnchorShiftY(side)
        } catch (t: Throwable) {
            L.w("overlay anchor: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Starts (or keeps) one bounded retry for the QS cluster, posted on the shade window when it is
     * known (otherwise on the header).
     *
     * The header is attached long before the shade expands, and its own cluster is 0x0/GONE until then
     * (measured). A short delayed recheck is used instead of hiding the stock battery inside an
     * unlaid-out view; every tick re-resolves the *visible* cluster from [window], because the header's
     * instance is a different, permanently dead one. The retry stops after [MAX_SHADE_RETRIES] or
     * [SHADE_RETRY_TIMEOUT_MS], on success, detach, or teardown.
     */
    private fun scheduleShadeRetry(header: View, window: View?) {
        startShadeRetry(window ?: header, "window=${window != null}") {
            onShadeRetryTick(header, window)
        }
    }

    /**
     * The same bounded retry for a cluster handed over directly by an OnePlus vendor hook. Its anchor is
     * the cluster itself and every tick asks that exact view whether it has been laid out yet; the
     * generic fallback's re-resolution from the shade window would miss the split header's sibling
     * battery and could choose the dead 0x0 duplicate.
     */
    private fun scheduleShadeRetryForCluster(cluster: ViewGroup, battery: View?, source: String) {
        startShadeRetry(cluster, "source=$source") {
            onShadeClusterRetryTick(cluster, battery, source)
        }
    }

    /**
     * The shared bounded delayed retry: attempts, attachment and wall time are tracked in one place so
     * the generic header resolution and the OnePlus cluster hand-over cannot run unlimited loops.
     */
    private fun startShadeRetry(anchor: View, label: String, tick: () -> Unit) {
        // A retry for this exact anchor is already live; re-posting it here is what used to duplicate
        // ticks and reset the counters. Its own pending post (or the tick that is running now) covers it.
        if (shadeRetryView === anchor && shadeRetryRunnable != null) return
        val sameAnchor = shadeRetryView === anchor
        val attempts = shadeRetryAttempts
        val startedAt = shadeRetryStartedAt
        val seenAttached = if (sameAnchor) shadeRetrySeenAttached else anchor.isAttachedToWindow
        cancelShadeRetryCallbacks()
        val retry = object : Runnable {
            override fun run() {
                if (shadeRetryRunnable !== this) return
                try {
                    shadeRetryAttempts++
                    if (anchor.isAttachedToWindow) shadeRetrySeenAttached = true
                    if (!anchor.isAttachedToWindow && shadeRetrySeenAttached) {
                        ShadeProbe.log(
                            "shadeProbe retry: window detached after $shadeRetryAttempts attempts - stop"
                        )
                        clearShadeRetry()
                        return
                    }
                    val expired = SystemClock.uptimeMillis() - shadeRetryStartedAt >= SHADE_RETRY_TIMEOUT_MS
                    if (shadeRetryAttempts > MAX_SHADE_RETRIES || expired) {
                        ShadeProbe.log(
                            "shadeProbe retry: giving up after $shadeRetryAttempts attempts (expired=$expired)"
                        )
                        clearShadeRetry()
                        return
                    }
                    tick()
                } catch (t: Throwable) {
                    L.w("shade retry: ${t.javaClass.simpleName}: ${t.message}")
                    clearShadeRetry()
                }
            }
        }
        shadeRetryView = anchor
        shadeRetryRunnable = retry
        shadeRetryAttempts = attempts
        shadeRetryStartedAt = if (startedAt > 0L) startedAt else SystemClock.uptimeMillis()
        shadeRetrySeenAttached = seenAttached || anchor.isAttachedToWindow
        try {
            // A re-schedule must never leave a second copy of the same callback queued.
            anchor.removeCallbacks(retry)
            anchor.postDelayed(retry, SHADE_RETRY_DELAY_MS)
            ShadeProbe.log(
                "shadeProbe retry: scheduled (${SHADE_RETRY_DELAY_MS}ms, max $MAX_SHADE_RETRIES, $label)"
            )
        } catch (t: Throwable) {
            L.w("shade retry schedule: ${t.javaClass.simpleName}: ${t.message}")
            clearShadeRetry()
        }
    }

    /** One bounded retry pass. Re-resolves the visible cluster, attaches once it exists, then stops. */
    private fun onShadeRetryTick(header: View, window: View?) {
        val retry = shadeRetryRunnable ?: return
        val anchor = shadeRetryView ?: return
        // Re-resolve on every tick: the header's own `quick_qs_status_icons` (split_shade_status_bar)
        // is the 0x0 duplicate that kept hiding the retry from the laid-out one in qs_frame.
        val cluster = window?.let { finder.findVisibleQuickQsCluster(it) }
        ShadeProbe.log(
            "shadeProbe reResolve $shadeRetryAttempts/$MAX_SHADE_RETRIES: " +
                "cluster=${ShadeProbe.describe(cluster)}"
        )
        if (cluster != null) {
            ShadeProbe.log(
                "shadeProbe retry $shadeRetryAttempts/$MAX_SHADE_RETRIES: visible cluster - attaching"
            )
            if (attachShadeHeader(header, window)) {
                clearShadeRetry()
                return
            }
        } else if (window == null) {
            // No shade window was handed over (an early header hook): keep the old header-only check.
            val area = finder.findShadeIconsArea(header)
            if (area != null && area.width > 0 && area.visibility == View.VISIBLE) {
                ShadeProbe.log(
                    "shadeProbe retry $shadeRetryAttempts/$MAX_SHADE_RETRIES: header cluster visible - attaching"
                )
                if (attachShadeHeader(header)) {
                    clearShadeRetry()
                    return
                }
            }
        }
        ShadeProbe.log(
            "shadeProbe retry $shadeRetryAttempts/$MAX_SHADE_RETRIES: cluster not visible yet - waiting"
        )
        // A failed attach may already have re-scheduled (possibly on a different anchor); only this
        // runnable may post itself, and only while it is still the current one.
        if (shadeRetryRunnable !== retry) return
        try {
            anchor.removeCallbacks(retry)
            anchor.postDelayed(retry, SHADE_RETRY_DELAY_MS)
        } catch (t: Throwable) {
            L.w("shade retry post: ${t.javaClass.simpleName}: ${t.message}")
            clearShadeRetry()
        }
    }

    /**
     * One bounded retry pass for a vendor-handled cluster. Only the exact view is checked: once it has a
     * real width the cluster is handed back to [attachShadeCluster]; if the main bar is not ready yet
     * that call schedules the same retry again, still bounded by [startShadeRetry].
     */
    private fun onShadeClusterRetryTick(cluster: ViewGroup, battery: View?, source: String) {
        val retry = shadeRetryRunnable ?: return
        if (shadeClusterReady(cluster.width, cluster.visibility, cluster.isAttachedToWindow, cluster.isShown)) {
            ShadeProbe.log(
                "shadeProbe retry $shadeRetryAttempts/$MAX_SHADE_RETRIES: $source cluster laid out - attaching"
            )
            if (attachShadeCluster(cluster, battery, source)) {
                clearShadeRetry()
                return
            }
        }
        ShadeProbe.log(
            "shadeProbe retry $shadeRetryAttempts/$MAX_SHADE_RETRIES: $source cluster not laid out - waiting"
        )
        if (shadeRetryRunnable !== retry) return
        try {
            cluster.removeCallbacks(retry)
            cluster.postDelayed(retry, SHADE_RETRY_DELAY_MS)
        } catch (t: Throwable) {
            L.w("shade cluster retry post: ${t.javaClass.simpleName}: ${t.message}")
            clearShadeRetry()
        }
    }

    /** Drops the pending callback without touching the bounded-attempt counters. */
    private fun cancelShadeRetryCallbacks() {
        val view = shadeRetryView
        val retry = shadeRetryRunnable
        if (view != null && retry != null) {
            try {
                view.removeCallbacks(retry)
            } catch (t: Throwable) {
                L.w("shade retry cancel: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        shadeRetryView = null
        shadeRetryRunnable = null
    }

    /** Removes the pending retry and ends its bounded lifecycle. Safe from a callback or teardown. */
    private fun clearShadeRetry() {
        cancelShadeRetryCallbacks()
        shadeRetryAttempts = 0
        shadeRetryStartedAt = 0L
        shadeRetrySeenAttached = false
    }

    internal companion object {
        // box = structural validity (attached/shown/visible/laid out) - used for readiness/attach/fallback;
        // drawable = ink/alpha on top of box - used for readiness/diagnostics, never panel ordering.
        /**
         * R9: removes Duo children of [container] that are not in [owned] (live elements/indicators),
         * returning how many were removed. A re-inflated HyperOS strip used to accumulate 18 orphan
         * 0x0 views; matching by class simple name keeps it independent of the injected resource id.
         */
        internal fun removeOrphanDuoViews(container: ViewGroup, owned: Collection<View>): Int {
            var removed = 0
            for (i in container.childCount - 1 downTo 0) {
                val child = container.getChildAt(i) ?: continue
                if (!child.javaClass.simpleName.startsWith("Duo", ignoreCase = true)) continue
                if (owned.any { it === child }) continue
                try {
                    container.removeViewAt(i)
                    removed++
                } catch (_: Throwable) {
                    // A layout callback must never throw into SystemUI; leave the child and move on.
                }
            }
            return removed
        }

        /**
         * R9: true only for an element that never bound and is detached or has no box. A boxed element
         * is left to the existing bound/failed callbacks, so a slow-but-working bind is not removed and
         * an attached 0x0 leak is still caught.
         */
        internal fun shouldRemoveUnready(
            isReady: Boolean,
            attached: Boolean,
            width: Int,
            height: Int
        ): Boolean = !isReady && (!attached || (width <= 0 && height <= 0))

        /**
         * Whether the current box is good enough to keep. A not-shown but attached element is pending
         * for every renderer (BUG-3): Canvas reports ready before layout, and a GONE/INVISIBLE/occluded
         * bar leaves it 0x0, which used to expire the bounded check and restore stock. A shown-bar 0x0
         * still fails. [deferHidden] is kept for source compatibility; the rule no longer varies by
         * renderer.
         */
        /** A failed Canvas is final; only a non-Canvas candidate may take the Canvas fallback. */
        internal fun canvasFailureIsFinal(isCanvas: Boolean): Boolean = isCanvas

        internal fun attachBoxAcceptable(
            parentOk: Boolean,
            hasBox: Boolean,
            shown: Boolean,
            attached: Boolean,
            @Suppress("UNUSED_PARAMETER") deferHidden: Boolean
        ): Boolean = parentOk && (hasBox || (attached && !shown))

        /** True only when the view is attached, shown, visible and laid out (structural validity, no alpha). */
        internal fun hasBox(view: View): Boolean = try {
            view.isAttachedToWindow && view.isShown && view.visibility == View.VISIBLE &&
                view.width > 0 && view.height > 0
        } catch (_: Throwable) { false }

        /** True only when the view is attached, shown, visible, laid out and has ink to draw. */
        internal fun hasDrawableBox(view: View): Boolean = try {
            view.isAttachedToWindow && view.isShown && view.visibility == View.VISIBLE &&
                view.width > 0 && view.height > 0 && view.alpha > 0f
        } catch (_: Throwable) {
            false
        }

        const val SURVIVAL_MS = 4_000L

        /** Short recheck for the QS cluster, bounded by count and wall time (measured 0x0 at attach). */
        const val SHADE_RETRY_DELAY_MS = 50L
        const val MAX_SHADE_RETRIES = 60
        const val SHADE_RETRY_TIMEOUT_MS = 3_000L
    }
}
