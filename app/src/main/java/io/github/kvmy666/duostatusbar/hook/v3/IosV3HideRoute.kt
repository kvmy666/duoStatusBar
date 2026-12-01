package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.util.Collections
import java.util.WeakHashMap

/** How a piece is hidden. [BLACKLIST] never touches a view; it is the in-memory complement only. */
internal enum class IosV3HideRouteKind { VIEW, COMPOSE, BLACKLIST, NONE }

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
    val proven: Boolean
)

/** What [IosV3ViewHider.hide] actually did: the nodes now GONE, and every named refusal. */
internal data class IosV3HideOutcome(
    val hidden: List<View>,
    val failures: List<String>,
    val reason: String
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
            val compose = kind == IosV3BatteryKind.COMPOSE || isComposeHost(view)
            return IosV3HideDecision(
                surface,
                PIECE_BATTERY,
                if (compose) IosV3HideRouteKind.COMPOSE else IosV3HideRouteKind.VIEW,
                listOf(view),
                if (kind == IosV3BatteryKind.STRUCTURAL) "structural_leaf" else "visible_leaf",
                true
            )
        }
        return complementOrNone(surface, PIECE_BATTERY, blacklistProven, "no_visible_node")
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
            // An absent piece is not a failure: AOSP 17 has no separate `data` leaf, and Wi-Fi/mobile
            // can be absent on a Wi-Fi-only or airplane image. Only `no_visible_node` proves that
            // absence; any other NONE reason is still a named refusal.
            IosV3HideDecision(
                surface,
                piece,
                IosV3HideRouteKind.NONE,
                emptyList(),
                reason,
                reason == "no_visible_node"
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
     * battery leaf. `MiuiStatusBatteryContainer` is the measured foreign-child case (AGENTS C7), so it is
     * refused even though its name contains `Battery`.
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
internal class IosV3ViewHider {

    private val originals: MutableMap<View, Int> =
        Collections.synchronizedMap(WeakHashMap<View, Int>())
    private val logOnce = LogOnce()

    @Volatile
    private var reassertCount: Int = 0

    /** Hides every valid node in [decision]; returns what was hidden and every named refusal. */
    fun hide(decision: IosV3HideDecision): IosV3HideOutcome {
        val hidden = ArrayList<View>()
        val failures = ArrayList<String>()
        when (decision.kind) {
            IosV3HideRouteKind.NONE -> {
                if (!decision.proven) failures += "${decision.piece}:${decision.reason}"
            }
            IosV3HideRouteKind.BLACKLIST -> {
                // Lane 1's in-memory augmenter owns this route; no view is touched here.
            }
            IosV3HideRouteKind.VIEW, IosV3HideRouteKind.COMPOSE -> {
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
                    synchronized(originals) {
                        if (!originals.containsKey(node)) originals[node] = node.visibility
                    }
                    node.visibility = View.GONE
                    hidden += node
                }
            }
        }
        val reason = if (failures.isEmpty()) decision.reason else failures.joinToString(";")
        val state = if (failures.isEmpty() && decision.proven) "proven" else "failed"
        logOnce.once(
            "surface=${decision.surface.name}|piece=${decision.piece}|route=${decision.kind}|" +
                "state=$state|reason=$reason"
        ) {
            L.i(
                "v3 hide: surface=${decision.surface.name.lowercase()} piece=${decision.piece} " +
                    "route=${decision.kind.name.lowercase()} state=$state reason=$reason"
            )
        }
        return IosV3HideOutcome(hidden, failures, reason)
    }

    /** Re-hides only nodes we already hid that the vendor re-showed; returns how many. */
    fun reassertIfNeeded(): Int {
        val pending = synchronized(originals) {
            originals.keys.filter { it.visibility != View.GONE }
        }
        for (view in pending) view.visibility = View.GONE
        if (pending.isNotEmpty()) reassertCount += pending.size
        return pending.size
    }

    /** Restores each node's original visibility exactly; the reassert counter stays cumulative. */
    fun restoreAll() {
        val snapshot = synchronized(originals) {
            originals.entries.map { it.key to it.value }
        }
        for ((view, visibility) in snapshot) view.visibility = visibility
        synchronized(originals) { originals.clear() }
    }

    fun hiddenCount(): Int = synchronized(originals) { originals.size }

    fun reasserts(): Int = reassertCount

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
}
