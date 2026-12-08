package io.github.kvmy666.duostatusbar.hook.locate

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryFinder
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryKind
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryNode
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostPolicy
import io.github.kvmy666.duostatusbar.hook.v3.IosV3NodeNames
import io.github.kvmy666.duostatusbar.hook.v3.IosV3RowDiscovery
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import java.util.Locale

/** The four surfaces that can own a battery host, independent of the v3 internal surface enum. */
enum class HostSurface { HOME, KEYGUARD, SHADE, QS }

/** Map a v3 surface onto the locator surface; the two enums are kept in sync by shape only. */
internal fun IosV3Surface.toHostSurface(): HostSurface = when (this) {
    IosV3Surface.HOME -> HostSurface.HOME
    IosV3Surface.KEYGUARD -> HostSurface.KEYGUARD
    IosV3Surface.SHADE -> HostSurface.SHADE
    IosV3Surface.QS -> HostSurface.QS
}

/**
 * The ink a host really draws: the battery node box after a visible percentage text inside it is
 * removed. `0` means unknown (an unmeasured/pending node), never "zero pixels are fine".
 */
data class BatteryInk(val widthPx: Int, val heightPx: Int, val evidence: String)

/**
 * One scored host candidate. [capRow] is the view whose height supplied the cover cap (the window
 * root or the adopted row) and is `null` when the cap is unknown (`capPx == 0`). [surface] is filled
 * by [HostLocator.locate]; [HostLocator.ranked] exposes the neutral [HostSurface.HOME] label.
 */
internal data class HostChoice(
    val surface: HostSurface,
    val node: IosV3BatteryNode,
    val ink: BatteryInk,
    val row: ViewGroup,
    val rowHeightPx: Int,
    val capRow: View?,
    val capPx: Int,
    val score: Int,
    val evidence: String
)

/**
 * The single locator both modes adopt from: row discovery from [IosV3RowDiscovery], one visibility/
 * ink/first-band rule, then a deterministic score. Pure reads only — it never measures, lays out or
 * mutates a view, and it never throws or logs.
 *
 * Discovery is shape based (no vendor name, no id-substring surface/role guess); only the battery
 * shape helpers and the percentage-text test look at an id, and only for their own token.
 */
internal object HostLocator {

    fun ranked(
        root: View,
        excludeRows: Set<View> = emptySet(),
        excludeRoots: List<View> = emptyList()
    ): List<HostChoice> = runCatching {
        ranked(IosV3RowDiscovery.rows(root), root, excludeRows, excludeRoots)
    }.getOrDefault(emptyList())

    /** The ranked list over an already discovered row list (the iOS runtime's cached nodes). */
    fun ranked(
        nodes: List<IosV3BatteryNode>,
        root: View,
        excludeRows: Set<View> = emptySet(),
        excludeRoots: List<View> = emptyList()
    ): List<HostChoice> = adoptable(nodes, root, excludeRows, excludeRoots)
        .sortedWith(CHOICE_ORDER)

    /**
     * The surviving choices in **discovery order** (no sort). Callers that assign surfaces by tree
     * order — the iOS runtime — use this so an equal-scored group keeps its first/second/third order.
     */
    fun adoptable(
        nodes: List<IosV3BatteryNode>,
        root: View,
        excludeRows: Set<View> = emptySet(),
        excludeRoots: List<View> = emptyList()
    ): List<HostChoice> = runCatching {
        val seenRows = HashSet<View>()
        val choices = ArrayList<HostChoice>(4)
        for (node in nodes) {
            val row = node.row
            if (!seenRows.add(row)) continue
            if (isExcluded(row, excludeRows, excludeRoots)) continue
            // A GONE ancestor anywhere between the battery node and the root means the vendor lays the
            // widget out but never draws it (a dead battery inside a GONE sub-container, U7). The row
            // may resolve *above* that dead container, so check the node's own chain and not just the
            // row. A GONE/INVISIBLE/0x0 node itself stays eligible: only a strict ancestor that is
            // GONE is fatal (pending rows keep the iOS path alive).
            if (IosV3HostPolicy.hasGoneAncestor(row, root)) continue
            if (IosV3HostPolicy.hasGoneAncestor(node.view.parent as? View ?: row, root)) continue
            if (row.width <= 0 || row.height <= 0) continue
            // Status-bar band: the row must live in the top third of a window that is tall enough for
            // thirds to mean anything. `row.top` is parent-relative, so use the accumulated offset to
            // the root; this rejects an AOD row deep in a tall window while accepting a real
            // status-bar row that sits at 53 px inside a 141 px bar window (root < 3x row).
            if (root.height >= HostSize.MIN_SIDE_PX &&
                root.height >= 3 * row.height &&
                topInRoot(row, root) > root.height / 3
            ) {
                continue
            }
            choices += buildChoice(node, root)
        }
        val inked = choices.filter { it.ink.widthPx > 0 }
        if (inked.isNotEmpty()) inked else choices
    }.getOrDefault(emptyList())

