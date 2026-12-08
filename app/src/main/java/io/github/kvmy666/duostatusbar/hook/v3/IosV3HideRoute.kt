package io.github.kvmy666.duostatusbar.hook.v3

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.DuoHideProof
import io.github.kvmy666.duostatusbar.hook.DuoProbe
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * How a piece is hidden. [BLACKLIST] never touches a view; it is the in-memory complement only.
 * [IGNORED_SLOTS] adds the piece's slot to the icon container's own `mIgnoredSlots`; [HOLD] keeps the
 * battery view alive at 0x0 (R30 fixes 1 and 2).
 */
internal enum class IosV3HideRouteKind { VIEW, COMPOSE, IGNORED_SLOTS, HOLD, BLACKLIST, NONE }

/**
 * One hide decision for a surface/piece.
 *
 * [proven] is true only when the intended nodes were hidden (or the intended state was stock, as for
 * [IosV3HideRouteKind.NONE] with `ios_airplane_stock`). [reason] is a stable proof token; [piece] is
 * the requested piece (`battery`, `wifi`, `mobile`, `data`, `airplane`).
 */
internal data class IosV3HideDecision(
    val surface: IosV3Surface,
    val piece: String,
    val kind: IosV3HideRouteKind,
    val nodes: List<View>,
    val reason: String,
    val proven: Boolean,
    /** R30 fix 1: the icon container that owns the ignore list (only for [IosV3HideRouteKind.IGNORED_SLOTS]). */
    val container: ViewGroup? = null,
    /** R30 fix 1: the exact slots to add (`wifi`/`mobile`), never airplane. */
    val slots: List<String> = emptyList()
)

/**
 * R30 fix 1: what [IosV3ViewHider.ensureIgnoredSlots] proved after a pass. [routes] holds the pieces
 * now covered by the container's own ignore list (`ignored_slots`); [failures] names a container that
 * advertised the list but could not accept a slot.
 */
internal data class IosV3IgnoredEnsure(
    val routes: Map<String, String> = emptyMap(),
    val failures: List<String> = emptyList()
)

/**
 * R31i: the visibility-independent row hide. [applied] is true only when the row's own container now
 * lists both slots; an unmeasured/hidden container is `applied=yes containerWidth=0` (pending width),
 * never a `no_visible_node` success. [container] is the reference the engine keeps for a later assert.
 */
internal data class IosV3RowIgnoreOutcome(
    val applied: Boolean,
    val container: ViewGroup?,
    val slots: List<String>,
    val containerWidth: Int,
    val reason: String,
    val hidden: List<View> = emptyList(),
    val addedSlots: List<String> = emptyList()
) {
    fun line(surface: IosV3Surface, row: ViewGroup): String = buildString {
        append("v3 hide row: row=").append(IosV3Identity.of(row))
        append(" surface=").append(surface.name.lowercase())
        append(" slots=").append(slots.joinToString(","))
        append(" applied=").append(if (applied) "yes" else "no")
        if (applied) append(" containerWidth=").append(containerWidth)
        else append(" reason=").append(reason)
    }
}

/** What [IosV3ViewHider.hide] actually did: the nodes now GONE, and every named refusal. */
internal data class IosV3HideOutcome(
    val hidden: List<View>,
    val failures: List<String>,
    val reason: String,
    /** R30 fix 1: the container/slots the ignored-slot route acted on, for the richer proof line. */
    val container: ViewGroup? = null,
    val slots: List<String> = emptyList(),
    /** R30 fix 1/2: the measured width before/after, and the battery height before, for the report. */
    val widthBefore: Int = 0,
    val widthAfter: Int = -1,
    val heightBefore: Int = 0
)

/**
 * The per-surface hide router (`.pm/out-r28/attach-points.md` §4 hide matrix, §7 cross-hide, §10
 * `hideRoute`; `.pm/R28-report.md` Q3/Q9 and "What the v3 engine must implement").
 *
 * Rules encoded here, all evidence-backed:
 * - a visible view/Compose node wins on every surface; the in-memory `icon_blacklist` is only a
 *   complement when [route] is told it is proven on every surface (attach-points §4 PM rule);
 * - every node is the visible leaf, never a `*Container`, a `GONE`/`INVISIBLE`/0x0 stub, or a shared
 *   `SignalCluster` (AGENTS C6/C7; u1202 u1202 diagnostics-dump.txt:120 has a `0x0 vis=8` stub);
 * - a shared cluster is descended, and only its specific Wi-Fi/mobile/data children are returned, so a
 *   container-level GONE can never take the airplane icon with it (R28 Q9, ColorOS legacy risk);
 * - airplane is always the system's own icon: `NONE` with `ios_airplane_stock`, never a blacklist slot
 *   and never a view hide (lane 1 `IosV3HidePlan.IOS_OWNED` also omits it);
 * - a visible dual-SIM `SingleBindableStatusBarComposeIconView` is one `COMPOSE` unit (R28 Q6).
 *
 * Class and id tokens below are SHAPE tokens with the cited evidence, never brand gates.
 */
internal object IosV3HideRouter {

    private const val PIECE_WIFI = "wifi"
    private const val PIECE_MOBILE = "mobile"
    private const val PIECE_DATA = "data"
    private const val PIECE_BATTERY = "battery"
    private const val PIECE_AIRPLANE = "airplane"

    /** One narrowing line per surface+piece when a visible node cannot use the container ignore list. */
    private val ignoredLog = LogOnce()

    /** Lower-cased class-name shapes that mean "this node is the leaf even though it is a ViewGroup". */
    private val LEAF_TOKENS = listOf(
        "wifiview", "mobileview", "statusbariconview", "mobiletype", "datatype", "textview", "imageview"
    )

    /**
     * Picks the hide route for one piece. [battery] is the visible anchor found by the attach lane;
     * either of its [IosV3BatteryNode.view]/[IosV3BatteryNode.kind] may be used by [IosV3ViewHider].
     */
    fun route(
        surface: IosV3Surface,
        root: View,
        piece: String,
        battery: IosV3BatteryNode?,
        blacklistProven: Boolean
    ): IosV3HideDecision {
        val token = piece.lowercase()
        return when (token) {
            PIECE_AIRPLANE -> IosV3HideDecision(
                surface,
                PIECE_AIRPLANE,
                IosV3HideRouteKind.NONE,
                emptyList(),
                "ios_airplane_stock",
                true
            )
            PIECE_BATTERY -> routeBattery(surface, battery, blacklistProven)
            else -> {
                val normalized = if (token == "cell") PIECE_MOBILE else token
                val nodes = when (normalized) {
                    PIECE_WIFI -> wifiNodes(root)
                    PIECE_MOBILE -> mobileNodes(root)
                    PIECE_DATA -> dataNodes(root)
                    else -> emptyList()
                }
                if (nodes.isEmpty()) {
                    complementOrNone(surface, normalized, blacklistProven, "no_visible_node")
                } else {
                    if (normalized == PIECE_WIFI || normalized == PIECE_MOBILE) {
                        routeIgnored(surface, normalized, nodes)?.let { return it }
                    }
                    val composeUnit = normalized == PIECE_MOBILE && nodes.any(::isComposeMobileStack)
                    IosV3HideDecision(
                        surface,
                        normalized,
                        if (composeUnit) IosV3HideRouteKind.COMPOSE else IosV3HideRouteKind.VIEW,
                        nodes,
                        if (composeUnit) "compose_unit" else "visible_leaf",
                        true
                    )
                }
            }
        }
    }

