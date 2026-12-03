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
import io.github.kvmy666.duostatusbar.L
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
 * The u1202 Samsung dump shows exactly why the visible node matters:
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
 * The measured structural shapes of the shade/QS header family, and the only place these tokens live.
 *
 * These are the shapes read off the R31b dumps, not brand gates: a different UI that exposes the same
 * ancestor shape follows the same rule, and nothing here checks a vendor name.
 *
 * Evidence (phone-r31b dumps):
 * - shade copy: class `OplusQSSimpleHeader`; ancestor ids `simple_qs_footer`, `simple_qs_container` and
 *   the `simple_qs` id prefix (`open1-dump.txt:11327,11345`, `open2-dump.txt:10486,10504`).
 * - QS root: class `OplusQSRootView`; ancestor ids `panel_view_pager`, `qs_container_area_layout` and
 *   `qs_status_bar_container_layout` (`open1-dump.txt:10448-10456`, `open2-dump.txt:13392`).
 * - split: id `split_shade_status_bar` (`open1-dump.txt:11470`, `open2-dump.txt:10629`).
 *
 * The QS container ids (`quick_qs_status_icons`, `quick_settings_container`) are the QS instances the
 * same dumps show; they are shape evidence for a QS container, not a brand gate.
 */
internal object IosV3HeaderShape {

    const val SHADE_COPY_CLASS = "OplusQSSimpleHeader"
    const val SHADE_COPY_ID_PREFIX = "simple_qs"
    val SHADE_COPY_IDS = setOf("simple_qs_footer", "simple_qs_container")

    const val QS_ROOT_CLASS = "OplusQSRootView"
    const val PANEL_VIEW_PAGER_ID = "panel_view_pager"
    const val QS_CONTAINER_AREA_ID = "qs_container_area_layout"
    const val QS_STATUS_BAR_CONTAINER_ID = "qs_status_bar_container_layout"
    val QS_ROOT_IDS = setOf(PANEL_VIEW_PAGER_ID, QS_CONTAINER_AREA_ID, QS_STATUS_BAR_CONTAINER_ID)

    const val SPLIT_SHADE_ID = "split_shade_status_bar"

    /**
     * The measured OOS16 shade header frame: the live simple-QS copy sits under
     * `qs_frame > OplusQSSimpleHeader#simple_qs_footer` (`phone-r31d/dump.txt:11432-11433`). A
     * simple-QS header outside this frame (the older `phone-v3c` tree, where it hangs directly under
     * `notification_panel`) is not the live shade row.
     */
    const val SHADE_FRAME_ID = "qs_frame"

    const val QUICK_QS_STATUS_ICONS_ID = "quick_qs_status_icons"
    val QS_CONTAINER_IDS = setOf(QUICK_QS_STATUS_ICONS_ID, "quick_settings_container")

    /** A shade-copy id: the two measured entries or the wider `simple_qs` prefix. */
    fun isShadeCopyId(id: String): Boolean =
        id in SHADE_COPY_IDS || id.startsWith(SHADE_COPY_ID_PREFIX)

    /** A QS root-path id, without the wider QS container instances. */
    fun isQsRootId(id: String): Boolean = id in QS_ROOT_IDS
}

