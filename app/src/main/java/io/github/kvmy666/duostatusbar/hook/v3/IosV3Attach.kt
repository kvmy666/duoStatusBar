package io.github.kvmy666.duostatusbar.hook.v3

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.lang.ref.WeakReference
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
 * The u1202 device dump shows exactly why the visible node matters:
 * `.pm/evidence/u1202/duo-report-20261201-110250-1701323795022845091/diagnostics-dump.txt:120` has a
 * classic `BatteryMeterView id=battery 64x53 vis=4` (INVISIBLE) beside the module's own view, while
 * `:458`/`:702` show the visible `69x63`/`64x53` nodes the block must follow.
 */
internal object IosV3BatteryFinder {

    /**
     * R30 fix 4.2: describe an already adopted anchor by shape alone. The vendor (or our own hold) makes
     * the node GONE/INVISIBLE/0x0, so the visible-only [find] cannot see it; the cached anchor is still
     * the node the block replaced and must keep being used. [laidOut] is false: nothing is claimed about
     * its current measurement.
     */
    fun nodeFor(anchor: View, surface: IosV3Surface): IosV3BatteryNode? {
        val row = anchor.parent as? ViewGroup ?: return null
        if (isOwnBlock(anchor) || isBatteryContainer(anchor)) return null
        val kind = when {
            isBatteryView(anchor) -> IosV3BatteryKind.CLASSIC
            isComposeHost(anchor) -> IosV3BatteryKind.COMPOSE
            isBatteryShape(anchor, row) -> IosV3BatteryKind.STRUCTURAL
            else -> return null
        }
        return IosV3BatteryNode(
            view = anchor,
            kind = kind,
            row = row,
            idName = IosV3NodeNames.idName(anchor),
            evidence = "anchor_cache",
            laidOut = false
        )
    }

    /** True when [anchor] is a shape this finder would have accepted when it was visible. */
    fun isAdoptedAnchor(anchor: View, row: ViewGroup): Boolean =
        !isOwnBlock(anchor) && !isBatteryContainer(anchor) && isBatteryShape(anchor, row)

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

    internal fun isComposeHost(v: View): Boolean {
        val name = IosV3NodeNames.typeName(v)
        return name.endsWith("ComposeView") && !name.endsWith("AndroidComposeView")
    }

    private fun hasIconContainerChild(row: ViewGroup): Boolean {
        for (i in 0 until row.childCount) {
            if (isIconContainer(row.getChildAt(i))) return true
        }
        return false
    }

    /**
     * Shape-only battery evidence for a cached anchor. Unlike [find] this ignores visibility and size:
     * a cached node is ours even after it is GONE/0x0. An anonymous Compose host counts when it sits in
     * the battery position of an icon row (AOSP 17 `shade_header_system_icons`).
     */
    internal fun isBatteryShape(v: View, row: ViewGroup): Boolean {
        if (isIconContainer(v) || isBatteryContainer(v) || isOwnBlock(v)) return false
        if (isBatteryView(v)) return true
        val id = IosV3NodeNames.idName(v)
        if (id.contains("battery") && !id.contains("container")) return true
        if (structuralBatteryEvidence(v, row)) return true
        if (isComposeHost(v)) {
            if (!hasIconContainerChild(row)) return false
            for (i in row.childCount - 1 downTo 0) {
                val child = row.getChildAt(i)
                if (isIconContainer(child) || isBatteryView(child) || isBatteryContainer(child)) continue
                return child === v
            }
        }
        return false
    }

    internal fun isBatteryContainer(v: View): Boolean {
        val name = IosV3NodeNames.typeName(v)
        val id = IosV3NodeNames.idName(v)
        return (name.contains("Battery") && name.contains("Container")) ||
            (id.contains("battery") && id.contains("container"))
    }