    /** The visible Wi-Fi leaves; multiple visible nodes are all returned (one per subId/row). */
    internal fun wifiNodes(root: View): List<View> =
        collect(root) { v, searchRoot ->
            isVisibleLeaf(v, searchRoot) && tokens(v).any { token -> token.contains("wifi") }
        }

    /**
     * The visible mobile leaves. A visible `SingleBindableStatusBarComposeIconView` is the stacked
     * dual-SIM unit and is returned alone; otherwise every per-subId mobile leaf is returned.
     */
    internal fun mobileNodes(root: View): List<View> {
        val stack = collect(root) { v, searchRoot ->
            isVisibleLeaf(v, searchRoot) && isComposeMobileStack(v)
        }
        if (stack.isNotEmpty()) return stack
        return collect(root) { v, searchRoot -> isVisibleLeaf(v, searchRoot) && isMobileLeaf(v) }
    }

    /** The visible data-label leaves (`mobile_type`/`data_type`/`data_activity` shape), never a group. */
    internal fun dataNodes(root: View): List<View> =
        collect(root) { v, searchRoot -> isVisibleLeaf(v, searchRoot) && isDataLeaf(v) }

    /** A container that owns several occupants; hiding it would take unrelated icons with it. */
    internal fun isSharedCluster(v: View): Boolean = simple(v).contains("signalcluster")

    /** An icon container (`StatusIconContainer`, `MiuiStatusIconContainer`); never a hide target. */
    internal fun isIconContainer(v: View): Boolean = simple(v).endsWith("iconcontainer")

    private fun routeBattery(
        surface: IosV3Surface,
        battery: IosV3BatteryNode?,
        blacklistProven: Boolean
    ): IosV3HideDecision {
        val view = battery?.view
        val kind = battery?.kind
        if (view != null && kind != null && isVisible(view) && isBatteryLeaf(view, kind)) {
            // R31 fix 1: every battery (classic, Compose or structural) is held at 0x0/INVISIBLE, never GONE.
            return IosV3HideDecision(
                surface,
                PIECE_BATTERY,
                IosV3HideRouteKind.HOLD,
                listOf(view),
                "battery_hold",
                true
            )
        }
        return complementOrNone(surface, PIECE_BATTERY, blacklistProven, "no_visible_node")
    }

    /**
     * The container ignore-list route. Every candidate must read the same slot as the requested piece
     * and sit under one ancestor that exposes the ignore list; otherwise the safe view route wins.
     * `mobile` covers both subIds because the container keys by the slot string, and a Compose mobile
     * stack stays on the view/Compose route (One UI 9 trees are still UNVERIFIED).
     */
    private fun routeIgnored(
        surface: IosV3Surface,
        piece: String,
        nodes: List<View>
    ): IosV3HideDecision? {
        // One UI 9's Compose stack has no verified tree; keep the view/Compose route and say why.
        if (nodes.any(::isComposeMobileStack)) return narrow(surface, piece, "compose_unverified")
        var container: ViewGroup? = null
        val slots = LinkedHashSet<String>()
        for (node in nodes) {
            val slot = IosV3IgnoredSlots.readSlot(node)
                ?: return narrow(surface, piece, "slot_unreadable")
            if (slot != piece) return narrow(surface, piece, "slot_mismatch")
            val owner = IosV3IgnoredSlots.findSupportedContainer(node)
                ?: return narrow(surface, piece, "container_without_ignored_slots")
            if (container == null) container = owner
            else if (container !== owner) return narrow(surface, piece, "mixed_containers")
            slots += slot
        }
        val owner = container ?: return narrow(surface, piece, "no_container")
        return IosV3HideDecision(
            surface,
            piece,
            IosV3HideRouteKind.IGNORED_SLOTS,
            nodes,
            "ignored_slots",
            true,
            owner,
            slots.toList()
        )
    }

    /** Records why the ignore list was not used; the view route still runs, so this is not a failure. */
    private fun narrow(
        surface: IosV3Surface,
        piece: String,
        reason: String
    ): IosV3HideDecision? {
        ignoredLog.once("${surface.name}|$piece|$reason") {
            // This is a narrowing note, not a proven hide: the view route still has to run. Logging
            // `state=proven` here made the replay count a route that never happened.
            L.i(
                "v3 hide: surface=${surface.name.lowercase()} piece=$piece route=view " +
                    "state=narrowed reason=$reason"
            )
        }
        return null
    }

    private fun complementOrNone(
        surface: IosV3Surface,
        piece: String,
        blacklistProven: Boolean,
        reason: String
    ): IosV3HideDecision =
        if (blacklistProven) {
            IosV3HideDecision(
                surface,
                piece,
                IosV3HideRouteKind.BLACKLIST,
                emptyList(),
                "blacklist_complement",
                true
            )
        } else {
            // R31i: a hidden header row has no visible node, so `no_visible_node` is **not** proof of
            // absence. It stays pending (and the row hide owns wifi/mobile); any other NONE reason is a
            // named refusal. `data` is still allowed to be absent without failing the verdict.
            IosV3HideDecision(
                surface,
                piece,
                IosV3HideRouteKind.NONE,
                emptyList(),
                reason,
                proven = false
            )
        }

    private fun isBatteryLeaf(v: View, kind: IosV3BatteryKind): Boolean {
        if (isContainer(v)) return false
        return when (kind) {
            // One shape test for attach and hide: an id-only battery (`id=battery`) must hide too.
            IosV3BatteryKind.CLASSIC -> IosV3BatteryFinder.isBatteryView(v)
            IosV3BatteryKind.COMPOSE -> isComposeHost(v)
            // A structural node is only a battery when the finder's positive evidence holds for its row;
            // an unvalidated clock/carrier text is never hidden by the router.
            IosV3BatteryKind.STRUCTURAL -> {
                val row = v.parent as? android.view.ViewGroup
                row != null && IosV3BatteryFinder.structuralBatteryEvidence(v, row)
            }
        }
    }

    private fun isBatteryShape(v: View): Boolean {
        val name = simple(v)
        return name.contains("batterymeter") ||
            name.endsWith("batteryview") ||
            name.endsWith("batteryicon")
    }

    private fun isComposeHost(v: View): Boolean {
        val name = simple(v)
        return name != "androidcomposeview" &&
            (name == "composeview" || name.endsWith("composeview"))
    }

    private fun isComposeMobileStack(v: View): Boolean = simple(v).contains("singlebindable")

    private fun isMobileLeaf(v: View): Boolean {
        val ts = tokens(v)
        if (ts.any { it.contains("type") || it.contains("data") || it.contains("activity") }) return false
        val name = simple(v)
        if (name.contains("mobile") && (name.endsWith("mobileview") || name.contains("mobilesignal"))) {
            return true
        }
        return ts.any { it == "mobile" || it == "mobile_combo" || it == "mobile_group" }
    }

    private fun isDataLeaf(v: View): Boolean = tokens(v).any {
        it == "mobile_type" || it == "data_type" || it == "data_activity" || it == "data"
    }

    /**
     * Visible = a measured leaf that is visible up to the search root; a `GONE`/`INVISIBLE`/0x0 stub,
     * a node under a hidden ancestor, or a generic wrapper with visible children is a dead node (C6).
     */
    private fun isVisibleLeaf(v: View, root: View): Boolean =
        isVisible(v) && isVisibleToRoot(v, root) && !isContainer(v) && !isWrapperWithVisibleChildren(v)

    /** A leaf must be measured on both axes; a 0x10 or 10x0 stub is still dead (aligns with refusal). */
    private fun isVisible(v: View): Boolean =
        v.visibility == View.VISIBLE && v.width > 0 && v.height > 0