/**
 * R30 fix 4: shade vs QS header identity by structure, never by the generic "shared" guess.
 *
 * OOS16 has a distinct shade header (`OplusQSSimpleHeader`) with its own `batteryRemainingIcon`
 * (sysui-dump.txt:28633/28747) and a QS header inside `quick_qs_status_icons` (:36172/:36292). AOSP17
 * has one `split_shade_status_bar` header with `shade_header_system_icons` and an anonymous Compose
 * battery (last_dump.txt:142-148,211-263,272-330). The shade root is therefore the captured header when
 * it holds a battery outside the QS containers, otherwise the header subtree around the shade battery.
 * A window-wide root is refused while a distinct header child exists.
 *
 * R31c fix 3 (corrected): on OOS16 shade and QS are **two different rows/instances**. open1-dump.txt
 * shows the shade copy under `OplusQSSimpleHeader#simple_qs_footer` (`:11327`) with its own
 * `quick_qs_status_icons` (`:11345`) and `batteryRemainingIcon` (`:11456`), while the QS copy lives under
 * `panel_view_pager > OplusQSRootView > qs_container_area_layout > qs_status_bar_container_layout`
 * (`:10448-10456`). open2-dump.txt (QS open) shows the simple header `I` (`:10486`) and its quick QS alpha
 * 0.0 (`:10504,:10615`). So the shared rule applies only to the **same instance** the QS surface
 * resolves; the simple-QS copy is a separate shade row.
 */
internal object IosV3HeaderLocator {

    /**
     * R31 fix 2: the row decides (brainstorm Q13). The keyguard strip the hook stored is
     * `system_icons`; climb until a real keyguard-header token is found. On the owner phone that is
     * `KeyguardStatusBarView#keyguard_header` (`sysui-dump.txt:22175`), never the strip itself
     * (`m.txt:10673`). The stored `keyguardRoot` used by Duo V2 is deliberately not changed.
     *
     * R31 review R1: an undeterminable row is `null`, never the strip. A null window (or a window
     * that does not contain the strip) may still resolve through the strip's own chain, but only a
     * header token decides; with no token the surface is refused and the stock row stays whole.
     */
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

    /**
     * R31 fix 2/3 / review fix 3, corrected by R31c item 3 and R31e item 1: the shade row. [preferred]
     * (the captured shade header) is used only when it holds a battery outside QS and is not the
     * keyguard row; otherwise the window is searched for a distinct shade battery.
     *
     * R31c fix 3: the shared rule is a real **same-instance** row only. If [preferred] is exactly the
     * instance [IosV3QuickQsLocator.find] resolves for the QS surface, that one row is shared. A
     * captured header on the simple-QS path keeps its own `quick_qs_status_icons`
     * (`phone-r31b/open1-dump.txt:11327,11345`).
     *
     * R31e fix 1: do not require the simple-QS copy to be shown. The collapsed OOS16 shade header is
     * INVISIBLE at birth (`phone-r31d/dump.txt:11433`) yet its own row and battery are laid out, so the
     * row is attached while hidden. The window-wide hidden fallback is limited to the measured shade
     * frame (`qs_frame`, `:11432`) and is skipped while the QS surface is the shown one (QS open keeps
     * its own single row). The QS root is never used as a shade fallback.
     */
    fun shadeRoot(
        preferred: View?,
        window: View?,
        excludeKeyguard: View? = null,
        quickQsId: Int = 0
    ): ViewGroup? {
        val preferredGroup = preferred as? ViewGroup
        val root = window ?: preferred ?: return null
        // A real shared row: the captured header is the very instance the QS surface resolves.
        val qs = IosV3QuickQsLocator.find(root, quickQsId)
        if (preferredGroup != null && preferredGroup === qs) return preferredGroup

        // The captured header is the simple-QS shade copy (open1-dump.txt:11327): return its own
        // quick QS row, never the QS root under panel_view_pager/OplusQSRootView (:10448-10456).
        if (preferredGroup != null && preferredGroup !== window &&
            !sameOrInside(preferredGroup, excludeKeyguard) &&
            IosV3QuickQsLocator.isShadeCopy(preferredGroup) &&
            findBattery(preferredGroup) != null
        ) {
            val own = IosV3QuickQsLocator.find(preferredGroup, quickQsId, excludeKeyguard)
            // R31e fix 1: the captured simple-QS header is the shade row even while INVISIBLE/alpha 0
            // (collapsed birth). The search is scoped to the captured copy, so it can never return the
            // QS-root instance from another subtree.
            if (own != null) return own
            return preferredGroup
        }

        // A captured header with its own battery that is neither the simple-QS copy nor part of the QS
        // root is the AOSP split-shade row; it still wins.
        if (preferredGroup != null && preferredGroup !== window &&
            !sameOrInside(preferredGroup, excludeKeyguard) &&
            !IosV3QuickQsLocator.isQsPath(preferredGroup) &&
            containsBatteryOutsideQs(preferredGroup, excludeKeyguard)
        ) {
            return preferredGroup
        }

        // The shown simple-QS copy in the window is the shade's own row when the shade is open.
        IosV3QuickQsLocator.findShownShadeCopy(root, quickQsId, excludeKeyguard)?.let { return it }

        // R31e fix 1: collapsed birth. The hidden simple-QS copy is the shade row, but only under the
        // measured shade frame and only while QS is not the shown surface. This attaches the row while
        // the header is INVISIBLE (`phone-r31d/dump.txt:11433`) and keeps QS-open at its own block.
        val qsShown = qs != null && IosV3QuickQsLocator.isShown(qs)
        if (!qsShown) {
            val hiddenCopy = IosV3QuickQsLocator.findShadeCopy(root, quickQsId, excludeKeyguard)
            if (hiddenCopy != null && IosV3QuickQsLocator.isUnderShadeFrame(hiddenCopy)) {
                return hiddenCopy
            }
        }

        // A distinct shade battery outside QS (AOSP split_shade_status_bar) is the last structural row.
        val battery = findBatteryOutsideQs(root, excludeKeyguard)
        if (battery != null) {
            // A captured "header" that is really the whole window must not be returned as-is; climb to
            // the highest ancestor below the window that does not also contain a QS container.
            return headerFor(battery, root, excludeKeyguard)
        }
        return null
    }