    fun locate(
        surface: HostSurface,
        root: View,
        excludeRows: Set<View> = emptySet(),
        excludeRoots: List<View> = emptyList()
    ): HostChoice? =
        ranked(root, excludeRows, excludeRoots).firstOrNull()?.copy(surface = surface)

    private fun isExcluded(
        row: View,
        excludeRows: Set<View>,
        excludeRoots: List<View>
    ): Boolean {
        if (excludeRows.isNotEmpty() && excludeRows.any { it === row }) return true
        if (excludeRoots.isEmpty()) return false
        var node: View? = row
        var depth = 0
        while (node != null && depth < WALK_LIMIT) {
            if (excludeRoots.any { it === node }) return true
            node = node.parent as? View
            depth++
        }
        return false
    }

    private fun buildChoice(node: IosV3BatteryNode, root: View): HostChoice {
        val row = node.row
        val ink = inkOf(node)
        val score = scoreOf(node, root, ink)
        val capRow: View?
        val capPx: Int
        if (root.height >= HostSize.MIN_SIDE_PX) {
            capRow = root
            capPx = root.height
        } else if (row.height >= HostSize.MIN_SIDE_PX) {
            capRow = row
            capPx = row.height
        } else {
            capRow = null
            capPx = 0
        }
        return HostChoice(
            surface = HostSurface.HOME,
            node = node,
            ink = ink,
            row = row,
            rowHeightPx = row.height,
            capRow = capRow,
            capPx = capPx,
            score = score,
            evidence = node.evidence + ";ink=" + ink.evidence
        )
    }

    /**
     * Ink rule: the box the battery icon actually draws, measured from the tree.
     *
     * 1. Prefer a measured icon child of the node (an ImageView/ProgressBar, an `*icon*`/`*image*`
     *    view, or a `battery` view that is not text/percentage/container/content), horizontally
     *    starting inside the node. The largest by area wins. That is what the vendor lays out as the
     *    battery glyph (an icon/image child, a battery view, or a progress-bar battery).
     * 2. A glyph that fills >= 4/5 of an axis keeps the node's box on that axis, so the owner's frozen
     *    86 px (an 82 px icon) is preserved.
     * 3. Without an icon child, fall back to removing a visible percentage text, but only when it is
     *    at most 2/3 of the node on that axis (a wider percentage overlays the icon and must not shrink
     *    the ink to a sliver).
     * 4. A 0x0 node stays unknown (`0`).
     */
    private fun inkOf(node: IosV3BatteryNode): BatteryInk {
        val boxWidth = node.view.width
        val boxHeight = node.view.height
        if (boxWidth <= 0 || boxHeight <= 0) {
            return BatteryInk(0, 0, "box:unknown")
        }
        val icon = findBatteryIcon(node.view)
        if (icon != null) {
            val width = if (icon.width >= boxWidth * 4 / 5) boxWidth else icon.width
            val height = if (icon.height >= boxHeight * 4 / 5) boxHeight else icon.height
            return BatteryInk(width, height, "icon:${icon.evidence}:${width}x$height")
        }
        val text = findPercentageText(node.view)
            ?: return BatteryInk(boxWidth, boxHeight, "box:${boxWidth}x$boxHeight")
        var width = boxWidth
        var height = boxHeight
        if (text.width in 1..(boxWidth * 2 / 3)) width = boxWidth - text.width
        val textTop = relativeTop(text, node.view)
        if (textTop >= boxHeight / 2 && text.height in 1..(boxHeight * 2 / 3)) {
            height = boxHeight - text.height
        }
        val changed = width != boxWidth || height != boxHeight
        val prefix = if (changed) "box_minus_percentage:" else "box:"
        return BatteryInk(width, height, prefix + width + "x" + height)
    }

    private data class IconBox(val width: Int, val height: Int, val evidence: String)

    /** The largest measured battery-icon descendant of [node], or `null` when it draws no child glyph. */
    private fun findBatteryIcon(node: View): IconBox? {
        val group = node as? ViewGroup ?: return null
        var best: View? = null
        fun visit(parent: ViewGroup) {
            for (index in 0 until parent.childCount) {
                val child = parent.getChildAt(index) ?: continue
                if (isBatteryIconChild(child, node)) {
                    val current = best
                    if (current == null || area(child) > area(current)) best = child
                }
                if (child is ViewGroup) visit(child)
            }
        }
        visit(group)
        val icon = best ?: return null
        return IconBox(
            icon.width,
            icon.height,
            IosV3NodeNames.typeName(icon) + "#" + IosV3NodeNames.idName(icon)
        )
    }

