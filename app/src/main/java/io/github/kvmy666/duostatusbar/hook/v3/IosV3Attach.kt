package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import java.util.Locale

/**
 * The three shapes a v3 attach can anchor on.
 *
 * `CLASSIC` is a normal battery view, `COMPOSE` is the outer Compose host (never the inner
 * `AndroidComposeView`) and `STRUCTURAL` is the last non-icon child of an icon row when the vendor has no
 * named battery node. The shape is detected from the class/id, never from a brand name.
 */
internal enum class IosV3BatteryKind { CLASSIC, COMPOSE, STRUCTURAL }

/**
 * One visible battery anchor. [row] is the view's actual parent, [evidence] names the rule that found it
 * and [laidOut] records that the view has a non-zero measured size (an unmeasured stub is never returned
 * while a measured sibling exists).
 */
internal data class IosV3BatteryNode(
    val view: View,
    val kind: IosV3BatteryKind,
    val row: ViewGroup,
    val idName: String,
    val evidence: String,
    val laidOut: Boolean
)

/** Closed find result; [None.reason] is a stable proof token (`no_battery_row`, …). */
internal sealed class IosV3FindResult {
    data class Found(val node: IosV3BatteryNode) : IosV3FindResult()
    data class None(val reason: String) : IosV3FindResult()
}

/**
 * The visible-node locator from `.pm/out-r28/attach-points.md` §2/§8/§10 and `.pm/R28-report.md`
 * "What the v3 engine must implement".
 *
 * General rule: return exactly one **visible, laid-out** battery anchor per search. A classic battery
 * view wins; otherwise a visible Compose host (with a `battery` id or sitting in the battery position of
 * an icon row); otherwise the last non-icon child of an icon row. Containers, GONE/INVISIBLE stubs,
 * 0×0 stubs when a measured sibling exists, and the module's own block are never returned. Names are
 * shape tokens with the evidence cited here, never gates on a vendor:
 *
 * - classic: `BatteryMeterView` / `BatteryView` / `BatteryIcon` (attach-points §10), id token `battery`;
 * - Compose: outer `ComposeView`, except the inner `AndroidComposeView` (attach-points §8);
 * - icon rows: `StatusIconContainer` / `IconContainer` / `SignalCluster` (attach-points §2).
 *
 * The u1202 Samsung dump shows exactly why the visible node matters:
 * `.pm/evidence/u1202/duo-report-20261201-110250-1701323795022845091/diagnostics-dump.txt:120` has a
 * classic `BatteryMeterView id=battery 64x53 vis=4` (INVISIBLE) beside the module's own view, while
 * `:458`/`:702` show the visible `69x63`/`64x53` nodes the block must follow.
 */
internal object IosV3BatteryFinder {

    fun find(surface: IosV3Surface, root: View): IosV3FindResult {
        val classic = ArrayList<IosV3BatteryNode>()
        val compose = ArrayList<IosV3BatteryNode>()
        val structural = ArrayList<IosV3BatteryNode>()
        collect(root, root, classic, compose, structural)

        classic.firstOrNull()?.let { return IosV3FindResult.Found(it) }
        compose.firstOrNull()?.let { return IosV3FindResult.Found(it) }
        structural.firstOrNull()?.let { return IosV3FindResult.Found(it) }
        return IosV3FindResult.None(
            if (surface == IosV3Surface.QS) "no_battery_row" else "no_battery_node"
        )
    }

    /** A battery leaf: a battery class/id, and never a `*Container` (R28 risk 1) or a Compose host. */
    internal fun isBatteryView(v: View): Boolean {
        // A Compose host must stay COMPOSE even when its id says `battery`; the id rule never wins here.
        if (isComposeHost(v)) return false
        if (isBatteryContainer(v)) return false
        val name = IosV3NodeNames.typeName(v)
        if (name.contains("Container")) return false
        val classHit = BATTERY_CLASS_TOKENS.any { name.contains(it) }
        val id = IosV3NodeNames.idName(v)
        val idHit = id.contains("battery") && !id.contains("container")
        return classHit || idHit
    }

