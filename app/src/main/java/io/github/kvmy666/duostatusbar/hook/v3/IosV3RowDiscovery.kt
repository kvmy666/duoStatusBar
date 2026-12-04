package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup
import java.util.concurrent.atomic.AtomicInteger

/**
 * Generic battery-row discovery for the shade window.
 *
 * A header that carries a battery is a row whether it is visible, INVISIBLE, or at alpha 0: the owner
 * phone's collapsed shade header is laid out while hidden. The only size rule is on the **row** itself
 * (`width > 0 && height > 0`), so a stock battery that our own hold has made 0x0 is still discovered
 * from the measured row and its shape. The module's own block is never a battery, and a 0x0 row is
 * skipped.
 *
 * Results are one node per distinct parent row, ordered by the tree walk. Within one row the visible,
 * largest battery shape wins; a hidden variant is still eligible when it is the only one. The shapes
 * come from [IosV3BatteryFinder], so there is no vendor name anywhere in this discovery.
 */
internal object IosV3RowDiscovery {

    /** One full-tree walk per [rows] call; a test proves the runtime cache makes later passes 0. */
    private val walkCount = AtomicInteger()

    fun rows(root: View): List<IosV3BatteryNode> {
        walkCount.incrementAndGet()
        val candidates = ArrayList<IosV3BatteryNode>(4)
        walk(root, candidates)
        val byRow = LinkedHashMap<ViewGroup, IosV3BatteryNode>(candidates.size)
        for (node in candidates) {
            val previous = byRow[node.row]
            if (previous == null || better(node, previous)) byRow[node.row] = node
        }
        return byRow.values.toList()
    }

    private fun walk(view: View, out: MutableList<IosV3BatteryNode>) {
        val parent = view.parent as? ViewGroup
        // The row, not the battery, must be measured: a held battery can legitimately be 0x0 while the
        // header row still has its real box. A child inside a real battery leaf (the percentage text,
        // the icon sub-view) is never a second row.
        if (parent != null && !underBatteryLeaf(view)) {
            // R31f fix 3: a battery wrapped in a `*BatteryContainer` lays out only its own children, so
            // the container is never the row. Walk up past every container to the header that owns it;
            // the resolved header is the row key, which also dedupes two batteries in the same header.
            val row = resolveRow(parent)
            if (row != null && row.width > 0 && row.height > 0) {
                nodeFor(view, row)?.let { out += it }
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) walk(view.getChildAt(index), out)
        }
    }

    /** The nearest parent that is not a battery container, bounded so a cyclic tree cannot hang. */
    private fun resolveRow(start: ViewGroup): ViewGroup? {
        var row: ViewGroup? = start
        var depth = 0
        while (row != null && depth < ROW_WALK_LIMIT) {
            if (!IosV3BatteryFinder.isBatteryContainer(row)) return row
            row = row.parent as? ViewGroup
            depth++
        }
        return null
    }

    private fun nodeFor(view: View, row: ViewGroup): IosV3BatteryNode? {
        if (IosV3BatteryFinder.isOwnBlock(view)) return null
        if (IosV3BatteryFinder.isBatteryContainer(view)) return null
        if (IosV3BatteryFinder.isBatteryView(view)) {
            return node(view, IosV3BatteryKind.CLASSIC, row, "row_discovery:classic_battery_view")
        }
        if (IosV3BatteryFinder.isComposeHost(view)) {
            val id = IosV3NodeNames.idName(view)
            val positional = hasIconContainerChild(row) && lastNonIconChild(row) === view
            if (!id.contains("battery") && !positional) return null
            return node(
                view,
                IosV3BatteryKind.COMPOSE,
                row,
                if (id.contains("battery")) {
                    "row_discovery:compose_battery_id"
                } else {
                    "row_discovery:compose_position"
                }
            )
        }
        // A row that owns the icon strip can carry an anonymous last child as the battery position.
        if (view is ViewGroup && hasIconContainerChild(view)) {
            val candidate = lastNonIconChild(view) ?: return null
            if (candidate === view || IosV3BatteryFinder.isComposeHost(candidate)) return null
            if (!IosV3BatteryFinder.structuralBatteryEvidence(candidate, view)) return null
            return node(
                candidate,
                IosV3BatteryKind.STRUCTURAL,
                view,
                "row_discovery:last_non_icon_child"
            )
        }
        return null
    }

    private fun node(
        battery: View,
        kind: IosV3BatteryKind,
        row: ViewGroup,
        evidence: String
    ): IosV3BatteryNode = IosV3BatteryNode(
        view = battery,
        kind = kind,
        row = row,
        idName = IosV3NodeNames.idName(battery),
        evidence = evidence,
        laidOut = battery.width > 0 && battery.height > 0
    )

    /** True when [view] sits inside a real battery leaf (not merely a battery container). */
    private fun underBatteryLeaf(view: View): Boolean {
        var node = view.parent
        while (node != null) {
            if (node is View && IosV3BatteryFinder.isBatteryView(node)) return true
            node = node.parent
        }
        return false
    }

    private fun hasIconContainerChild(row: ViewGroup): Boolean {
        for (index in 0 until row.childCount) {
            if (IosV3BatteryFinder.isIconContainer(row.getChildAt(index))) return true
        }
        return false
    }

    /** The last non-icon, non-battery child regardless of visibility (a hidden header still counts). */
    private fun lastNonIconChild(row: ViewGroup): View? {
        for (index in row.childCount - 1 downTo 0) {
            val child = row.getChildAt(index) ?: continue
            if (IosV3BatteryFinder.isIconContainer(child)) continue
            if (IosV3BatteryFinder.isBatteryView(child)) continue
            if (IosV3BatteryFinder.isBatteryContainer(child)) continue
            if (IosV3BatteryFinder.isOwnBlock(child)) continue
            return child
        }
        return null
    }

    /** Visible-and-larger first; the same row's other candidates then lose. */
    private fun better(candidate: IosV3BatteryNode, current: IosV3BatteryNode): Boolean {
        val candidateVisible = visibleChain(candidate.view)
        val currentVisible = visibleChain(current.view)
        if (candidateVisible != currentVisible) return candidateVisible
        val candidateArea = candidate.view.width.toLong() * candidate.view.height.toLong()
        val currentArea = current.view.width.toLong() * current.view.height.toLong()
        return candidateArea > currentArea
    }

    private fun visibleChain(view: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node.visibility != View.VISIBLE || node.alpha <= 0f) return false
            node = node.parent as? View
        }
        return true
    }

    private const val ROW_WALK_LIMIT = 24

    /** Test seam: how many full-tree [rows] walks have run. */
    internal fun walkCountForTest(): Int = walkCount.get()

    /** Test seam: resets the walk counter (the object lives for the process). */
    internal fun resetWalkCountForTest() {
        walkCount.set(0)
    }
}