    /** Every ancestor from the node up to (and including) [root] must be `VISIBLE`; size is irrelevant. */
    private fun isVisibleToRoot(v: View, root: View): Boolean {
        var node: View? = v
        while (node != null) {
            if (node.visibility != View.VISIBLE) return false
            if (node === root) return true
            node = node.parent as? View
        }
        return false
    }

    /**
     * A generic `ViewGroup` that only wraps visible children is not the leaf, even when its id/tag names
     * the piece (`FrameLayout id=wifi`). A measured vendor leaf (`*WifiView`, `*MobileView`,
     * `StatusBarIconView`, `*Type`, `TextView`, `ImageView`) may hold children and is still the leaf.
     */
    private fun isWrapperWithVisibleChildren(v: View): Boolean {
        if (v !is ViewGroup || isLeafShaped(v)) return false
        for (index in 0 until v.childCount) {
            if (v.getChildAt(index).visibility == View.VISIBLE) return true
        }
        return false
    }

    private fun isLeafShaped(v: View): Boolean {
        val name = simple(v)
        return LEAF_TOKENS.any { name.contains(it) }
    }

    /**
     * A container is any icon container, shared signal cluster, or `*Container` that is not itself the
     * battery leaf. A foreign-child battery container is the measured case (AGENTS C7), so it is
     * refused even when its name contains `Battery`.
     */
    private fun isContainer(v: View): Boolean {
        if (isIconContainer(v) || isSharedCluster(v)) return true
        val name = simple(v)
        return name.endsWith("container") && !isBatteryShape(v) && !isComposeHost(v)
    }

    private fun isAirplane(v: View): Boolean = tokens(v).any { it.contains("airplane") }

    private fun simple(v: View): String = v.javaClass.simpleName.orEmpty().lowercase()

    /** Shape tokens: simple class name, resource entry name, and a test/evidence tag when present. */
    private fun tokens(v: View): List<String> {
        val out = ArrayList<String>(3)
        out += simple(v)
        val id = v.id
        if (id != View.NO_ID && id != 0) {
            try {
                out += v.resources.getResourceEntryName(id).lowercase()
            } catch (_: Throwable) {
            }
        }
        val tag = v.tag as? String
        if (!tag.isNullOrBlank()) out += tag.lowercase()
        return out
    }

    private fun collect(root: View, predicate: (View, View) -> Boolean): List<View> {
        val out = ArrayList<View>()
        val pending = ArrayDeque<View>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val view = pending.removeLast()
            if (predicate(view, root) && !out.contains(view)) out += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) pending.add(view.getChildAt(index))
            }
        }
        return out
    }

    /** Used by [IosV3ViewHider] to refuse an airplane-shaped node that slipped through a decision. */
    internal fun isAirplaneNode(v: View): Boolean = isAirplane(v)
}

/**
 * Applies [IosV3HideDecision] with `View.GONE` on the leaf only, remembers the original visibility per
 * node, restores it exactly, and re-asserts only a node the vendor re-showed.
 *
 * It refuses a container, an airplane node, and a visible zero-sized stub with a named failure; a node the
 * vendor already hid is treated as already hidden (no failure, not re-hidden). There is no polling or
 * delayed callback: the engine calls [reassertIfNeeded] on a real state/layout change.
 * One diagnostic line is emitted per distinct decision key (AGENTS C4: `L` only, never the platform Log).
 */