    /**
     * Positive battery evidence for a STRUCTURAL candidate: an icon row alone is not enough, because its
     * last non-icon child can be the clock/carrier text. A candidate qualifies when it carries a battery
     * class token, a `battery` class/id token that is not a text/clock/carrier shape, a Compose host, or
     * sits beside a battery-shaped sibling the vendor has hidden (the visible sibling then fills the
     * battery position). A plain `TextView`/`Button`/`ImageView` with no battery token is never accepted.
     */
    internal fun structuralBatteryEvidence(candidate: View, row: ViewGroup): Boolean {
        val name = IosV3NodeNames.typeName(candidate)
        val classLower = name.lowercase(Locale.ROOT)
        val idLower = IosV3NodeNames.idName(candidate).lowercase(Locale.ROOT)
        if (BATTERY_CLASS_TOKENS.any { name.contains(it, ignoreCase = true) }) return true
        if (isComposeHost(candidate)) return true
        val deny = STRUCTURAL_DENY_TOKENS.any {
            classLower.contains(it) || idLower.contains(it)
        }
        if (deny) return false
        val batteryToken = classLower.contains("battery") || idLower.contains("battery")
        if (batteryToken) return true
        if (candidate is TextView || candidate is Button || candidate is ImageView) return false
        return hasHiddenBatterySibling(row, candidate)
    }