    private fun isBatteryIconChild(view: View, node: View): Boolean {
        if (view.width <= 0 || view.height <= 0) return false
        if (view is TextView || view is Button) return false
        val name = IosV3NodeNames.typeName(view).lowercase(Locale.ROOT)
        val id = IosV3NodeNames.idName(view).lowercase(Locale.ROOT)
        // A wrapper/text/percentage is never the glyph, even when its id also says `battery_icon_…`
        // (e.g. `battery_icon_container`, `battery_content`, `battery_digit`).
        if (ICON_DENY_TOKENS.any { name.contains(it) || id.contains(it) }) return false
        // Must start inside the node's horizontal span (some vendor glyphs overflow the right edge).
        val left = horizontalOffsetIn(view, node)
        if (left < 0 || left >= node.width) return false
        if (view is ImageView || view is ProgressBar) return true
        if (name.contains("icon") || name.contains("image") ||
            id.contains("icon") || id.contains("image")
        ) {
            return true
        }
        return name.contains("battery") || id.contains("battery")
    }

    private fun area(view: View): Long = view.width.toLong() * view.height.toLong()

    /** Offset of [view]'s left inside [ancestor], summing the parent-relative boxes up to it. */
    private fun horizontalOffsetIn(view: View, ancestor: View): Int {
        var left = 0
        var node: View? = view
        var depth = 0
        while (node != null && node !== ancestor && depth < WALK_LIMIT) {
            left += node.left
            node = node.parent as? View
            depth++
        }
        return left
    }

    private fun findPercentageText(view: View): View? {
        if (view !is ViewGroup) return null
        for (index in 0 until view.childCount) {
            val child = view.getChildAt(index) ?: continue
            if (isVisiblePercentageText(child)) return child
            findPercentageText(child)?.let { return it }
        }
        return null
    }

    private fun isVisiblePercentageText(view: View): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (view.width <= 0 || view.height <= 0) return false
        val name = IosV3NodeNames.typeName(view).lowercase(Locale.ROOT)
        val id = IosV3NodeNames.idName(view).lowercase(Locale.ROOT)
        return name.contains("percentage") || name.contains("percent") ||
            id.contains("percentage") || id.contains("percent")
    }

    /** Offset of [view]'s top inside [ancestor], summing the parent-relative boxes up to it. */
    private fun relativeTop(view: View, ancestor: View): Int {
        var top = 0
        var node: View? = view
        var depth = 0
        while (node != null && node !== ancestor && depth < WALK_LIMIT) {
            top += node.top
            node = node.parent as? View
            depth++
        }
        return top
    }

    private fun scoreOf(node: IosV3BatteryNode, root: View, ink: BatteryInk): Int {
        var score = 0
        if (ink.widthPx > 0 && ink.heightPx > 0) score += 8
        if (effectivelyVisible(node.view, root)) score += 4
        if (root.height > 0 &&
            node.row.height <= root.height &&
            topInRoot(node.row, root) <= root.height / 3
        ) {
            score += 2
        }
        // U4: the battery/icon row (the row that owns the icon strip) is the real status-bar host; the
        // loose duplicate lives in a bare window/row with the same box and the same score. Preferring
        // the row that owns an icon container is shape-only and vendor-free.
        if (rowHasIconContainer(node.row)) score += 5
        if (node.kind == IosV3BatteryKind.COMPOSE || node.kind == IosV3BatteryKind.CLASSIC) {
            score += 1
        }
        return score
    }

    /** True when [row] directly owns one of the icon-strip shapes (not nested). */
    private fun rowHasIconContainer(row: ViewGroup): Boolean {
        for (index in 0 until row.childCount) {
            if (IosV3BatteryFinder.isIconContainer(row.getChildAt(index))) return true
        }
        return false
    }

    /** The vertical offset of [view] inside [root], summing the parent-relative boxes up to it. */
    private fun topInRoot(view: View, root: View): Int {
        var top = 0
        var node: View? = view
        var depth = 0
        while (node != null && depth < WALK_LIMIT) {
            top += node.top
            if (node === root) break
            node = node.parent as? View
            depth++
        }
        return top
    }

    private fun effectivelyVisible(view: View, root: View): Boolean =
        runCatching { IosV3BatteryFinder.effectivelyVisible(view, root) }.getOrDefault(false)

    /** Higher score first, then the smaller row top, then the larger box; `sortedWith` is stable. */
    private val CHOICE_ORDER: Comparator<HostChoice> =
        compareByDescending<HostChoice> { it.score }
            .thenBy { it.row.top }
            .thenByDescending { it.node.view.width.toLong() * it.node.view.height.toLong() }

    /** A `battery*` view with one of these tokens is a text/percentage/wrapper, never the glyph. */
    private val ICON_DENY_TOKENS = listOf(
        "percentage", "percent", "text", "container", "content"
    )

    private const val WALK_LIMIT = 48
}