    fun hasBatteryShape(root: View): Boolean = findBattery(root) != null

    private fun containsBatteryOutsideQs(root: View, exclude: View?): Boolean =
        findBatteryOutsideQs(root, exclude) != null

    private fun findBatteryOutsideQs(root: View, exclude: View?): View? {
        if (exclude != null && sameOrInside(root, exclude)) return null
        if (isQuickQsContainer(root)) return null
        val row = root.parent as? ViewGroup
        if (row != null && IosV3BatteryFinder.isBatteryShape(root, row)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) ?: continue
                if (isQuickQsContainer(child)) continue
                if (exclude != null && sameOrInside(child, exclude)) continue
                findBatteryOutsideQs(child, exclude)?.let { return it }
            }
        }
        return null
    }

    private fun findBattery(root: View): View? {
        val row = root.parent as? ViewGroup
        if (row != null && IosV3BatteryFinder.isBatteryShape(root, row)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findBattery(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun headerFor(battery: View, window: View, exclude: View?): ViewGroup? {
        var candidate: View = battery
        var parent = battery.parent as? ViewGroup
        while (parent != null && parent !== window) {
            if (parent === exclude || containsQuickQs(parent)) break
            // Never climb above the keyguard row into a shared container that also holds the shade.
            if (isKeyguardHeader(parent)) break
            candidate = parent
            parent = parent.parent as? ViewGroup
        }
        return candidate as? ViewGroup
    }

    private fun containsQuickQs(root: View): Boolean {
        if (isQuickQsContainer(root)) return true
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                if (containsQuickQs(root.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun isQuickQsContainer(v: View): Boolean {
        val id = IosV3NodeNames.idName(v)
        if (id in IosV3HeaderShape.QS_CONTAINER_IDS) return true
        val name = IosV3NodeNames.typeName(v)
        return name.contains(IosV3HeaderShape.QS_ROOT_CLASS)
    }

    private fun isKeyguardHeader(v: View): Boolean {
        val name = IosV3NodeNames.typeName(v)
        if (name.contains("KeyguardStatusBarView")) return true
        return IosV3NodeNames.idName(v).contains("keyguard_header")
    }

    /** [view] is [ancestor] itself or a descendant of it. */
    private fun sameOrInside(view: View?, ancestor: View?): Boolean {
        if (view == null || ancestor == null) return false
        var node: View? = view
        while (node != null) {
            if (node === ancestor) return true
            node = node.parent as? View
        }
        return false
    }
}

/**
 * R31 fix 2: locate the real QS cluster by structural evidence, never by brand. An OOS16 tree holds
 * several `quick_qs_status_icons` instances (`sysui-dump.txt:22316` in the real header, `:13935` in
 * the simple copy, `:14067` in the split shade). The real one is inside `OplusQuickStatusBarHeader`
 * under `qs_status_bar_container_layout`/`qs_container_area_layout` (`:22310-22316`); the copies are
 * inside `OplusQSSimpleHeader#simple_qs_footer` (`:13923`) or GONE in `split_shade_status_bar`
 * (`:14065`). Scores are shape evidence, and area is only the tie-break.
 */
internal object IosV3QuickQsLocator {

    fun find(root: View, quickQsId: Int, exclude: View? = null): ViewGroup? {
        val candidates = ArrayList<ViewGroup>(4)
        collect(root, quickQsId, exclude, candidates)
        if (candidates.isEmpty()) return null
        return candidates.maxWithOrNull(compareBy<ViewGroup>({ score(it) }, { area(it) }))
    }

    /**
     * R31c fix 3: the shade copy is the `quick_qs_status_icons` under the simple-QS header. Structural
     * tokens only, taken from the measured dumps: class `OplusQSSimpleHeader` and ids starting
     * `simple_qs` (`simple_qs_footer`, `simple_qs_container`; open1-dump.txt:11327,11340).
     */
    internal fun isShadeCopy(view: View): Boolean = chainMatches(view) { name, id ->
        name.contains(IosV3HeaderShape.SHADE_COPY_CLASS) || IosV3HeaderShape.isShadeCopyId(id)
    }

    /**
     * R31c fix 3: the QS root path from the same dumps: `panel_view_pager > OplusQSRootView >
     * qs_container_area_layout > qs_status_bar_container_layout` (open1-dump.txt:10448-10456).
     */
    internal fun isQsPath(view: View): Boolean = chainMatches(view) { name, id ->
        name.contains(IosV3HeaderShape.QS_ROOT_CLASS) || IosV3HeaderShape.isQsRootId(id)
    }

    /**
     * R31c fix 3: the shade surface may take the simple copy only while it is actually shown. open2
     * (QS open) has the simple header `I` (`:10486`) and its quick QS alpha 0.0 (`:10504`), so this is
     * false then and the shade surface stays stock.
     */
    internal fun isShown(view: View): Boolean {
        var node: View? = view
        var depth = 0
        while (node != null && depth < CHAIN_LIMIT) {
            if (node.visibility != View.VISIBLE || node.alpha <= 0f) return false
            node = node.parent as? View
            depth++
        }
        return true
    }

    /** The shown simple-QS copy under [root], or null while QS is open and that copy is hidden. */
    fun findShownShadeCopy(root: View, quickQsId: Int, exclude: View? = null): ViewGroup? {
        val candidates = ArrayList<ViewGroup>(4)
        collect(root, quickQsId, exclude, candidates)
        return candidates
            .filter { isShadeCopy(it) && isShown(it) }
            .maxWithOrNull(compareBy<ViewGroup>({ score(it) }, { area(it) }))
    }

    /**
     * R31e fix 1: the live simple-QS row by ancestry, even while its header is INVISIBLE/alpha 0.
     * The collapsed OOS16 shade header is not shown at birth (`phone-r31d/dump.txt:11433` is `I` while
     * its `quick_qs_status_icons` and battery are laid out), so the shade surface must be able to
     * resolve it hidden. Contrast [findShownShadeCopy], which keeps the shown-only rule.
     */
    fun findShadeCopy(root: View, quickQsId: Int, exclude: View? = null): ViewGroup? {
        val candidates = ArrayList<ViewGroup>(4)
        collect(root, quickQsId, exclude, candidates)
        return candidates
            .filter { isShadeCopy(it) }
            .maxWithOrNull(compareBy<ViewGroup>({ score(it) }, { area(it) }))
    }

    /** True when [view] sits under the measured shade frame (`qs_frame`), not another container. */
    internal fun isUnderShadeFrame(view: View): Boolean =
        chainMatches(view) { _, id -> id == IosV3HeaderShape.SHADE_FRAME_ID }

    private inline fun chainMatches(view: View, match: (String, String) -> Boolean): Boolean {
        var node: View? = view
        var depth = 0
        while (node != null && depth < CHAIN_LIMIT) {
            if (match(IosV3NodeNames.typeName(node), IosV3NodeNames.idName(node))) return true
            node = node.parent as? View
            depth++
        }
        return false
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
            IosV3NodeNames.idName(view) == IosV3HeaderShape.QUICK_QS_STATUS_ICONS_ID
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
        var hasQsArea = false
        var hasHeaderContainer = false
        var hasSimple = false
        var hasFake = false
        var node: View? = view.parent as? View
        while (node != null) {
            val name = IosV3NodeNames.typeName(node)
            val id = IosV3NodeNames.idName(node)
            if (name.contains("QuickStatusBarHeader")) hasQsHeader = true
            if (id == IosV3HeaderShape.QS_CONTAINER_AREA_ID ||
                id == IosV3HeaderShape.QS_STATUS_BAR_CONTAINER_ID
            ) {
                hasQsArea = true
            }
            if (id == "header_container") hasHeaderContainer = true
            if (IosV3HeaderShape.isShadeCopyId(id) ||
                name.contains(IosV3HeaderShape.SHADE_COPY_CLASS) ||
                id == IosV3HeaderShape.SPLIT_SHADE_ID
            ) {
                hasSimple = true
            }
            if (name.contains("Fake")) hasFake = true
            node = node.parent as? View
        }
        var score = 0
        if (hasQsHeader) score += 8
        if (hasQsArea) score += 4
        if (hasHeaderContainer) score += 2
        if (hasSimple) score -= 8
        if (hasFake) score -= 4
        return score
    }
}

/** Stable `Class#id` identity used by the header/proof lines. */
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
        val (params, constrained) = paramsFor(parent, block, battery)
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
        val (params, constrained) = paramsFor(parent, block, battery)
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
        block: View,
        battery: View
    ): Pair<ViewGroup.LayoutParams, Boolean> {
        if (IosV3NodeNames.typeName(parent).endsWith("ConstraintLayout")) {
            // R30 fix 4.3: copy the battery's own LayoutParams (constraints + margins) so the block
            // sits in the battery's place instead of an unconstrained PARENT fallback.
            val copied = copyBatteryParams(parent, battery)
            if (copied != null && hasConstraintFields(copied)) {
                copyBlockSize(block, copied)
                pinInsideParent(copied, block)
                return copied to true
            }
            val fallback = constraintParams(parent)
            L.i("v3 constraints=parent_fallback parent=${IosV3Identity.of(parent)}")
            if (fallback != null) {
                copyBlockSize(block, fallback)
                pinInsideParent(fallback, block)
                return fallback to true
            }
        }
        val existing = block.layoutParams ?: ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return existing to false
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
                    method.invoke(parent, batteryParams) as? ViewGroup.LayoutParams
                }.getOrNull()
            }
            type = type.superclass
        }
        return null
    }

    /** The block keeps the size the engine measured; only the placement fields are copied. */
    private fun copyBlockSize(block: View, target: ViewGroup.LayoutParams) {
        val own = block.layoutParams
        if (own != null) {
            target.width = own.width
            target.height = own.height
        }
    }

    /**
     * R31e fix 2: pin the block to the row's parent bounds so the ConstraintLayout counts it in the
     * row's own measured size. The copied battery anchors are degenerate on OOS (the held battery is
     * laid out at the row edge / 0x0), which let the block hang outside the row (`-220..10`) and the
     * row collapse to 9 px (`phone-r31d/dump.txt:10562`). The block's measured width/height stay as the
     * engine set them.
     *
     * The copied battery margins/bias are cleared as well: a margin would make the wrapped row
     * `block.width + margins` wide, and a copied bias would offset a fixed-size block inside the row.
     * The battery and row params are never mutated. The field names are the androidx constraint names,
     * reached by reflection; a miss logs once and leaves the copied params untouched so the block is
     * still added (fail silent).
     */
    private fun pinInsideParent(params: ViewGroup.LayoutParams, block: View) {
        val type = params.javaClass
        val legacyAnchors = arrayOf("leftToLeft", "leftToRight", "rightToLeft", "rightToRight")
        val marginFields = arrayOf("leftMargin", "rightMargin", "topMargin", "bottomMargin")
        val biasFields = arrayOf("horizontalBias", "verticalBias")
        // Resolve the start anchor: the androidx `startToStart`, a vendor `startToStartOf`, or the
        // legacy `leftToLeft` field. If none can be set the copied params cannot be pinned; leave them
        // untouched (guarded, fail silent).
        val start = sequenceOf(PARENT_ANCHORS.first(), "startToStartOf", "leftToLeft")
            .mapNotNull { runCatching { type.getField(it) }.getOrNull() }
            .firstOrNull()
        if (start == null || !runCatching { start.setInt(params, PARENT) }.isSuccess) {
            L.w(
                "v3 constraints=reflection_unavailable params=${type.name} " +
                    "block=${IosV3Identity.of(block)}"
            )
            return
        }
        for (name in PARENT_ANCHORS.drop(1)) {
            val field = runCatching { type.getField(name) }.getOrNull() ?: continue
            runCatching { field.setInt(params, PARENT) }
        }
        for (name in CONFLICT_ANCHORS) {
            val field = runCatching { type.getField(name) }.getOrNull() ?: continue
            runCatching { field.setInt(params, UNSET) }
        }
        // The legacy left/right anchors can override the resolved start/end on some forks; clear them
        // unless the legacy field is the one that carries the start anchor.
        for (name in legacyAnchors) {
            if (name == start.name) continue
            val field = runCatching { type.getField(name) }.getOrNull() ?: continue
            runCatching { field.setInt(params, UNSET) }
        }
        // Copied battery margins would make the wrapped row `block.width + margins` wide; zero them so
        // the row equals the block. Only the copied params are touched.
        for (name in marginFields) {
            val field = runCatching { type.getField(name) }.getOrNull() ?: continue
            runCatching { field.setInt(params, 0) }
        }
        // A copied battery bias would offset a fixed-size block; center it inside the wrapped row.
        for (name in biasFields) {
            val field = runCatching { type.getField(name) }.getOrNull() ?: continue
            runCatching { field.setFloat(params, 0.5f) }
        }
    }

    private fun hasConstraintFields(params: ViewGroup.LayoutParams): Boolean {
        val type = params.javaClass
        return runCatching { type.getField("endToEnd") }.isSuccess ||
            runCatching { type.getField("endToEndOf") }.isSuccess ||
            runCatching { type.getField("topToTop") }.isSuccess ||
            runCatching { type.getField("bottomToBottom") }.isSuccess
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
    private const val UNSET = -1
    private val PARENT_ANCHORS =
        arrayOf("startToStart", "endToEnd", "topToTop", "bottomToBottom")
    private val CONFLICT_ANCHORS = arrayOf(
        "startToEnd", "endToStart", "topToBottom", "bottomToTop",
        "baselineToBaseline", "circleConstraint"
    )
    private val STANDARD_ROW_SUFFIXES =
        listOf("FrameLayout", "LinearLayout", "RelativeLayout", "GridLayout")
}
