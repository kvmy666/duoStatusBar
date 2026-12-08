package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup

/**
 * The host-shape policy: a battery node may become the draw host only when it does not also draw other
 * status icons. Extracted verbatim from `IosV3Engine` (R38 item 3); the only behaviour change is the
 * positional anonymous-Compose rule in [isSharedCompose].
 *
 * R31g2: a battery-only Compose node *is* a valid host. AOSP 17's only anchor is
 * `ComposeView#battery_meter_composable_view 80x34`, which draws nothing but the battery; the old
 * "every Compose node is shared" rule left the module at `node_shared` with the stock surface intact. A
 * Compose node is accepted only when it is battery-specific by id/class **or** sits in the battery slot
 * **and** its bounds are a battery slot (not the full row, no overlap with the signal/wifi cluster). A
 * shared icon-cluster Compose node (e.g. `status_bar_icons`, or a class that names the strip) keeps
 * stock.
 *
 * Field evidence for the positional rule (u1207 Samsung SM-A366B/A356E/S948B/A546E trees): the battery
 * id `battery` is GONE 0x0 while an anonymous 63..79 px Compose sits last in `system_icons` and draws
 * only the battery; the vendor A16 Samsung `BatteryMeterView` is battery-only
 * (`BatteryMeterView.java:35,370-375`). A named Compose (`#battery_meter_composable_view`) still wins by
 * id/class.
 */
internal object IosV3HostPolicy {

    /**
     * R39 hotfix (C6): a row is adoptable only when neither the row nor any ancestor up to [root] is
     * [View.GONE].
     *
     * A vendor lays a widget out but never draws it under a GONE ancestor. Samsung A17 keeps a dead
     * `common_statusbar_battery_container_internal` (vis=8) inside `keyguard_status_view` (vis=8) in
     * the QS window and attaches it every ~550 ms; adopting it hides the wrong stock bar and draws
     * nothing. INVISIBLE and 0x0 rows stay adoptable: the u1207 frozen trees show a hidden battery
     * leaf in a shown/INVISIBLE row (R38-A), and a row merely hidden while the panel is closed is
     * still the real host once it is shown. Only GONE is a hard no.
     */
    fun hasGoneAncestor(row: View, root: View?): Boolean {
        var node: View? = row
        while (node != null) {
            if (node.visibility == View.GONE) return true
            if (node === root) break
            node = node.parent as? View
        }
        return false
    }

    /** The adoption gate for a discovered row; see [hasGoneAncestor]. */
    fun isAdoptableRow(row: View, root: View?): Boolean = !hasGoneAncestor(row, root)

    fun isShared(node: IosV3BatteryNode): Boolean {
        if (node.kind == IosV3BatteryKind.COMPOSE) return isSharedCompose(node)
        val group = node.view as? ViewGroup ?: return false
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child.visibility != View.VISIBLE) continue
            val name = IosV3NodeNames.typeName(child).lowercase()
            val id = IosV3NodeNames.idName(child).lowercase()
            if (SHARED_HOST_TOKENS.any { token -> name.contains(token) || id.contains(token) }) {
                return true
            }
        }
        return false
    }

    /**
     * A Compose node is shared unless its id/class names the battery **or** it sits in the battery slot,
     * and its measured bounds stay in the battery slot. A cached node (`laidOut=false`) was already
     * accepted by shape, so only the name/position rule applies to it; a fresh find always has real
     * bounds to check.
     */
    private fun isSharedCompose(node: IosV3BatteryNode): Boolean {
        val name = IosV3NodeNames.typeName(node.view).lowercase()
        val id = IosV3NodeNames.idName(node.view).lowercase()
        val batterySpecific = id.contains("battery") || name.contains("battery")
        val sharedShape = COMPOSE_SHARED_TOKENS.any { token -> id.contains(token) || name.contains(token) }
        if (sharedShape) return true
        if (!batterySpecific && !IosV3BatteryFinder.isBatteryPositionCompose(node.view, node.row)) {
            // R38 item 3: an anonymous Compose in the battery slot (last non-icon child, narrower than
            // the row, clear of the icon cluster) is battery-only; a bare/anonymous cluster is not.
            return true
        }
        return spansIconCluster(node)
    }

    /**
     * True when a laid-out Compose node is not a battery slot: it fills the row or crosses into the
     * sibling signal/wifi cluster. A battery-only Compose view is narrower than the row and sits clear
     * of the cluster; a shared node (battery plus signal/wifi) spans both.
     */
    private fun spansIconCluster(node: IosV3BatteryNode): Boolean {
        val view = node.view
        val row = node.row
        if (!node.laidOut || view.width <= 0 || view.height <= 0) return false
        if (row.width > 0 && view.width >= row.width) return true
        for (index in 0 until row.childCount) {
            val child = row.getChildAt(index)
            if (child === view) continue
            if (!IosV3BatteryFinder.isIconContainer(child)) continue
            if (child.width <= 0 || child.height <= 0) continue
            val overlap = minOf(view.right, child.right) - maxOf(view.left, child.left)
            if (overlap > HOST_CLUSTER_OVERLAP_TOLERANCE_PX) return true
        }
        return false
    }

    /** A host child with one of these shapes means the node also draws non-battery icons. */
    private val SHARED_HOST_TOKENS = listOf(
        "wifi", "mobile", "signal", "airplane", "bluetooth", "clock", "carrier", "alarm"
    )

    /**
     * A Compose id/class with one of these shapes is an icon-cluster/strip node, never a battery slot.
     * `status_bar_icons` is the AOSP shared-node name; the rest are the same strip shapes.
     */
    private val COMPOSE_SHARED_TOKENS = SHARED_HOST_TOKENS + listOf(
        "icons", "cluster", "status_bar", "shade_header"
    )

    /** Nothing but the icon cluster may share a pixel row with the battery host. */
    private const val HOST_CLUSTER_OVERLAP_TOLERANCE_PX = 2
}