    private fun hasHiddenBatterySibling(row: ViewGroup, candidate: View): Boolean {
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            if (child === candidate) continue
            if (!isBatteryView(child)) continue
            if (child.visibility != View.VISIBLE ||
                child.width <= 0 || child.height <= 0
            ) {
                return true
            }
        }
        return false
    }

    /** The icon strip, by class shape only (attach-points §2); a battery container is not an icon strip. */
    internal fun isIconContainer(v: View): Boolean {
        if (isBatteryContainer(v)) return false
        val name = IosV3NodeNames.typeName(v)
        return ICON_CONTAINER_TOKENS.any { name.contains(it) }
    }

    /** Visible itself and under visible ancestors; does not consider size (that is [laidOut]). */
    internal fun effectivelyVisible(v: View, root: View): Boolean {
        if (v.visibility != View.VISIBLE) return false
        var node: View? = v
        while (node != null) {
            if (node.visibility != View.VISIBLE) return false
            if (node === root) break
            node = node.parent as? View
        }
        return true
    }

    /**
     * The last visible child of [row] that is neither an icon strip nor a battery/container nor the
     * module's own block. That is the structural battery position for anonymous Compose and vendor rows.
     */
    internal fun lastNonIconChild(row: ViewGroup): View? {
        for (i in row.childCount - 1 downTo 0) {
            val child = row.getChildAt(i)
            if (!effectivelyVisible(child, row)) continue
            if (isIconContainer(child)) continue
            if (isBatteryView(child)) continue
            if (isBatteryContainer(child)) continue
            if (isOwnBlock(child)) continue
            return child
        }
        return null
    }

    private fun collect(
        v: View,
        root: View,
        classic: MutableList<IosV3BatteryNode>,
        compose: MutableList<IosV3BatteryNode>,
        structural: MutableList<IosV3BatteryNode>
    ) {
        val row = v.parent as? ViewGroup
        val visible = effectivelyVisible(v, root)
        val measured = v.width > 0 && v.height > 0

        if (isBatteryView(v) && visible && measured && row != null) {
            classic += IosV3BatteryNode(
                view = v,
                kind = IosV3BatteryKind.CLASSIC,
                row = row,
                idName = IosV3NodeNames.idName(v),
                evidence = "attach_points_10:classic_battery_view",
                laidOut = true
            )
        }

        if (isComposeHost(v) && visible && measured && row != null) {
            val id = IosV3NodeNames.idName(v)
            val idHit = id.contains("battery")
            val positional = hasIconContainerChild(row) && lastNonIconChild(row) === v
            if (idHit || positional) {
                compose += IosV3BatteryNode(
                    view = v,
                    kind = IosV3BatteryKind.COMPOSE,
                    row = row,
                    idName = id,
                    evidence = if (idHit) {
                        "attach_points_8:compose_battery_id"
                    } else {
                        "attach_points_8:visible_compose_position"
                    },
                    laidOut = true
                )
            }
        }

        if (v is ViewGroup && visible && !isBatteryContainer(v) && hasIconContainerChild(v)) {
            val candidate = lastNonIconChild(v)
            if (candidate != null && effectivelyVisible(candidate, root) &&
                candidate.width > 0 && candidate.height > 0 &&
                !isComposeHost(candidate) &&
                structuralBatteryEvidence(candidate, v)
            ) {
                structural += IosV3BatteryNode(
                    view = candidate,
                    kind = IosV3BatteryKind.STRUCTURAL,
                    row = v,
                    idName = IosV3NodeNames.idName(candidate),
                    evidence = "attach_points_2:last_non_icon_child",
                    laidOut = true
                )
            }
        }

        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collect(v.getChildAt(i), root, classic, compose, structural)
        }
    }

    private fun isComposeHost(v: View): Boolean {
        val name = IosV3NodeNames.typeName(v)
        return name.endsWith("ComposeView") && !name.endsWith("AndroidComposeView")
    }

    private fun hasIconContainerChild(row: ViewGroup): Boolean {
        for (i in 0 until row.childCount) {
            if (isIconContainer(row.getChildAt(i))) return true
        }
        return false
    }

    private fun isBatteryContainer(v: View): Boolean {
        val name = IosV3NodeNames.typeName(v)
        val id = IosV3NodeNames.idName(v)
        return (name.contains("Battery") && name.contains("Container")) ||
            (id.contains("battery") && id.contains("container"))
    }

    private fun isOwnBlock(v: View): Boolean {
        val name = IosV3NodeNames.typeName(v)
        return name == "IosBlockView" ||
            name.startsWith("Duo") ||
            name.contains("GuardedRiveView")
    }

    private val BATTERY_CLASS_TOKENS =
        listOf("BatteryMeterView", "BatteryView", "BatteryIcon")
    private val ICON_CONTAINER_TOKENS =
        listOf("StatusIconContainer", "IconContainer", "SignalCluster")
    /** Text/clock/carrier shapes that are never a STRUCTURAL battery unless a battery class token wins. */
    private val STRUCTURAL_DENY_TOKENS =
        listOf("clock", "carrier", "text", "date", "batterytext")
}

/** Stable class/id tokens shared by the finder, the proof and the lifecycle. */
internal object IosV3NodeNames {

    /** Simple class name; an anonymous subclass keeps its outer name so `ComposeView$1` still reads. */
    fun typeName(v: View): String {
        val simple = v.javaClass.simpleName
        if (simple.isNotEmpty()) return simple
        return v.javaClass.name.substringAfterLast('.').substringBefore('$')
    }

    /** Resource entry name, or `-` when the view has no resolvable id (anonymous A17 battery). */
    fun idName(v: View): String {
        val id = v.id
        if (id == View.NO_ID) return "-"
        return runCatching { v.resources.getResourceEntryName(id) }.getOrNull() ?: "-"
    }
}

/** How the block reached its parent. */
internal enum class IosV3AttachRoute { ROW, ANCESTOR, NONE }

/** The closed outcome of one insert/re-append/layout check. */
internal data class IosV3InsertResult(
    val inserted: Boolean,
    val route: IosV3AttachRoute,
    val reason: String,
    val index: Int,
    val constrained: Boolean,
    val parent: ViewGroup?
)