internal class IosV3ViewHider(
    private val ignoredSlots: IosV3IgnoredSlots = IosV3IgnoredSlots(),
    private val batteryHold: IosV3BatteryHold = IosV3BatteryHold(),
    /** R30: a post-layout ignored-slot proof failure must fail the engine proof. */
    private val onProofFailure: (String) -> Unit = {},
    /**
     * R31 fix 1: a battery hold whose subtree proof fails must roll the whole surface back (the engine
     * detaches the block and releases the stock views), never leave a block over a held battery.
     */
    private val onBatteryHoldFailed: (String) -> Unit = {},
    /** Test seam: production posts the probe on the UI thread; a test may queue it explicitly. */
    private val postProof: (View, Runnable) -> Unit = { view, runnable ->
        view.post(runnable)
        Unit
    },
    /** R38 item 4: true when the attached row is actually visible; diagnostic only. */
    private val rowShown: () -> Boolean = { true },
    /** R41-C U8: the monotonic clock for the reassert bound; a test seam. */
    private val nowMs: () -> Long = { SystemClock.uptimeMillis() }
) {

    private val originals: MutableMap<View, Int> =
        Collections.synchronizedMap(WeakHashMap<View, Int>())
    private val logOnce = LogOnce()

    /** R41-C U8: caps vendor re-shows so a fighting vendor restores the stock row instead of looping. */
    private val reassertGuard = HideReassertGuard()

    /**
     * R41-C U8: one re-show listener per owned leaf, owned by this hider. Weak keys keep a discarded
     * surface collectable; the listener only schedules the normal coalesced reassert path.
     */
    private val hideListeners: MutableMap<View, View.OnLayoutChangeListener> =
        Collections.synchronizedMap(WeakHashMap<View, View.OnLayoutChangeListener>())

    /** The surface named on a `vendor_fight` line; updated from the hide/row/ensure entry points. */
    @Volatile
    private var lastSurface: String = "unknown"

    /** R31 fix 1: one deferred reassert key per hider (never shared across surfaces). */
    private val reassertKey: String = "hide_reassert:${System.identityHashCode(this)}"

    /**
     * R30 perf addendum 2: slots previously proven by a measured shrink, per container. A settle that
     * asks for an already-proven slot can skip the reflection apply and the post-proof entirely; a slot
     * that is merely listed is never proof on its own. Weak keys keep a discarded surface collectable.
     */
    private val provenSlots: MutableMap<ViewGroup, MutableSet<String>> =
        Collections.synchronizedMap(WeakHashMap<ViewGroup, MutableSet<String>>())

    /**
     * R31i: the row -> container binding for the visibility-independent hide. A weak row key keeps a
     * discarded header collectable; the state only remembers the last proof so a repeated pass does not
     * log the same line, while a vendor reset (slots missing, re-added) and a row becoming measured do.
     */
    private class RowIgnoreState(
        val surface: IosV3Surface,
        var container: ViewGroup,
        var lastApplied: Boolean? = null,
        var lastReason: String? = null,
        var measuredWidthLogged: Boolean = false,
        var everLogged: Boolean = false
    )

    private val rowStates: MutableMap<ViewGroup, RowIgnoreState> =
        Collections.synchronizedMap(WeakHashMap<ViewGroup, RowIgnoreState>())

    /**
     * R34 A3: a row's own scan (up to [ROW_SCAN_LIMIT] nodes, each with a `readSlot` reflection call)
     * is cached per row. The cheap steady-state check reads only the cached leaf views' visibility;
     * only a row/container identity, child-count, birth-generation or age change rescans, and a cached
     * leaf that left the row also forces a rescan.
     */
    private class RowLeaf(val view: View, val slot: String)

    private class RowScan(
        val container: ViewGroup?,
        val rowChildCount: Int,
        val containerChildCount: Int,
        val leaves: List<RowLeaf>,
        val generation: Long,
        val atMs: Long
    )

    private val rowScans: MutableMap<ViewGroup, RowScan> =
        Collections.synchronizedMap(WeakHashMap<ViewGroup, RowScan>())
    private val rowScanCount = AtomicInteger()
    private val rowReflectionCount = AtomicInteger()

    @Volatile
    private var reassertCount: Int = 0

    /** Hides every valid node in [decision]; returns what was hidden and every named refusal. */
    fun hide(decision: IosV3HideDecision): IosV3HideOutcome {
        observeSurface(decision.surface)
        return when (decision.kind) {
            IosV3HideRouteKind.NONE -> {
                // R31i: a hidden row has no visible node, so `no_visible_node` is pending, never proof
                // and never a hard failure (the row hide owns wifi/mobile; data is genuinely absent on
                // some images). Any other NONE reason stays a named failure.
                val pending = !decision.proven && decision.reason == "no_visible_node"
                val failures = if (decision.proven || pending) {
                    emptyList()
                } else {
                    listOf("${decision.piece}:${decision.reason}")
                }
                val reason = if (failures.isEmpty()) decision.reason else failures.joinToString(";")
                val state = when {
                    decision.proven -> "proven"
                    pending -> "pending"
                    else -> "failed"
                }
                log(decision, state, reason, emptyList())
                IosV3HideOutcome(emptyList(), failures, reason)
            }
            IosV3HideRouteKind.BLACKLIST -> {
                // Lane 1's in-memory augmenter owns this route; no view is touched here.
                IosV3HideOutcome(emptyList(), emptyList(), decision.reason)
            }
            IosV3HideRouteKind.HOLD -> hideBattery(decision)
            IosV3HideRouteKind.IGNORED_SLOTS -> hideByIgnoredSlots(decision)
            IosV3HideRouteKind.VIEW, IosV3HideRouteKind.COMPOSE -> {
                val (hidden, failures) = hideLeaves(decision)
                val reason = if (failures.isEmpty()) decision.reason else failures.joinToString(";")
                val state = if (failures.isEmpty() && decision.proven) "proven" else "failed"
                log(decision, state, reason, emptyList())
                IosV3HideOutcome(hidden, failures, reason)
            }
        }
    }

    /**
     * R31 fix 1: hold the battery node **and its whole subtree** at 0x0 / INVISIBLE. The views stay
     * attached and alive so their controllers keep updating. Proof is the node measuring 0x0 with zero
     * visible descendants; a failure rolls the surface back through [onBatteryHoldFailed].
     */
    private fun hideBattery(decision: IosV3HideDecision): IosV3HideOutcome {
        val view = decision.nodes.firstOrNull()
        if (view == null) {
            val failure = "${decision.piece}:no_visible_node"
            return IosV3HideOutcome(emptyList(), listOf(failure), failure)
        }
        if (IosV3HideRouter.isAirplaneNode(view)) {
            val failure = "${decision.piece}:airplane_refused"
            log(decision, "failed", "airplane_refused", emptyList())
            return IosV3HideOutcome(emptyList(), listOf(failure), failure)
        }
        // R31b fix 2: the hold never reads or writes the parent's LayoutParams. Writing 0 is
        // MATCH_CONSTRAINT in a ConstraintLayout, and the 0x0 size is owned by the generic measure
        // hook ([IosV3MeasureGate]). A view without params is still held by identity; a node that is
        // not attached simply never proves and stays fail-silent (no throw, stock bar untouched).
        val widthBefore = view.width
        val heightBefore = view.height
        val container = IosV3NodeNames.typeName(view)
        batteryHold.hold(view)
        batteryHold.awaitProof(view) { nodeZero, visibleDescendants ->
            val proven = nodeZero && visibleDescendants == 0
            val state = if (proven) "proven" else "failed"
            val reason = if (proven) "0x0" else "not_zero"
            logOnce.once(
                "hold-post|${decision.surface}|${decision.piece}|$state|$reason|$visibleDescendants"
            ) {
                L.i(
                    "v3 hide: surface=${decision.surface.name.lowercase()} piece=${decision.piece} " +
                        "route=hold state=$state reason=$reason " +
                        "visibleDescendants=$visibleDescendants widthBefore=$widthBefore " +
                        "heightBefore=$heightBefore container=$container"
                )
            }
            if (!proven) {
                runCatching { onBatteryHoldFailed("${decision.piece}:hold_unproven") }
            }
        }
        return IosV3HideOutcome(
            hidden = listOf(view),
            failures = emptyList(),
            reason = decision.reason,
            container = null,
            slots = emptyList(),
            widthBefore = widthBefore,
            widthAfter = view.width,
            heightBefore = heightBefore
        )
    }

    /**
     * R30 fix 1: add the slot to the container's own ignore list, keep the leaves GONE as the immediate
     * safety net, then prove after exactly one layout pass that the container's measured width actually
     * shrank. A slot that is merely listed is not proof: the list is what this method just wrote. The
     * child `visibleState` is logged as an extra fact only. If the list cannot be used, fail over to the
     * view hide and record `ignored_slots_unavailable`.
     */
    private fun hideByIgnoredSlots(decision: IosV3HideDecision): IosV3HideOutcome {
        val container = decision.container
        val slots = decision.slots
        if (container == null || slots.isEmpty()) {
            val (hidden, failures) = hideLeaves(decision)
            val all = failures + "${decision.piece}:ignored_slots_unavailable"
            log(decision, "failed", "ignored_slots_unavailable", emptyList())
            return IosV3HideOutcome(hidden, all, all.joinToString(";"), container, slots)
        }
        val widthBefore = container.width
        val result = runCatching { ignoredSlots.apply(container, slots) }.getOrElse {
            IosV3IgnoredSlots.Result(false, emptyList(), "apply_threw", "view")
        }
        // Immediate safety: the leaves are GONE even before the container's next measure pass.
        val (hidden, leafFailures) = hideLeaves(decision)
        val failures = leafFailures.toMutableList()
        if (!result.applied) {
            failures += "${decision.piece}:ignored_slots_unavailable"
            log(
                decision,
                "failed",
                "ignored_slots_unavailable",
                slotFacts(container, slots, widthBefore, container.width)
            )
            return IosV3HideOutcome(
                hidden,
                failures,
                failures.joinToString(";"),
                container,
                slots,
                widthBefore,
                container.width
            )
        }
        val containerLabel = containerLabel(container)
        // The cache is captured before this pass; a slot proven by an earlier measured shrink does not
        // need a second shrink to stay proven.
        val cachedProven = provenFor(container)
        postProof(container) {
            val widthAfter = container.width
            // Extra fact only: the slot is in the list we just wrote, so this can never be the proof.
            val childrenHidden = decision.nodes.all { ignoredChildHidden(container, it) }
            val shrunk = widthBefore > 0 && widthAfter < widthBefore
            // R37 B2: the same bounded leaf proof as the Duo route. It writes one line only when a
            // requested slot leaf is still visible after the hide, and reuses this hider's LogOnce.
            val hideProof = runCatching {
                DuoHideProof.probeNow(
                    surface = decision.surface.name.lowercase(),
                    slots = slots,
                    widthBefore = widthBefore,
                    widthAfter = widthAfter,
                    container = container,
                    root = container
                )
            }.getOrNull()
            hideProof?.let { proof ->
                logOnce.once("hideproof|${decision.surface}|$proof") { L.i(proof) }
            }
            val state: String
            val reason: String
            when {
                widthBefore <= 0 -> {
                    // B1: a late piece or a re-inflated container may not be measured yet. An unmeasured
                    // container cannot prove a shrink, so this is not a failure: keep the slots and the
                    // GONE leaves, and let the next measured hide/rehide pass prove the shrink.
                    state = "unmeasured"
                    reason = "container_unmeasured"
                }
                shrunk -> {
                    state = "proven"
                    reason = "ignored_slots"
                }
                slots.all { it in cachedProven } -> {
                    state = "proven"
                    reason = "ignored_slots"
                }
                result.addedSlots.isEmpty() -> {
                    // The slot was already listed but was never measured to shrink. That is not proof:
                    // keep it pending, never fail a state we did not add.
                    state = "unmeasured"
                    reason = "already_ignored_unproven"
                }
                else -> {
                    state = "failed"
                    reason = "width_unchanged"
                }
            }
            // Only the slots this call added are attributable to this shrink; a container-wide shrink
            // does not prove a pre-existing slot that was merely requested.
            if (shrunk) markProven(container, result.addedSlots)
            logOnce.once("ignored-post|${decision.surface}|${decision.piece}|$state|$reason") {
                val shown = if (state == "failed" && reason == "width_unchanged") {
                    " rowShown=${rowShown()}"
                } else {
                    ""
                }
                L.i(
                    "v3 hide: surface=${decision.surface.name.lowercase()} piece=${decision.piece} " +
                        "route=ignored_slots state=$state reason=$reason slots=${slots.joinToString(",")} " +
                        "widthBefore=$widthBefore widthAfter=$widthAfter childState=$childrenHidden " +
                        "container=$containerLabel$shown"
                )
            }
            if (state == "failed") {
                // B3: a measured non-shrink must not leave the route half-applied. Release exactly the
                // slots this call added (pre-existing vendor slots stay), keep the leaves GONE as the
                // view fallback, and report the failed proof.
                runCatching { ignoredSlots.release(container, result.addedSlots) }
                runCatching { onProofFailure("${decision.piece}:width_unchanged") }
            }
        }
        return IosV3HideOutcome(
            hidden,
            failures,
            failures.joinToString(";").ifEmpty { decision.reason },
            container,
            slots,
            widthBefore,
            container.width
        )
    }

    /** Applies `View.GONE` to every valid leaf, tracking the original visibility exactly. */
    private fun hideLeaves(decision: IosV3HideDecision): Pair<List<View>, List<String>> {
        val hidden = ArrayList<View>()
        val failures = ArrayList<String>()
        val newlyTracked = ArrayList<View>(decision.nodes.size)
        for (node in decision.nodes) {
            val refusal = refusal(node)
            if (refusal != null) {
                failures += "${decision.piece}:$refusal"
                continue
            }
            val tracked = synchronized(originals) { originals.containsKey(node) }
            // The vendor already hid this node (not us): it is already hidden, so there is
            // nothing to do and nothing to fail. Only a node we hid is re-asserted here.
            if (!tracked && node.visibility != View.VISIBLE) continue
            val added = synchronized(originals) {
                if (originals.containsKey(node)) {
                    false
                } else {
                    originals[node] = node.visibility
                    true
                }
            }
            if (added) newlyTracked += node
            node.visibility = View.GONE
            hidden += node
        }
        for (node in newlyTracked) registerHideListener(node)
        return hidden to failures
    }

    /**
     * R32b: true when the remembered row is already in the hidden state, so a reassert can return
     * without [IosV3IgnoredSlots.findRowContainer] (BFS), reflection mutation, a leaf hide or a
     * `requestLayout`. The cached container is consulted first; only its own ignore list and the row's
     * currently visible leaves are read.
     */
    fun rowHideIsCurrent(surface: IosV3Surface, row: ViewGroup): Boolean {
        DuoProbe.noteEntry("ios", "rowHideIsCurrent")
        val state = synchronized(rowStates) { rowStates[row] } ?: return false
        if (state.surface != surface || state.lastApplied != true) return false
        val container = state.container.takeIf {
            isUnder(it, row) && IosV3IgnoredSlots.supports(it)
        } ?: return false
        // R34 A3 fix 2: always re-read the live ignore list. A vendor can clear it on the same
        // container, and a cached copy would then keep this row marked current while the stock icons
        // are visible again.
        val ignored = IosV3IgnoredSlots.readIgnored(container) ?: return false
        if (!ROW_SLOTS.all { it in ignored }) return false
        return !hasVisibleRowLeaves(row, container)
    }

    /**
     * R31i: hide Wi-Fi/mobile **from the row itself**, independent of visibility. The stock row is
     * discovered from its own subtree (hidden/INVISIBLE/alpha 0 included), the row container's ignore
     * list gets exactly `wifi,mobile`, and any currently visible leaves are also GONE as the immediate
     * safety net. The proof is the slot being in `readIgnored(container)`; a hidden/unmeasured container
     * is `containerWidth=0` and stays pending width until a later pass reads its measured width. When
     * the row has no supported container this returns `applied=no reason=no_row_container` and the next
     * pass retries; it is never marked proven.
     */
    fun hideRowSlots(surface: IosV3Surface, row: ViewGroup): IosV3RowIgnoreOutcome {
        observeSurface(surface)
        val previous = synchronized(rowStates) { rowStates[row] }
        val preferred = previous?.container?.takeIf { isUnder(it, row) && IosV3IgnoredSlots.supports(it) }
        val container = preferred ?: IosV3IgnoredSlots.findRowContainer(row)
        if (container == null) {
            // No supported container: leave the visible router to keep its existing view route. Only a
            // real container apply owns the leaves, so a row without the API is not turned into `none`.
            val proof = IosV3RowIgnoreOutcome(
                applied = false,
                container = null,
                slots = ROW_SLOTS,
                containerWidth = 0,
                reason = "no_row_container"
            )
            recordRowProof(surface, row, proof)
            return proof
        }
        return applyRowSlots(surface, row, container)
    }

    /** Applies the row slots to [container] and records/logs the proof; idempotent on a repeat pass. */
    private fun applyRowSlots(
        surface: IosV3Surface,
        row: ViewGroup,
        container: ViewGroup
    ): IosV3RowIgnoreOutcome {
        val result = runCatching { ignoredSlots.apply(container, ROW_SLOTS) }.getOrElse {
            IosV3IgnoredSlots.Result(false, emptyList(), "apply_threw", "view")
        }
        // The leaves are GONE only while they are actually visible; a hidden row has nothing to hide and
        // the ignore list alone gets applied at birth. The scan is shared with the current-check path.
        val scan = rowScanFor(row, container)
        val hidden = hideVisibleRowLeaves(row, scan)
        val ignored = IosV3IgnoredSlots.readIgnored(container)
        val listed = ignored != null && ROW_SLOTS.all { it in ignored }
        val applied = result.applied && listed
        val widthAfter = container.width
        val reason = when {
            applied -> "ignored_slots"
            result.reason.isNotBlank() -> result.reason
            else -> "not_ignored"
        }
        val proof = IosV3RowIgnoreOutcome(
            applied = applied,
            container = container,
            slots = ROW_SLOTS,
            containerWidth = widthAfter,
            reason = reason,
            hidden = hidden,
            addedSlots = result.addedSlots
        )
        recordRowProof(surface, row, proof)
        return proof
    }

    /**
     * Logs a row proof on row creation, a state change, the first measured width, or a re-add after a
     * vendor reset. The line is never emitted for the same unchanged row on every open/close cycle.
     */
    private fun recordRowProof(
        surface: IosV3Surface,
        row: ViewGroup,
        proof: IosV3RowIgnoreOutcome
    ) {
        val shouldLog = synchronized(rowStates) {
            val state = rowStates[row] ?: RowIgnoreState(surface, proof.container ?: row).also {
                rowStates[row] = it
            }
            proof.container?.let { state.container = it }
            val first = state.lastApplied == null
            val changed = state.lastApplied != proof.applied || state.lastReason != proof.reason
            val measuredFirst = proof.applied && proof.containerWidth > 0 && !state.measuredWidthLogged
            val reAdded = state.everLogged && proof.addedSlots.isNotEmpty()
            if (proof.applied && proof.containerWidth > 0) state.measuredWidthLogged = true
            state.lastApplied = proof.applied
            state.lastReason = proof.reason
            val log = first || changed || measuredFirst || reAdded
            if (log) state.everLogged = true
            log
        }
        if (shouldLog) L.i(proof.line(surface, row))
    }

    /** True when a `wifi`/`mobile` leaf under [row] is still visible (a vendor reset to answer). */
    private fun hasVisibleRowLeaves(row: ViewGroup, container: ViewGroup?): Boolean {
        val scan = rowScanFor(row, container)
        return scan.leaves.any { leafVisible(it.view, row) }
    }

    /** Makes every currently visible `wifi`/`mobile` leaf under [row] GONE, tracking its original state. */
    private fun hideVisibleRowLeaves(row: ViewGroup, scan: RowScan): List<View> {
        val hidden = ArrayList<View>()
        val newlyTracked = ArrayList<View>(scan.leaves.size)
        for (leaf in scan.leaves) {
            val view = leaf.view
            if (!leafVisible(view, row)) continue
            val tracked = synchronized(originals) { originals.containsKey(view) }
            if (tracked || view.visibility == View.VISIBLE) {
                val added = synchronized(originals) {
                    if (originals.containsKey(view)) {
                        false
                    } else {
                        originals[view] = view.visibility
                        true
                    }
                }
                if (added) newlyTracked += view
                view.visibility = View.GONE
                hidden += view
            }
        }
        for (view in newlyTracked) registerHideListener(view)
        return hidden
    }

    /**
     * Returns [row]'s cached scan, rescanning when the row/container identity or child count changed,
     * a birth was recorded, the scan aged past [ROW_SCAN_TTL_MS], or a cached leaf no longer lives
     * under [row]. The scan records every `wifi`/`mobile` leaf with its slot so later checks need no
     * reflection and no tree walk.
     */
    private fun rowScanFor(row: ViewGroup, container: ViewGroup?): RowScan {
        val cached = synchronized(rowScans) {
            // The scan no longer holds its row key, so drop other rows that have detached.
            val stale = rowScans.entries.iterator()
            while (stale.hasNext()) {
                val entry = stale.next()
                if (entry.key !== row && !entry.key.isAttachedToWindow) stale.remove()
            }
            rowScans[row]
        }
        val containerCount = container?.childCount ?: -1
        if (cached != null && cached.container === container &&
            cached.rowChildCount == row.childCount &&
            cached.containerChildCount == containerCount &&
            cached.generation == IosV3Status.rowGeneration &&
            SystemClock.uptimeMillis() - cached.atMs <= ROW_SCAN_TTL_MS &&
            cached.leaves.all { leafUnder(it.view, row) }
        ) {
            return cached
        }
        val scan = scanRow(row, container)
        synchronized(rowScans) { rowScans[row] = scan }
        return scan
    }

    /** Bounded parent-chain check: a cached leaf replaced by the vendor must force a rescan. */
    private fun leafUnder(leaf: View, row: ViewGroup): Boolean {
        var node: View? = leaf
        var steps = 0
        while (node != null && steps < ROW_LEAF_PARENT_LIMIT) {
            if (node === row) return true
            node = node.parent as? View
            steps++
        }
        return false
    }

    private fun scanRow(row: ViewGroup, container: ViewGroup?): RowScan {
        rowScanCount.incrementAndGet()
        val leaves = ArrayList<RowLeaf>(4)
        val pending = ArrayDeque<View>()
        val seen = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        pending.add(row)
        var inspected = 0
        while (pending.isNotEmpty() && inspected < ROW_SCAN_LIMIT) {
            val view = pending.removeLast()
            if (!seen.add(view)) continue
            inspected++
            if (view !== row) {
                rowReflectionCount.incrementAndGet()
                val slot = IosV3IgnoredSlots.readSlot(view)
                if ((slot == "wifi" || slot == "mobile") &&
                    !IosV3HideRouter.isAirplaneNode(view)
                ) {
                    leaves += RowLeaf(view, slot)
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) pending.add(view.getChildAt(index))
            }
        }
        return RowScan(
            container = container,
            rowChildCount = row.childCount,
            containerChildCount = container?.childCount ?: -1,
            leaves = leaves,
            generation = IosV3Status.rowGeneration,
            atMs = SystemClock.uptimeMillis()
        )
    }

    /** A cached leaf is visible on both axes and along the visibility chain up to [row]. */
    private fun leafVisible(view: View, row: ViewGroup): Boolean =
        view.width > 0 && view.height > 0 && visibleInRow(view, row)

    /** VISIBLE with alpha > 0 from [view] up to (and including) [row]; size is checked by the caller. */
    private fun visibleInRow(view: View, row: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node.visibility != View.VISIBLE || node.alpha <= 0f) return false
            if (node === row) return true
            node = node.parent as? View
        }
        return false
    }

    /**
     * R31i: re-apply a row container whose vendor reset cleared a slot. Never re-hosts or re-attaches;
     * only the ignore list of the already-bound container is touched.
     */
    private fun reassertRows() {
        val rows = synchronized(rowStates) { rowStates.keys.toList() }
        for (row in rows) {
            val state = synchronized(rowStates) { rowStates[row] } ?: continue
            val container = state.container.takeIf {
                isUnder(it, row) && IosV3IgnoredSlots.supports(it)
            } ?: IosV3IgnoredSlots.findRowContainer(row) ?: continue
            runCatching { applyRowSlots(state.surface, row, container) }
        }
    }

    /**
     * R30 fix 1: after a hide/rehide pass, put the Wi-Fi/mobile leaves this hider already hid (tracked
     * in [originals] as `GONE`) onto their container's own ignore list. The visible-only router cannot
     * see them anymore, so without this the home `statusIcons` keeps the space of the GONE leaf forever
     * (190 px vs the keyguard's 108 px). Only `wifi`/`mobile` are ever added: an airplane/data leaf is
     * refused by construction, and every pre-existing vendor slot stays untouched.
     *
     * A slot that is merely listed is not proof; one `post` per surface/piece logs the measured width
     * before/after. A slot that was already proven by a measured shrink is cached, so a later settle
     * that asks only for proven slots skips both the reflection apply and the post entirely. A slot that
     * is already ignored but was never measured to shrink stays pending (`unmeasured`), never `proven`
     * and never a failure.
     */
    fun ensureIgnoredSlots(surface: IosV3Surface, root: View): IosV3IgnoredEnsure {
        observeSurface(surface)
        val tracked = synchronized(originals) {
            originals.keys.filter { it.visibility == View.GONE && isUnder(it, root) }
        }
        if (tracked.isEmpty()) return IosV3IgnoredEnsure()

        val grouped = LinkedHashMap<ViewGroup, LinkedHashSet<String>>()
        for (node in tracked) {
            val slot = IosV3IgnoredSlots.readSlot(node) ?: continue
            if (slot != "wifi" && slot != "mobile") continue
            val container = IosV3IgnoredSlots.findSupportedContainer(node) ?: continue
            grouped.getOrPut(container) { LinkedHashSet() } += slot
        }
        if (grouped.isEmpty()) return IosV3IgnoredEnsure()

        val routes = LinkedHashMap<String, String>()
        val failures = ArrayList<String>()
        for ((container, slots) in grouped) {
            val cachedProven = provenFor(container)
            // The proof cache is only a shortcut while the same container still lists the slots. A
            // vendor reset can clear the list without replacing the view, so always re-read it.
            val currentlyIgnored = IosV3IgnoredSlots.readIgnored(container)
            if (slots.all { it in cachedProven } &&
                currentlyIgnored != null && slots.all { it in currentlyIgnored }
            ) {
                // Nothing to apply and nothing to measure: this exact set is proven for this container
                // and is still listed, so skip the reflection write and the post (R30 perf addendum 2).
                for (slot in slots) routes[slot] = "ignored_slots"
                continue
            }
            val widthBefore = container.width
            val result = runCatching { ignoredSlots.apply(container, slots) }.getOrElse {
                IosV3IgnoredSlots.Result(false, emptyList(), "apply_threw", "view")
            }
            if (!result.applied) {
                for (slot in slots) {
                    failures += "$slot:ignored_slots_unavailable"
                    logEnsure(
                        surface, slot, "failed", result.reason, slots,
                        widthBefore, container.width, container
                    )
                }
                continue
            }
            for (slot in slots) routes[slot] = "ignored_slots"
            val added = result.addedSlots.toSet()
            postProof(container) {
                val widthAfter = container.width
                val shrunk = widthBefore > 0 && widthAfter < widthBefore
                // Only the slots this call added are attributable to this shrink; a pre-existing slot
                // that was merely requested is not proven by a container-wide shrink.
                if (shrunk) markProven(container, added)
                for (slot in slots) {
                    val state: String
                    val reason: String
                    when {
                        widthBefore <= 0 -> {
                            // A late piece/re-inflated container may not be measured yet: pending, not
                            // failed.
                            state = "unmeasured"
                            reason = "container_unmeasured"
                        }
                        shrunk -> {
                            state = "proven"
                            reason = "ignored_slots"
                        }
                        slot in cachedProven -> {
                            // Proven by an earlier measured shrink; no second shrink is required.
                            state = "proven"
                            reason = "ignored_slots"
                        }
                        slot !in added -> {
                            // Already listed but never measured to shrink. Not proof: keep it pending.
                            state = "unmeasured"
                            reason = "already_ignored_unproven"
                        }
                        else -> {
                            state = "failed"
                            reason = "width_unchanged"
                        }
                    }
                    logEnsure(surface, slot, state, reason, slots, widthBefore, widthAfter, container)
                    if (state == "failed") {
                        runCatching { ignoredSlots.release(container, result.addedSlots) }
                        runCatching { onProofFailure("$slot:width_unchanged") }
                    }
                }
            }
        }
        return IosV3IgnoredEnsure(routes, failures)
    }

    /** Slots already proven for [container] by a measured shrink. */
    private fun provenFor(container: ViewGroup): Set<String> =
        synchronized(provenSlots) { provenSlots[container]?.toSet() ?: emptySet() }

    /** Marks [slots] proven for [container]; only called after a measured `widthAfter < widthBefore`. */
    private fun markProven(container: ViewGroup, slots: Collection<String>) {
        synchronized(provenSlots) {
            val current = provenSlots[container] ?: LinkedHashSet<String>().also {
                provenSlots[container] = it
            }
            current += slots
        }
    }

    private fun logEnsure(
        surface: IosV3Surface,
        piece: String,
        state: String,
        reason: String,
        slots: Collection<String>,
        widthBefore: Int,
        widthAfter: Int,
        container: View
    ) {
        logOnce.once("ensure|${surface.name}|$piece|$state|$reason") {
            val shown = if (state == "failed" && reason == "width_unchanged") {
                " rowShown=${rowShown()}"
            } else {
                ""
            }
            L.i(
                "v3 hide: surface=${surface.name.lowercase()} piece=$piece route=ignored_slots " +
                    "state=$state reason=$reason slots=${slots.joinToString(",")} " +
                    "widthBefore=$widthBefore widthAfter=$widthAfter " +
                    "container=${containerLabel(container)}$shown"
            )
        }
    }

    /** True when [view] is [root] or one of its descendants. */
    private fun isUnder(view: View, root: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node === root) return true
            node = node.parent as? View
        }
        return false
    }

    /** R41-C U8: remembers the surface for the fight line and re-arms a guard left over from a dead hold. */
    private fun observeSurface(surface: IosV3Surface) {
        lastSurface = surface.name.lowercase()
        reclaimGuardIfIdle()
    }

    /**
     * A guard that already stopped on a fight is only reused once its hide was fully restored (no owned
     * nodes remain); a live hold must keep its current window/budget instead of resetting every pass.
     */
    private fun reclaimGuardIfIdle() {
        val idle = synchronized(originals) { originals.isEmpty() }
        if (idle && reassertGuard.reasserts > 0) {
            reassertGuard.reset()
            // The guard is re-armed for a NEW hide cycle, so the cached count must start from zero:
            // otherwise a later 1-flip cycle would still report the previous cycle's total.
            reassertCount = 0
        }
    }

    /** One re-show listener for one owned leaf; it only schedules the coalesced reassert path. */
    private fun registerHideListener(node: View) {
        val already = synchronized(hideListeners) { hideListeners.containsKey(node) }
        if (already) return
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // Never mutate inside layout: reassertIfNeeded posts through IosV3LayoutPass when needed.
            reassertIfNeeded()
        }
        synchronized(hideListeners) { hideListeners[node] = listener }
        runCatching { node.addOnLayoutChangeListener(listener) }
    }

    private fun removeAllHideListeners() {
        val snapshot = synchronized(hideListeners) {
            val copy = hideListeners.entries.map { it.key to it.value }
            hideListeners.clear()
            copy
        }
        for ((node, listener) in snapshot) {
            runCatching { node.removeOnLayoutChangeListener(listener) }
        }
    }

    /** Re-hides only nodes we already hid that the vendor re-showed; returns how many. */
    fun reassertIfNeeded(): Int {
        // R31 fix 1: this normally runs from the posted state queue, but guard the visibility mutation
        // anyway: if a caller reaches it inside a traversal, it runs on the next main-loop turn.
        var count = 0
        IosV3LayoutPass.run("hide_reassert", reassertKey) {
            count = reassertNow()
        }
        return count
    }

    /**
     * R41-C U8: re-hide every node the vendor flipped back, bounded by [reassertGuard]. One reassert
     * pass takes exactly ONE guard decision, however many leaves the vendor re-showed: a single
     * multi-icon relayout is one vendor event and must spend one budget slot, not one per leaf. A
     * vendor that fights past the budget is not answered forever: the guard stops, the stock row is
     * restored whole and the failure is reported once. A pass with no flip never touches the guard.
     *
     * Returns the number of re-hidden leaves (the guard event count is [reasserts]).
     */
    private fun reassertNow(): Int {
        val pending = synchronized(originals) {
            originals.keys.filter { it.visibility != View.GONE }
        }
        if (pending.isEmpty()) {
            // R31i: a vendor reset can clear the row container's list without replacing the view; re-apply
            // only the slots this hider added on the row it was bound to. No host/attach work happens here.
            reassertRows()
            return 0
        }
        return when (val decision = reassertGuard.onVendorReshow(nowMs())) {
            is HideReassertGuard.Decision.Reassert -> {
                for (view in pending) view.visibility = View.GONE
                // One vendor event, one budget slot: a multi-leaf relayout never spends several.
                reassertCount = (reassertCount + 1).coerceAtMost(MAX_REASSERTS)
                reassertRows()
                pending.size
            }
            is HideReassertGuard.Decision.VendorFight -> {
                reassertCount = maxOf(reassertCount, decision.count).coerceAtMost(MAX_REASSERTS)
                logVendorFight(decision.count)
                runCatching { onProofFailure("hide:vendor_fight") }
                // Fail silent: restore the stock row whole (which also drops the listeners).
                restoreAll()
                0
            }
        }
    }

    /** One `vendor_fight` line per hider lifetime (never per frame); the fight already stopped us. */
    private fun logVendorFight(reasserts: Int) {
        logOnce.once("vendor_fight|$lastSurface") {
            L.i(
                "v3 hide: surface=$lastSurface state=vendor_fight reason=vendor_fight " +
                    "reasserts=$reasserts"
            )
        }
    }

    /**
     * Restores each node's original visibility exactly, releases every ignored slot this hider added
     * and every held battery. The reassert counter is cumulative within one hide cycle and is reset
     * when the guard is re-armed after an idle restore (see [reclaimGuardIfIdle]).
     */
    fun restoreAll() {
        // Drop the per-leaf re-show listeners before the nodes are restored (and before a fight's
        // restore) so a restored node cannot schedule another reassert.
        removeAllHideListeners()
        val snapshot = synchronized(originals) {
            originals.entries.map { it.key to it.value }
        }
        for ((view, visibility) in snapshot) view.visibility = visibility
        synchronized(originals) { originals.clear() }
        synchronized(provenSlots) { provenSlots.clear() }
        synchronized(rowStates) { rowStates.clear() }
        synchronized(rowScans) { rowScans.clear() }
        runCatching { ignoredSlots.releaseAll() }
        // R31 review fix 1: release only this hider's own holds. A process-global draw-gate clear here
        // wiped the suppression of another surface's held battery; releaseAll unregisters its views.
        runCatching { batteryHold.releaseAll() }
    }

    fun hiddenCount(): Int = synchronized(originals) { originals.size }

    /** Test seam: full row-tree scans performed (a steady row must not grow this after the first). */
    internal fun rowHideScanCountForTest(): Int = rowScanCount.get()

    /** Test seam: per-node `readSlot` reflection calls made while scanning rows. */
    internal fun rowHideReflectionCountForTest(): Int = rowReflectionCount.get()

    /** Test seam: resets the row-scan counters without disturbing the cache. */
    internal fun resetRowScanCountersForTest() {
        rowScanCount.set(0)
        rowReflectionCount.set(0)
    }

    /**
     * R31g: hide only the adopted battery's descendants and keep the battery itself VISIBLE as the
     * draw host. The host's own visibility, params and position are never touched; restore is exact.
     */
    fun holdHostChildren(node: View) {
        runCatching { batteryHold.hostChildren(node) }
    }

    /** R31g: undo [holdHostChildren] for one host (exact visibility restore), idempotent. */
    fun releaseHost(node: View) {
        runCatching { batteryHold.release(node) }
    }

    /**
     * The battery-hold visible-descendant count for [node], or 0 when it is not held. This is the
     * trace path: it reads the hold without refreshing it (see [IosV3BatteryHold.visibleDescendantsForTrace]).
     */
    fun heldVisibleDescendants(node: View): Int =
        runCatching { batteryHold.visibleDescendantsForTrace(node) }.getOrDefault(0)

    /**
     * R38 item 4: the held descendants that can still draw. A visible child the draw gate suppresses is
     * excluded, so a vendor restore it answers does not fail the host proof.
     */
    fun heldDrawableDescendants(node: View): Int =
        runCatching {
            batteryHold.visibleDrawableDescendants(node, IosV3DrawGate.installedForTest())
        }.getOrDefault(0)

    fun reasserts(): Int = reassertCount

    private fun log(
        decision: IosV3HideDecision,
        state: String,
        reason: String,
        extra: List<String>
    ) {
        val suffix = if (extra.isEmpty()) "" else " " + extra.joinToString(" ")
        val key = "surface=${decision.surface.name}|piece=${decision.piece}|route=${decision.kind}|" +
            "state=$state|reason=$reason$suffix"
        logOnce.once(key) {
            L.i(
                "v3 hide: surface=${decision.surface.name.lowercase()} piece=${decision.piece} " +
                    "route=${decision.kind.name.lowercase()} state=$state reason=$reason$suffix"
            )
        }
    }

    private fun slotFacts(
        container: View,
        slots: List<String>,
        widthBefore: Int,
        widthAfter: Int
    ): List<String> = listOf(
        "slots=${slots.joinToString(",")}",
        "widthBefore=$widthBefore",
        "widthAfter=$widthAfter",
        "container=${containerLabel(container)}"
    )

    private fun containerLabel(container: View): String =
        "${IosV3NodeNames.typeName(container)}#${IosV3NodeNames.idName(container)}"

    /**
     * The child is effectively hidden when its slot is in the container's ignore list, or its
     * `mVisibleState`/`visibleState` is 2. When neither field is readable the caller falls back to the
     * width shrink.
     */
    private fun ignoredChildHidden(container: ViewGroup, node: View): Boolean {
        val slot = IosV3IgnoredSlots.readSlot(node)
        val ignored = IosV3IgnoredSlots.readIgnored(container)
        if (slot != null && ignored != null) return slot in ignored
        val state = intField(node, "mVisibleState") ?: intField(node, "visibleState")
        if (state != null) return state == VISIBLE_STATE_ICON_HIDDEN
        return false
    }

    private fun intField(view: View, name: String): Int? {
        var current: Class<*>? = view.javaClass
        while (current != null) {
            val field = try {
                current.getDeclaredField(name)
            } catch (_: Throwable) {
                null
            }
            if (field != null) {
                return try {
                    field.isAccessible = true
                    field.getInt(view)
                } catch (_: Throwable) {
                    null
                }
            }
            current = current.superclass
        }
        return null
    }

    private fun refusal(node: View): String? {
        if (IosV3HideRouter.isAirplaneNode(node)) return "airplane_refused"
        if (IosV3HideRouter.isIconContainer(node) || IosV3HideRouter.isSharedCluster(node)) {
            return "container_refused"
        }
        val already = synchronized(originals) { originals.containsKey(node) }
        if (already) return null
        val name = node.javaClass.simpleName.orEmpty().lowercase()
        if (name.endsWith("container")) return "container_refused"
        // A vendor-hidden node is already in the desired state; the caller skips it without a failure.
        if (node.visibility != View.VISIBLE) return null
        if (node.width <= 0 || node.height <= 0) return "zero_stub"
        return null
    }

    private companion object {
        /** `StatusIconContainer.updateStates` L415-416 sets an ignored slot to `visibleState=2`. */
        const val VISIBLE_STATE_ICON_HIDDEN = 2

        /** The two slots the row hide owns; airplane is always the system's own icon. */
        val ROW_SLOTS = listOf("wifi", "mobile")

        /** R34 A3 fix 2: the row-scan backstop when no birth event reaches the hide route (1.5 s). */
        const val ROW_SCAN_TTL_MS = 1_500L

        /** Bounded parent-chain length when validating a cached leaf is still inside its row. */
        const val ROW_LEAF_PARENT_LIMIT = 24

        /** A bounded row scan: a cyclic/absurd tree is undeterminable rather than a hang. */
        const val ROW_SCAN_LIMIT = 512

        /** R41-C U8: the measured acceptance bound: never report more than three reasserts. */
        const val MAX_REASSERTS = 3
    }
}
