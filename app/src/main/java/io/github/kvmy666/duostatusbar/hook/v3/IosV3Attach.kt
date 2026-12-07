package io.github.kvmy666.duostatusbar.hook.v3

import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
        // R38 item 1: one battery locator. DuoRuntime uses the same rows(); a measured row is a battery
        // even when the node or its end-side ancestor is hidden (Samsung 17 / vivo field trees). A
        // visible discovered row wins. The visible-only collect below stays the fallback for a tree
        // with no visible row, and only then the hidden row itself is returned.
        val rows = runCatching { IosV3RowDiscovery.rows(root) }.getOrNull().orEmpty()
        rows.firstOrNull { effectivelyVisible(it.view, root) }?.let {
            return IosV3FindResult.Found(it)
        }
        val classic = ArrayList<IosV3BatteryNode>()
        val compose = ArrayList<IosV3BatteryNode>()
        val structural = ArrayList<IosV3BatteryNode>()
        collect(root, root, classic, compose, structural)

        classic.firstOrNull()?.let { return IosV3FindResult.Found(it) }
        compose.firstOrNull()?.let { return IosV3FindResult.Found(it) }
        structural.firstOrNull()?.let { return IosV3FindResult.Found(it) }
        // R38 item 1: no visible anchor anywhere, but row discovery measured the battery's own row;
        // return the discovered node (a hidden-chain battery) instead of refusing the surface.
        rows.firstOrNull()?.let { return IosV3FindResult.Found(it) }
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

    /** R38 item 3: an anonymous Compose host in the battery position of an icon row. */
    internal fun isBatteryPositionCompose(view: View, row: ViewGroup): Boolean {
        if (!isComposeHost(view)) return false
        if (!hasIconContainerChild(row)) return false
        return lastNonIconChild(row) === view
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

    /**
     * `Class.getSimpleName` was 22-35% of the v3 shade-window walk: the same handful of view classes
     * is named once per node on every walk. A Class key never retains a view.
     */
    private val typeNames = ConcurrentHashMap<Class<*>, String>()

    /**
     * Entry names are stable per [Resources] id. The Resources key is weak so a config/resource
     * remount (or a detached window's context) is dropped instead of pinning a stale tree.
     */
    private val idNames: MutableMap<Resources, MutableMap<Int, String>> =
        Collections.synchronizedMap(WeakHashMap<Resources, MutableMap<Int, String>>())

    private val classNameScans = AtomicInteger()
    private val resourceNameScans = AtomicInteger()

    /** Simple class name; an anonymous subclass keeps its outer name so `ComposeView$1` still reads. */
    fun typeName(v: View): String = typeNames.computeIfAbsent(v.javaClass) { type ->
        classNameScans.incrementAndGet()
        val simple = type.simpleName
        if (simple.isNotEmpty()) simple else type.name.substringAfterLast('.').substringBefore('$')
    }

    /** Resource entry name, or `-` when the view has no resolvable id (anonymous A17 battery). */
    fun idName(v: View): String {
        val id = v.id
        if (id == View.NO_ID) return "-"
        val resources = try {
            v.resources
        } catch (_: Throwable) {
            return "-"
        }
        val names = synchronized(idNames) {
            idNames.getOrPut(resources) { HashMap() }
        }
        return synchronized(names) {
            names[id] ?: resolveEntryName(resources, id).also { names[id] = it }
        }
    }

    private fun resolveEntryName(resources: Resources, id: Int): String {
        resourceNameScans.incrementAndGet()
        return try {
            resources.getResourceEntryName(id)
        } catch (_: Throwable) {
            "-"
        }
    }

    /** Test seam: clears both name caches and resets the lookup counters. */
    internal fun resetNameCachesForTest() {
        typeNames.clear()
        synchronized(idNames) { idNames.clear() }
        classNameScans.set(0)
        resourceNameScans.set(0)
    }

    /** Test seam: how many class simple-name lookups have run. */
    internal fun classNameScanCountForTest(): Int = classNameScans.get()

    /** Test seam: how many `getResourceEntryName` lookups have run. */
    internal fun resourceNameScanCountForTest(): Int = resourceNameScans.get()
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