/**
 * The insert primitive from `.pm/out-r28/attach-points.md` §2 and R28 "What the v3 engine must
 * implement": `row = battery.getParent()`, then `addView(block, indexOf(battery)+1)`.
 *
 * Two structural exceptions, each with its own reason token:
 *
 * - `ConstraintLayout` rows do not lay out an unconstrained child, so the params come from
 *   `generateDefaultLayoutParams()` and `endToEnd`/`topToTop`/`bottomToBottom` are set to PARENT (0)
 *   by reflection (with `endToEndOf` as a guarded fallback); there is no compile-time
 *   `androidx.constraintlayout` dependency. Reflection failure is guarded (`constrained=false`) and the
 *   block is still added.
 * - Custom `onLayout` containers that do not measure foreign children (Xiaomi
 *   `MiuiStatusBatteryContainer` shape, R28 risk 1) are detected after a real layout pass by
 *   `block.width<=0 || block.height<=0`; the block moves once to the nearest standard ancestor row with
 *   the battery's width, reason `foreign_unmeasured`. It is never reparented twice.
 */
internal object IosV3Inserter {

    fun insert(row: ViewGroup, battery: View, block: View): IosV3InsertResult {
        val parent = battery.parent as? ViewGroup
            ?: return IosV3InsertResult(false, IosV3AttachRoute.NONE, "no_row", -1, false, null)
        if (block.parent != null) {
            return IosV3InsertResult(false, IosV3AttachRoute.NONE, "block_attached", -1, false, null)
        }
        val (params, constrained) = paramsFor(parent, block)
        val batteryIndex = parent.indexOfChild(battery)
        val target = if (batteryIndex >= 0) batteryIndex + 1 else -1
        val added = runCatching { parent.addView(block, target, params) }.isSuccess
        if (!added) {
            return IosV3InsertResult(false, IosV3AttachRoute.NONE, "add_failed", -1, false, parent)
        }
        return IosV3InsertResult(
            inserted = true,
            route = IosV3AttachRoute.ROW,
            reason = if (batteryIndex >= 0) "attached" else "appended",
            index = parent.indexOfChild(block),
            constrained = constrained,
            parent = parent
        )
    }

    /** Moves the existing block back to `batteryIndex+1`; used for vendor re-show, never a rebuild. */
    fun reappend(row: ViewGroup, battery: View, block: View): IosV3InsertResult {
        val parent = battery.parent as? ViewGroup ?: row
        (block.parent as? ViewGroup)?.removeView(block)
        val (params, constrained) = paramsFor(parent, block)
        val batteryIndex = parent.indexOfChild(battery)
        val target = if (batteryIndex >= 0) batteryIndex + 1 else -1
        val added = runCatching { parent.addView(block, target, params) }.isSuccess
        if (!added) {
            return IosV3InsertResult(false, IosV3AttachRoute.NONE, "reappend_failed", -1, false, parent)
        }
        return IosV3InsertResult(
            inserted = true,
            route = IosV3AttachRoute.ROW,
            reason = "reappended",
            index = parent.indexOfChild(block),
            constrained = constrained,
            parent = parent
        )
    }