    internal fun isOwnBlock(v: View): Boolean {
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

/**
 * The generic keyguard row resolver. The keyguard strip the hook stores is usually the icon strip
 * itself (`system_icons`), so the engine must attach into the header row above it. Only a structural
 * keyguard-header token decides; an undeterminable row is `null`, never the strip. A null window (or a
 * window that does not contain the strip) may still resolve through the strip's own chain.
 *
 * Evidence: the owner phone stores `system_icons` and the real row is
 * `KeyguardStatusBarView#keyguard_header` above it.
 */
internal object IosV3HeaderLocator {

    fun keyguardHeader(strip: View, window: View?): ViewGroup? {
        if (strip === window) return null
        var node: View? = strip
        var depth = 0
        while (node != null && depth < HEADER_WALK_LIMIT) {
            if (isKeyguardHeader(node)) return node as? ViewGroup
            if (node === window) break
            node = node.parent as? View
            depth++
        }
        return null
    }

    /** A bounded walk; a deeper tree is undeterminable rather than guessed. */
    private const val HEADER_WALK_LIMIT = 24

    private fun isKeyguardHeader(v: View): Boolean {
        val name = IosV3NodeNames.typeName(v)
        if (name.contains("KeyguardStatusBarView")) return true
        return IosV3NodeNames.idName(v).contains("keyguard_header")
    }
}

/**
 * Generic QS row locator, kept for diagnostics and reports. It finds a live view carrying the QS
 * status-icon id (or, with no id, the conventional entry name) and uses structural scores and area as
 * tie-breaks. No vendor name is checked; shapes only.
 */
internal object IosV3QuickQsLocator {

    fun find(root: View, quickQsId: Int, exclude: View? = null): ViewGroup? {
        val candidates = ArrayList<ViewGroup>(4)
        collect(root, quickQsId, exclude, candidates)
        if (candidates.isEmpty()) return null
        return candidates.maxWithOrNull(compareBy<ViewGroup>({ score(it) }, { area(it) }))
    }

    /** A bounded `Class#id>Class#id…` chain to the root, for dedupe and the header log line. */
    fun identity(view: View?): String {
        if (view == null) return "-"
        val parts = ArrayList<String>(12)
        var node: View? = view
        var depth = 0
        while (node != null && depth < 12) {
            parts += IosV3NodeNames.typeName(node) + "#" + IosV3NodeNames.idName(node)
            node = node.parent as? View
            depth++
        }
        return parts.joinToString(">").take(180)
    }

    private const val CHAIN_LIMIT = 24

    private fun collect(
        view: View,
        quickQsId: Int,
        exclude: View?,
        out: MutableList<ViewGroup>
    ) {
        if (exclude != null && view === exclude) return
        if (isQuickQs(view, quickQsId) && isLive(view) && view is ViewGroup) out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collect(view.getChildAt(i), quickQsId, exclude, out)
            }
        }
    }

    private fun isQuickQs(view: View, quickQsId: Int): Boolean =
        if (quickQsId != 0) {
            view.id == quickQsId
        } else {
            IosV3NodeNames.idName(view) == "quick_qs_status_icons"
        }

    /** Attached and laid out; alpha 0 is allowed so the block is created at the header's birth. */
    private fun isLive(view: View): Boolean {
        if (view.width <= 0 && view.height <= 0) return false
        var node: View? = view
        while (node != null) {
            if (node.isAttachedToWindow) return true
            node = node.parent as? View
        }
        return false
    }

    private fun area(view: View): Int = view.width * view.height

    private fun score(view: ViewGroup): Int {
        var hasQsHeader = false
        var hasHeaderContainer = false
        var hasFake = false
        var node: View? = view.parent as? View
        while (node != null) {
            val name = IosV3NodeNames.typeName(node)
            val id = IosV3NodeNames.idName(node)
            if (name.contains("QuickStatusBarHeader")) hasQsHeader = true
            if (id == "header_container") hasHeaderContainer = true
            if (name.contains("Fake")) hasFake = true
            node = node.parent as? View
        }
        var score = 0
        if (hasQsHeader) score += 8
        if (hasHeaderContainer) score += 2
        if (hasFake) score -= 4
        return score
    }
}

internal object IosV3Identity {

    fun of(view: View?): String {
        if (view == null) return "-"
        return IosV3NodeNames.typeName(view) + "#" + IosV3NodeNames.idName(view)
    }

    /** The nearest battery container below [root], or `-` when the row is already the header. */
    fun containerOf(node: IosV3BatteryNode, root: View?): String {
        var current: View? = node.row
        while (current != null && current !== root) {
            val name = IosV3NodeNames.typeName(current)
            val id = IosV3NodeNames.idName(current)
            if (name.contains("Container", ignoreCase = true) ||
                id.contains("container", ignoreCase = true)
            ) {
                return of(current)
            }
            current = current.parent as? View
        }
        return if (node.row !== root) of(node.row) else "-"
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
 * - `ConstraintLayout` rows do not lay out an unconstrained child, so the params are copied from the
 *   battery and then pinned to the parent (`startToStart`/`endToEnd`/`topToTop`/`bottomToBottom` = PARENT,
 *   conflicting anchors cleared to -1) by reflection; there is no compile-time
 *   `androidx.constraintlayout` dependency. A reflection miss is guarded (`constrained=true`) and the
 *   block is still added. This keeps the block inside the row so the row's wrap_content includes it
 *   (R31e fix 2).
 * - Custom `onLayout` containers that do not measure foreign children (a foreign-child battery
 *   container shape, R28 risk 1) are detected after a real layout pass by
 *   `block.width<=0 || block.height<=0`; the block moves once to the nearest standard ancestor row with
 *   the battery's width, reason `foreign_unmeasured`. It is never reparented twice.
 */
internal object IosV3Inserter {

    /** One guarded miss: a fork without the expected constraint field must not flood the log. */
    private val constraintFailOnce = LogOnce()

    /** One line when no known end-aligned layout can be built for a parent. */
    private val genericFallbackOnce = LogOnce()

    fun insert(row: ViewGroup, battery: View, block: View): IosV3InsertResult {
        val parent = insertionParent(row, battery)
            ?: return IosV3InsertResult(false, IosV3AttachRoute.NONE, "no_row", -1, false, null)
        if (block.parent != null) {
            return IosV3InsertResult(false, IosV3AttachRoute.NONE, "block_attached", -1, false, null)
        }
        val (params, constrained) = paramsFor(parent, row, block, battery)
        val target = insertionIndex(parent, battery)
        val added = runCatching { parent.addView(block, target, params) }.isSuccess
        if (!added) {
            return IosV3InsertResult(false, IosV3AttachRoute.NONE, "add_failed", -1, false, parent)
        }
        return IosV3InsertResult(
            inserted = true,
            route = IosV3AttachRoute.ROW,
            reason = if (battery.parent === parent) "attached" else "attached_header",
            index = parent.indexOfChild(block),
            constrained = constrained,
            parent = parent
        )
    }

    /** Moves the existing block back to `batteryIndex+1`; used for vendor re-show, never a rebuild. */
    fun reappend(row: ViewGroup, battery: View, block: View): IosV3InsertResult {
        val parent = insertionParent(row, battery) ?: row
        (block.parent as? ViewGroup)?.removeView(block)
        val (params, constrained) = paramsFor(parent, row, block, battery)
        val target = insertionIndex(parent, battery)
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
     * R31f fix 3: a battery wrapped in a battery container (a vendor `*BatteryContainer`) must be
     * inserted into the resolved header row, not into the container's foreign layout. The row argument
     * is the discovered header; only a container parent is redirected, so a normal row keeps its own
     * parent. The header must still be an ancestor of the container.
     */
    private fun insertionParent(row: ViewGroup, battery: View): ViewGroup? {
        val parent = battery.parent as? ViewGroup ?: return null
        if (parent === row || !IosV3BatteryFinder.isBatteryContainer(parent)) return parent
        var node: View? = parent
        while (node != null) {
            if (node === row) return row
            node = node.parent as? View
        }
        return parent
    }

    /** After the battery, or after the direct child of [parent] that wraps it (a battery container). */
    private fun insertionIndex(parent: ViewGroup, battery: View): Int {
        val direct = parent.indexOfChild(battery)
        if (direct >= 0) return direct + 1
        var node: View? = battery
        while (node != null) {
            val holder = node.parent as? ViewGroup ?: return -1
            if (holder === parent) {
                val index = parent.indexOfChild(node)
                return if (index >= 0) index + 1 else -1
            }
            node = holder
        }
        return -1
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
        // R31 fix 1: the foreign-row fallback removes and re-adds the block. Called from a layout
        // callback that mutation is unsafe, so run the same check one main-loop turn later and only
        // while the block still belongs to the same row (a replaced/moved block is never touched).
        if (IosV3LayoutPass.inPass()) {
            val blockRef = WeakReference(block)
            val rowRef = WeakReference(row)
            val batteryRef = WeakReference(battery)
            IosV3LayoutPass.run(
                "verify_after_layout",
                "verify_layout:${System.identityHashCode(block)}"
            ) {
                val target = blockRef.get() ?: return@run
                val parent = rowRef.get() ?: return@run
                val anchor = batteryRef.get() ?: return@run
                if (target.parent !== parent || anchor.parent !== parent) return@run
                verifyAfterLayout(target, parent, anchor)
            }
            return IosV3InsertResult(
                false,
                IosV3AttachRoute.ROW,
                "deferred_in_layout",
                index,
                false,
                row
            )
        }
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
        row: ViewGroup,
        block: View,
        battery: View
    ): Pair<ViewGroup.LayoutParams, Boolean> {
        // R31f fix 1: always try the battery's own params first. Checking the constraint fields rather
        // than the parent's name covers MotionLayout (extends ConstraintLayout) and vendor
        // ConstraintLayout subclasses without a compile-time dependency.
        val copied = copyBatteryParams(parent, battery)
        if (copied != null && hasConstraintFields(copied)) {
            copyBlockSize(block, copied)
            pinInsideParent(copied, block, plannedEndMargin(parent, row, battery))
            return copied to true
        }
        val width = blockWidth(block)
        val height = blockHeight(block)
        val endMargin = plannedEndMargin(parent, row, battery)
        val params = when (parent) {
            is FrameLayout -> FrameLayout.LayoutParams(
                width,
                height,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                rightMargin = endMargin
            }
            is RelativeLayout -> RelativeLayout.LayoutParams(width, height).apply {
                addRule(RelativeLayout.ALIGN_PARENT_END, RelativeLayout.TRUE)
                addRule(RelativeLayout.CENTER_VERTICAL, RelativeLayout.TRUE)
                rightMargin = endMargin
            }
            is LinearLayout -> LinearLayout.LayoutParams(width, height).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                rightMargin = endMargin
            }
            else -> genericEndParams(block, endMargin)
        }
        return params to false
    }

    /**
     * R31f fix 1: the end margin the block needs so its end edge lands on the stock battery end.
     *
     * A normal end-aligned layout (`FrameLayout`/`RelativeLayout`/`ConstraintLayout`/`MotionLayout`)
     * already applies the row's end padding itself, so the measured stock distance is reduced by the
     * padding before it becomes the block's margin. A horizontal `LinearLayout` is different: the
     * engine moves the block to the end by [IosV3RowEndAlignment], and that manual translation does not
     * apply the row's end padding, so it consumes the full measured distance
     * (`row.width - battery.right`), captured before the hold makes the battery 0x0. A full-width row
     * (battery not actually at the end because the LinearLayout ignores child Gravity.END) falls back
     * to `paddingEnd + batteryMargin`, which is the intended end spacing.
     */
    private fun plannedEndMargin(parent: ViewGroup, row: ViewGroup, battery: View): Int {
        val batteryMargin = batteryEndMargin(battery)
        // The measured row geometry only describes where the block goes when the block is a child of
        // that same row; a redirected parent keeps the battery's own margin.
        if (parent !== row) return batteryMargin
        val stockMargin = measuredEndMargin(row, battery)
        if (row is LinearLayout && row.orientation == LinearLayout.HORIZONTAL) {
            val intended = row.paddingEnd + batteryMargin
            return stockMargin?.takeIf { it <= intended + END_MARGIN_SLACK } ?: intended
        }
        return stockMargin?.let { (it - row.paddingEnd).coerceAtLeast(0) } ?: batteryMargin
    }

    /**
     * The battery's distance to the row's end (`row.width - battery.right`), or null when the row or
     * battery is not measured yet. This is the measured stock end, so it is only read before the hold
     * turns the battery 0x0.
     */
    private fun measuredEndMargin(row: ViewGroup, battery: View): Int? {
        if (row.width <= 0 || battery.right <= 0 || battery.right > row.width) return null
        return row.width - battery.right
    }

    /** The fixed block size the engine measured; the layout params hold it before the first measure. */
    private fun blockWidth(block: View): Int =
        if (block.width > 0) {
            block.width
        } else {
            block.layoutParams?.width?.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
        }

    private fun blockHeight(block: View): Int =
        if (block.height > 0) {
            block.height
        } else {
            block.layoutParams?.height?.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
        }

    /**
     * R31f fix 1: an unknown parent still gets an end margin on the block's own params, so the block
     * ends at the row end minus the stock margin. The miss is recorded once, never per attach.
     */
    private fun genericEndParams(block: View, endMargin: Int): ViewGroup.LayoutParams {
        genericFallbackOnce.once("generic_end_fallback") {
            L.w("v3 constraints=generic_end_fallback block=${IosV3Identity.of(block)}")
        }
        val existing = block.layoutParams
        val params = if (existing is ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams(existing)
        } else {
            ViewGroup.MarginLayoutParams(
                existing?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                existing?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        params.rightMargin = endMargin
        return params
    }

    /**
     * `ViewGroup.generateLayoutParams` is protected, so the vendor copy is reached by reflection on the
     * concrete parent class (and its superclasses). This is the androidx-supported copy that carries the
     * battery's constraint fields and margins into the block.
     */
    private fun copyBatteryParams(parent: ViewGroup, battery: View): ViewGroup.LayoutParams? {
        val batteryParams = battery.layoutParams ?: return null
        var type: Class<*>? = parent.javaClass
        while (type != null) {
            val method = runCatching {
                type.getDeclaredMethod("generateLayoutParams", ViewGroup.LayoutParams::class.java)
            }.getOrNull()
            if (method != null) {
                return runCatching {
                    method.isAccessible = true
                    val generated = method.invoke(parent, batteryParams) as? ViewGroup.LayoutParams
                    if (generated === batteryParams) {
                        // R31f fix 1: a vendor parent may return the battery's own params object. Pinning
                        // that object would mutate the held battery, so make a defensive copy (or fall
                        // through to the non-constraint params when the class cannot be copied).
                        defensiveCopy(batteryParams)
                    } else {
                        generated
                    }
                }.getOrNull()
            }
            type = type.superclass
        }
        return null
    }

    /** A copy through the params class's `(ViewGroup.LayoutParams)` constructor, or null. */
    private fun defensiveCopy(params: ViewGroup.LayoutParams): ViewGroup.LayoutParams? =
        runCatching {
            params.javaClass
                .getConstructor(ViewGroup.LayoutParams::class.java)
                .newInstance(params) as ViewGroup.LayoutParams
        }.getOrNull()

    /** The block keeps the size the engine measured; only the placement fields are copied. */
    private fun copyBlockSize(block: View, target: ViewGroup.LayoutParams) {
        val own = block.layoutParams
        if (own != null) {
            target.width = own.width
            target.height = own.height
        }
    }

    /**
     * R31f: pin the fixed-width block to the row's END edge, never to the held battery's zero-width
     * anchor. The owner phone 126 put the block 58 px past the stock cluster because the copied battery
     * bias was centered on a 0x0 battery (`992..1204` vs a stock end of `1146`). The stock rule is:
     * the block ends where the stock battery ended, i.e. the row end minus the battery's own end
     * margin.
     *
     * So the block gets `endToEnd = PARENT` with `horizontalBias = 1f`, every start/conflicting anchor
     * is cleared (a copied `startToStart` would center it again), and only the resolved end margin is
     * copied (`rightMargin`/`endMargin`). Top/bottom stay `PARENT` with `verticalBias = 0.5f`, and the
     * block keeps the size the engine measured. The battery and row params are never mutated. The
     * fields are the androidx constraint names reached by reflection; a miss logs once and leaves the
     * copied params untouched so the block is still added (fail silent).
     */
    private fun pinInsideParent(
        params: ViewGroup.LayoutParams,
        block: View,
        endMargin: Int
    ) {
        val type = params.javaClass
        // Resolve the end anchor: androidx `endToEnd`, a vendor `endToEndOf`, or the legacy
        // `rightToRight`. If none can be set the copied params cannot be pinned; leave them untouched.
        val end = END_ANCHORS
            .mapNotNull { runCatching { type.getField(it) }.getOrNull() }
            .firstOrNull()
        if (end == null || !runCatching { end.setInt(params, PARENT) }.isSuccess) {
            constraintFailOnce.once("pin:${type.name}") {
                L.w(
                    "v3 constraints=reflection_unavailable params=${type.name} " +
                        "block=${IosV3Identity.of(block)}"
                )
            }
            return
        }
        setFloatField(type, params, "horizontalBias", 1f)
        for (name in START_ANCHORS) setIntFieldIfPresent(type, params, name, UNSET)
        for (name in CONFLICT_ANCHORS) setIntFieldIfPresent(type, params, name, UNSET)
        // Vertical centering is still correct: both edges of the parent, bias 0.5.
        for (name in VERTICAL_ANCHORS) setIntFieldIfPresent(type, params, name, PARENT)
        setFloatField(type, params, "verticalBias", 0.5f)
        // The block end = row end - endMargin = the stock battery end. Only the resolved end margin is
        // copied; start/top/bottom margins are cleared so they cannot widen or offset the wrapped row.
        setIntFieldIfPresent(type, params, "rightMargin", endMargin)
        setIntFieldIfPresent(type, params, "endMargin", endMargin)
        setIntFieldIfPresent(type, params, "leftMargin", 0)
        setIntFieldIfPresent(type, params, "startMargin", 0)
        setIntFieldIfPresent(type, params, "topMargin", 0)
        setIntFieldIfPresent(type, params, "bottomMargin", 0)
    }

    /**
     * The battery's stock end margin: the relative `endMargin`/`marginEnd` when defined, else the
     * absolute `rightMargin` (LTR). A negative relative sentinel means "undefined", never a margin.
     */
    private fun batteryEndMargin(battery: View): Int {
        val lp = battery.layoutParams as? ViewGroup.MarginLayoutParams ?: return 0
        val type = lp.javaClass
        for (name in END_MARGIN_FIELDS) {
            val field = runCatching { type.getField(name) }.getOrNull() ?: continue
            val value = runCatching { field.getInt(lp) }.getOrDefault(-1)
            if (value >= 0) return value
        }
        val getter = runCatching { type.getMethod("getMarginEnd") }.getOrNull()
        if (getter != null) {
            val value = runCatching { getter.invoke(lp) as Int }.getOrDefault(-1)
            if (value >= 0) return value
        }
        return runCatching { lp.rightMargin }.getOrDefault(0).coerceAtLeast(0)
    }

    private fun setIntFieldIfPresent(
        type: Class<*>,
        params: ViewGroup.LayoutParams,
        name: String,
        value: Int
    ) {
        val field = runCatching { type.getField(name) }.getOrNull() ?: return
        runCatching { field.setInt(params, value) }
    }

    private fun setFloatField(
        type: Class<*>,
        params: ViewGroup.LayoutParams,
        name: String,
        value: Float
    ) {
        val field = runCatching { type.getField(name) }.getOrNull() ?: return
        runCatching { field.setFloat(params, value) }
    }

    private fun hasConstraintFields(params: ViewGroup.LayoutParams): Boolean {
        val type = params.javaClass
        return runCatching { type.getField("endToEnd") }.isSuccess ||
            runCatching { type.getField("endToEndOf") }.isSuccess ||
            runCatching { type.getField("topToTop") }.isSuccess ||
            runCatching { type.getField("bottomToBottom") }.isSuccess
    }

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
    private const val UNSET = -1
    /** A measured stock end may exceed padding + margin by at most this many px. */
    private const val END_MARGIN_SLACK = 2
    private val END_ANCHORS = arrayOf("endToEnd", "endToEndOf", "rightToRight")
    private val START_ANCHORS = arrayOf(
        "startToStart", "startToStartOf", "startToEnd",
        "leftToLeft", "leftToRight", "rightToLeft"
    )
    private val VERTICAL_ANCHORS = arrayOf("topToTop", "bottomToBottom")
    private val END_MARGIN_FIELDS = arrayOf("marginEnd", "endMargin", "rightMargin")
    private val CONFLICT_ANCHORS = arrayOf(
        "startToEnd", "endToStart", "topToBottom", "bottomToTop",
        "baselineToBaseline", "circleConstraint"
    )
    private val STANDARD_ROW_SUFFIXES =
        listOf("FrameLayout", "LinearLayout", "RelativeLayout", "GridLayout")
}

/**
 * R31f fix 2: a horizontal [LinearLayout] ignores a child's horizontal `Gravity.END`, so a full-width
 * row can leave the block at its left edge. After layout, the block is translated so its visual end is
 * the row end minus the copied end margin. Only `block.translationX` is written: the placement applier
 * owns `row.translationX` (the user X slider), so the two never fight. ConstraintLayout/MotionLayout/
 * FrameLayout/RelativeLayout already end-pin and are left untouched.
 */
internal object IosV3RowEndAlignment {

    /** Applies the end translation and returns it, or null when this row is not a horizontal LinearLayout. */
    fun apply(row: ViewGroup, block: View): Float? {
        if (row !is LinearLayout || row.orientation != LinearLayout.HORIZONTAL) return null
        if (block.parent !== row || block.width <= 0 || row.width <= 0) return null
        val endMargin = blockEndMargin(block)
        val translation = (row.width - endMargin - block.left - block.width)
            .coerceAtLeast(0)
            .toFloat()
        if (block.translationX != translation) block.translationX = translation
        return translation
    }

    /** The block's copied end margin, relative first and absolute `rightMargin` as the fallback. */
    fun blockEndMargin(block: View): Int {
        val lp = block.layoutParams as? ViewGroup.MarginLayoutParams ?: return 0
        val relative = lp.marginEnd
        if (relative >= 0) return relative
        return lp.rightMargin.coerceAtLeast(0)
    }
}