    /**
     * One layout check after a real pass. A measured block stays on its row. A standard row that has not
     * measured yet is reported (`unmeasured`) and not moved. Only a custom row falls back to the nearest
     * standard ancestor that is not the root, and the battery's width is kept.
     */
    fun verifyAfterLayout(block: View, row: ViewGroup, battery: View): IosV3InsertResult {
        val currentParent = block.parent as? ViewGroup
        if (currentParent != row) {
            // Already moved by an earlier check: never reparent twice.
            return IosV3InsertResult(
                inserted = currentParent != null,
                route = if (currentParent == null) IosV3AttachRoute.NONE else IosV3AttachRoute.ANCESTOR,
                reason = "already_reparented",
                index = currentParent?.indexOfChild(block) ?: -1,
                constrained = false,
                parent = currentParent
            )
        }
        val index = row.indexOfChild(block)
        if (block.width > 0 && block.height > 0) {
            return IosV3InsertResult(true, IosV3AttachRoute.ROW, "measured", index, false, row)
        }
        if (isStandardRow(row)) {
            return IosV3InsertResult(false, IosV3AttachRoute.ROW, "unmeasured", index, false, row)
        }
        val ancestor = nearestStandardAncestor(row)
            ?: return IosV3InsertResult(
                false, IosV3AttachRoute.NONE, "foreign_unmeasured_no_ancestor", index, false, row
            )
        row.removeView(block)
        if (battery.width > 0) {
            val params = block.layoutParams ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            params.width = battery.width
            block.layoutParams = params
        }
        val added = runCatching { ancestor.addView(block) }.isSuccess
        if (!added) {
            return IosV3InsertResult(false, IosV3AttachRoute.NONE, "ancestor_add_failed", -1, false, ancestor)
        }
        return IosV3InsertResult(
            inserted = true,
            route = IosV3AttachRoute.ANCESTOR,
            reason = "foreign_unmeasured",
            index = ancestor.indexOfChild(block),
            constrained = false,
            parent = ancestor
        )
    }

    /**
     * Rows whose own `onLayout` measures every child (attach-points §2). A real layout subclass is
     * standard by type, so `EndSideContentLayout`-style rows are not mistaken for foreign containers.
     */
    internal fun isStandardRow(row: ViewGroup): Boolean {
        if (row is LinearLayout || row is FrameLayout ||
            row is RelativeLayout || row is GridLayout
        ) {
            return true
        }
        val name = IosV3NodeNames.typeName(row)
        return STANDARD_ROW_SUFFIXES.any { name.endsWith(it) }
    }

    private fun paramsFor(
        parent: ViewGroup,
        block: View
    ): Pair<ViewGroup.LayoutParams, Boolean> {
        if (IosV3NodeNames.typeName(parent).endsWith("ConstraintLayout")) {
            val constrained = constraintParams(parent)
            if (constrained != null) return constrained to true
        }
        val existing = block.layoutParams ?: ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return existing to false
    }

    private fun constraintParams(parent: ViewGroup): ViewGroup.LayoutParams? = runCatching {
        val method = declaredMethod(parent.javaClass, "generateDefaultLayoutParams")
            ?: declaredMethod(ViewGroup::class.java, "generateDefaultLayoutParams")
            ?: return null
        method.isAccessible = true
        val params = method.invoke(parent) as? ViewGroup.LayoutParams ?: return null
        val type = params.javaClass
        // Real androidx field is `endToEnd`; `endToEndOf` was never a field, but keep it as a guarded
        // fallback so a vendor fork is still handled. Either path stays reflection-only.
        setIntField(type, params, "endToEnd", "endToEndOf")
        setIntField(type, params, "topToTop")
        setIntField(type, params, "bottomToBottom")
        params
    }.getOrNull()

    private fun setIntField(type: Class<*>, params: ViewGroup.LayoutParams, vararg names: String) {
        for (name in names) {
            val field = runCatching { type.getField(name) }.getOrNull() ?: continue
            field.setInt(params, PARENT)
            return
        }
        throw NoSuchFieldException(names.first())
    }

    private fun declaredMethod(type: Class<*>, name: String): java.lang.reflect.Method? =
        runCatching { type.getDeclaredMethod(name) }.getOrNull()

    private fun nearestStandardAncestor(row: ViewGroup): ViewGroup? {
        var parent = row.parent
        while (parent is ViewGroup) {
            // A top-level standard row is still a valid row; test it before the root guard.
            if (isStandardRow(parent)) return parent
            // Stop before the root: the block moves to a row, not to the window.
            if (parent.parent !is View) return null
            parent = parent.parent
        }
        return null
    }

    private const val PARENT = 0
    private val STANDARD_ROW_SUFFIXES =
        listOf("FrameLayout", "LinearLayout", "RelativeLayout", "GridLayout")
}
