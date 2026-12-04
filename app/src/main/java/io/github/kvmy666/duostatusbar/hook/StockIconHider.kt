package io.github.kvmy666.duostatusbar.hook

import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import java.lang.ref.WeakReference

/**
 * One hidden stock slot as the hider observed it.
 *
 * [surface] is the route that owns the hider (`home`, `keyguard`, `shade`, `qs`); [slot] is the stable
 * stock key ([StockIconKey.baseKey]); [mode] is `gone` or `invisible`. [reasserts] counts vendor
 * re-shows this hider had to undo, and [culprit] names the last re-shown view as `Class#idOrHash`.
 */
internal data class HideSlotFact(
    val surface: String,
    val slot: String,
    val mode: String,
    val applied: Boolean,
    val reasserts: Int,
    val culprit: String,
    val atMs: Long
)

/**
 * Hides the stock status-bar views and puts them back exactly as they were (FR-08/21).
 *
 * Hiding is not destruction: a hidden view stays in the tree, it simply draws nothing and occupies
 * nothing (GONE **and** 0×0, never an overlay). Its original state is remembered first, so switching
 * the module off restores the stock bar without a restart.
 *
 * Two modes share this class:
 *  - [hideAllExcept] is the legacy "hide all other icons" switch and still hides every child.
 *  - [hideReplaced] is the per-icon path: the icons Duo replaces (battery/Wi-Fi/cellular) plus the
 *    exact keys the user selected. A battery is always hidden with [hideKeepLayout], because the
 *    overlay is positioned from its frame; a key that matches no view is a no-op, never a hide-all.
 */
internal class StockIconHider(
    private val keepKeys: Set<String> = emptySet(),
    private val surface: String = ""
) {

    private val hiddenOriginals = ArrayList<HiddenState>()
    private val logOnce = LogOnce()

    /**
     * R27: the live hide ledger, keyed by the live view (a view belongs to one hider and one surface),
     * so a vendor re-show is detected against the visibility this hider last wrote. In-memory only;
     * recording never logs and never throws.
     */
    private val ledger = LinkedHashMap<View, LedgerEntry>()

    private class LedgerEntry(
        val surface: String,
        val slot: String,
        var mode: String,
        var applied: Boolean,
        var reasserts: Int,
        var culprit: String,
        var atMs: Long
    )

    /** Every container the last full passes covered, with the child count seen, for [needsReapply]. */
    private val appliedContainers = java.util.IdentityHashMap<ViewGroup, Int>()

    /**
     * The exact views a pass hid, per container. A keyguard/unlock re-inflates the strip with new view
     * objects but the same child count; without this the remembered hidden views (now detached, still
     * GONE) would make [needsReapply] say false and the re-added stock icons would stay visible.
     */
    private val appliedViews = HashMap<ViewGroup, MutableList<WeakReference<View>>>()

    /**
     * Hides every child of [container] except [keep], remembering each one's original state.
     *
     * [keepLayout] is hidden with [hideKeepLayout] instead (INVISIBLE, layout untouched). The overlay path
     * uses it for the battery: the element is drawn outside this container and positioned from the
     * battery, so the battery must keep a real position to measure against - and that position has to
     * survive a rotation, which a GONE 0x0 view cannot.
     */
    fun hideAllExcept(
        container: ViewGroup,
        keep: View?,
        keepLayout: View? = null,
        alsoKeep: Collection<View> = emptyList()
    ) {
        val counts = HashMap<String, Int>()
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child === keep || alsoKeep.any { it === child }) continue
            if (keepDualSim(child, counts)) continue
            // The Compose icon cluster is a unit: keep its layout (INVISIBLE) instead of GONE, so it
            // does not collapse the bar it shares. A generic container keeps the old hide path.
            if (child === keepLayout || StockIconKey.kindOf(child) == StockIconKind.COMPOSE) {
                hideKeepLayout(child)
            } else {
                hide(child)
            }
        }
        noteApplied(container)
        logOnce.once("hide") {
            L.i("stock status-bar views removed (GONE + 0x0), not overlaid - FR-08")
        }
    }

    /**
     * FR-08b/A4: hides only the views Duo replaces — the battery, and the Wi-Fi/cellular icons — plus
     * the icons named by [selected] (the stable keys from [StockIconKey]).
     *
     * Walked recursively because the icons live inside the `statusIcons` container, not as direct
     * children of the strip; a container is never hidden itself, only the replaced/selected icons
     * inside it. A view whose slot, id and class cannot be read is left alone, so an unmeasured ROM
     * keeps the user's other icons rather than losing them. A key in [selected] that matches no view
     * is ignored: only the named views are hidden.
     *
     * A battery is always hidden with [hideKeepLayout] (INVISIBLE, layout kept) even when the caller
     * passed no [keepLayout], because its frame is the overlay anchor (A0 audit). Never GONE.
     */
    fun hideReplaced(
        container: ViewGroup,
        keep: View?,
        keepLayout: View? = null,
        alsoKeep: Collection<View> = emptyList(),
        selected: Set<String> = emptySet(),
        composeAnchor: View? = null,
        /**
         * Kinds the live renderer actually draws on this surface but does not own permanently. Today
         * that is [StockIconKind.AIRPLANE] on Rive only: an owned icon is hidden like any replaced one,
         * while an unowned one is kept so Canvas/fallback never leaves a blank indicator.
         */
        owned: Set<StockIconKind> = emptySet()
    ) {
        walk(container, keep, keepLayout, alsoKeep, selected, composeAnchor, owned, HashMap())
        noteApplied(container)
        logOnce.once("hide-replaced") {
            L.i("only the replaced battery/Wi-Fi/cellular and selected status views hidden; " +
                "other icons kept - FR-08b")
        }
    }

    /**
     * Hides [view] but keeps it laid out: `INVISIBLE`, not `GONE`/0x0. The stock view stops drawing but
     * keeps its real position, which the overlay path needs as its anchor. Remembered like any other hide,
     * so switching off restores it exactly.
     */
    fun hideKeepLayout(view: View) {
        // R36 P0: register the battery before the INVISIBLE write so the probe sees the transition.
        if (DuoProbe.enabled && StockIconKey.kindOf(view) == StockIconKind.BATTERY) {
            DuoProbe.registerBattery(surface, view)
        }
        if (view.visibility == View.INVISIBLE) return
        // A tracked view that is visible again was re-shown by the vendor: this hide is a re-assert.
        val reasserted = wasReshown(view)
        rememberOriginal(view)
        view.visibility = View.INVISIBLE
        markApplied(view, View.INVISIBLE)
        recordHide(view, "invisible", reasserted)
    }

    /**
     * R3 A6 (plain Duo): true when a full hide pass is still needed.
     *
     * A layout tick on the shade fires per frame; walking the whole tree each time was the measured
     * cost. The ROM only re-shows its icons by re-inflating/re-adding them (container or child count
     * changes) or by making a remembered hidden view visible again; when neither happened the previous
     * hide is still in force. The settle pass always runs the full walk, so nothing is left hidden or
     * shown late.
     */
    fun needsReapply(container: ViewGroup): Boolean {
        val childCount = appliedContainers[container] ?: return true
        if (container.childCount != childCount) return true
        if (hiddenOriginals.any { it.appliedVisibility != it.view.visibility }) return true
        val refs = appliedViews[container] ?: return true
        return refs.any { ref ->
            val view = ref.get()
            view == null || !isWithin(view, container)
        }
    }

    /** Remembers that a full pass just ran for [container], with the views it left hidden. */
    private fun noteApplied(container: ViewGroup) {
        appliedContainers[container] = container.childCount
        // An earlier inflation of this container leaves the views it hid detached: they can never be
        // restored or seen again. Prune only those; a hidden view can be outside this container and
        // still valid for the same hider (the QS battery sits beside `statusIcons` in the outer
        // cluster), so attachment decides while `isWithin` stays the only tree check.
        hiddenOriginals.removeAll { !it.view.isAttachedToWindow && !isWithin(it.view, container) }
        pruneLedger()
        val refs = ArrayList<WeakReference<View>>()
        for (state in hiddenOriginals) {
            if (isWithin(state.view, container)) refs.add(WeakReference(state.view))
        }
        appliedViews[container] = refs
    }

    /** True when [view] is still in [container]'s tree (a re-inflated strip detaches the old views). */
    private fun isWithin(view: View, container: ViewGroup): Boolean {
        var parent: View? = view
        while (parent != null) {
            if (parent === container) return true
            parent = parent.parent as? View
        }
        return false
    }

    /**
     * Records that a pass covered [container] even when it hid icons in a nested strip (the QS
     * cluster's `statusIcons`); the caller only needs [needsReapply] to stay false when nothing
     * re-appeared.
     */
    fun notePass(container: ViewGroup) {
        noteApplied(container)
    }

    /** True when [view] is one of the icons Duo replaces; see [hideReplaced]. */
    fun isReplaced(view: View): Boolean = StockIconKey.kindOf(view).replaced

    /** Hides one view (and its descendants) and remembers what it looked like. */
    fun hide(view: View) {
        // Read the re-show fact before this write, or the write itself hides it.
        val reasserted = wasReshown(view)
        val lp = view.layoutParams
        val alreadyHidden = view.visibility == View.GONE && lp != null && lp.width == 0 && lp.height == 0
        // Re-applying layoutParams on every layout pass is what turns "hide again" into a feedback loop:
        // setting them requests another layout, which fires the listener that calls back in here. Once a
        // view is already gone, touching nothing ends the loop (measured: render was being called at
        // frame rate, thousands of times a second).
        if (!alreadyHidden) {
            rememberOriginal(view)
            view.visibility = View.GONE
            lp?.let {
                it.width = 0
                it.height = 0
                view.layoutParams = it
            }
        }
        markApplied(view, View.GONE)
        recordHide(view, "gone", reasserted)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) hide(view.getChildAt(i))
        }
    }

    /** Puts every hidden view back as it was. Used when the element is switched off or torn down. */
    fun restore() {
        for (state in hiddenOriginals) {
            try {
                state.view.visibility = state.visibility
                state.view.layoutParams?.let { lp ->
                    lp.width = state.width
                    lp.height = state.height
                    state.view.layoutParams = lp
                }
            } catch (t: Throwable) {
                L.w("restore ${state.view.javaClass.simpleName}: " +
                    "${t.javaClass.simpleName}: ${t.message}")
            }
        }
        hiddenOriginals.clear()
        appliedContainers.clear()
        appliedViews.clear()
        synchronized(ledger) { ledger.clear() }
    }

    /**
     * One depth-first pass. Occurrence counting is shared with [StockIconKey.inventory], so the key
     * `id:mobile_combo#2` means the same SIM in the settings list and in this hide pass.
     */
    private fun walk(
        parent: View,
        keep: View?,
        keepLayout: View?,
        alsoKeep: Collection<View>,
        selected: Set<String>,
        composeAnchor: View?,
        owned: Set<StockIconKind>,
        counts: MutableMap<String, Int>
    ) {
        if (parent !is ViewGroup) return
        val probeOn = DuoProbe.enabled
        for (i in 0 until parent.childCount) {
            if (probeOn) DuoProbe.addWalked(1)
            val child = parent.getChildAt(i)
            // The host resolved this generic Compose view as the icon cluster, so hide it whole even
            // though its class is ignored by the token pass; it keeps its layout like the battery.
            if (child === composeAnchor) {
                hideKeepLayout(child)
                continue
            }
            if (child === keep || alsoKeep.any { it === child }) continue
            if (StockIconKey.isIgnored(child)) continue
            val kind = StockIconKey.kindOf(child)
            if (kind == StockIconKind.IGNORED) {
                // A container (or an unreadable wrapper): walk into it, never hide it.
                walk(child, keep, keepLayout, alsoKeep, selected, composeAnchor, owned, counts)
                continue
            }
            val base = StockIconKey.baseKey(child)
            val occurrence = (counts[base] ?: 0) + 1
            counts[base] = occurrence
            val key = StockIconKey.key(base, occurrence)
            if (isKeptDualSim(base, key, child)) continue
            if (kind !in owned && !kind.replaced && key !in selected) continue
            if (kind == StockIconKind.BATTERY || kind == StockIconKind.COMPOSE || child === keepLayout) {
                hideKeepLayout(child)
            } else {
                // An owned AIRPLANE takes this path: GONE + 0x0, like the other icons Duo draws.
                hide(child)
            }
        }
    }

    /**
     * R12: counts [view] like a normal pass and keeps it when its base or full key is in [keepKeys].
     * Used by [hideAllExcept], which does not otherwise number occurrences.
     */
    private fun keepDualSim(view: View, counts: MutableMap<String, Int>): Boolean {
        if (keepKeys.isEmpty()) return false
        val base = StockIconKey.baseKey(view)
        val occurrence = (counts[base] ?: 0) + 1
        counts[base] = occurrence
        val key = StockIconKey.key(base, occurrence)
        return isKeptDualSim(base, key, view)
    }

    /**
     * True when the view names a kept dual-SIM composite; logs once per key, never per pass.
     *
     * R12: the composite is matched by its resource id as well as [base]/[key], because a Motorola
     * `ModernStatusBarMobileView` exposes `getSlot()`/`getSlotTag()` and so has `slot:mobile` as its
     * base key while the stored keep key is `id:mobile_combo_dual`.
     */
    private fun isKeptDualSim(base: String, key: String, view: View): Boolean {
        if (keepKeys.isEmpty()) return false
        val idKey = StockIconKey.idKey(view)
        val matchedById = idKey != null && idKey in keepKeys
        if (!matchedById && base !in keepKeys && key !in keepKeys) return false
        val logKey = if (matchedById) idKey!! else key
        logOnce.once("dual-sim:$logKey") {
            L.i("dual-SIM composite kept: ${view.javaClass.simpleName} $logKey (both SIM rows live)")
        }
        return true
    }

    private fun rememberOriginal(view: View) {
        if (hiddenOriginals.any { it.view === view }) return
        val lp = view.layoutParams
        hiddenOriginals.add(HiddenState(view, view.visibility, lp?.width ?: 0, lp?.height ?: 0))
    }

    /** The visibility the last hide pass left [view] in, so a re-show is detectable without a walk. */
    private fun markApplied(view: View, visibility: Int) {
        hiddenOriginals.firstOrNull { it.view === view }?.appliedVisibility = visibility
    }

    /**
     * True when this hider already hid [view] and its visibility no longer matches that write. A
     * first-ever hide has no tracked state, so it is never counted as a re-assert.
     */
    private fun wasReshown(view: View): Boolean {
        val state = hiddenOriginals.firstOrNull { it.view === view } ?: return false
        return state.appliedVisibility != view.visibility
    }

    /**
     * R27: records the hide write, guarded so diagnostics can never change the hide/restore outcome.
     * [reasserted] was read before the write; [culprit] names the view the vendor re-showed.
     */
    private fun recordHide(view: View, mode: String, reasserted: Boolean) {
        try {
            synchronized(ledger) {
                val entry = ledger[view]
                if (entry == null) {
                    ledger[view] = LedgerEntry(
                        surface = surface,
                        slot = StockIconKey.baseKey(view),
                        mode = mode,
                        applied = true,
                        reasserts = if (reasserted) 1 else 0,
                        culprit = if (reasserted) culpritToken(view) else "none",
                        atMs = nowMs()
                    )
                    return
                }
                entry.mode = mode
                entry.applied = true
                entry.atMs = nowMs()
                if (reasserted) {
                    entry.reasserts++
                    entry.culprit = culpritToken(view)
                }
            }
        } catch (_: Throwable) {
            // Diagnostics must never change the hide/restore outcome.
        }
    }

    /** Drops ledger entries whose view is no longer tracked (a re-inflated strip detached it). */
    private fun pruneLedger() {
        synchronized(ledger) {
            if (ledger.isEmpty()) return
            val tracked = java.util.IdentityHashMap<View, Boolean>(hiddenOriginals.size)
            for (state in hiddenOriginals) tracked[state.view] = true
            val iterator = ledger.keys.iterator()
            while (iterator.hasNext()) {
                if (!tracked.containsKey(iterator.next())) iterator.remove()
            }
        }
    }

    /**
     * R27: a synchronized copy of the hide ledger, one fact per hidden slot. The caller may modify the
     * returned list; it cannot mutate the ledger through it.
     */
    internal fun diagnosticsSnapshot(): List<HideSlotFact> = synchronized(ledger) {
        val bySlot = LinkedHashMap<String, HideSlotFact>()
        for (entry in ledger.values) {
            val key = entry.surface + "\u0000" + entry.slot
            val previous = bySlot[key]
            bySlot[key] = if (previous == null) {
                entry.toFact()
            } else {
                HideSlotFact(
                    surface = previous.surface,
                    slot = previous.slot,
                    mode = entry.mode,
                    applied = entry.applied,
                    reasserts = previous.reasserts + entry.reasserts,
                    culprit = if (entry.culprit != "none") entry.culprit else previous.culprit,
                    atMs = maxOf(previous.atMs, entry.atMs)
                )
            }
        }
        ArrayList(bySlot.values)
    }

    private fun LedgerEntry.toFact(): HideSlotFact = HideSlotFact(
        surface = this.surface,
        slot = this.slot,
        mode = this.mode,
        applied = this.applied,
        reasserts = this.reasserts,
        culprit = this.culprit,
        atMs = this.atMs
    )

    /** A stable `Class#idOrHash` token for the view a vendor re-showed. */
    private fun culpritToken(view: View): String {
        val cls = view.javaClass.simpleName.ifBlank { view.javaClass.name }
        val id = try {
            if (view.id != View.NO_ID) view.resources.getResourceEntryName(view.id) else null
        } catch (_: Throwable) {
            null
        }
        return "$cls#${id ?: Integer.toHexString(System.identityHashCode(view))}"
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    private class HiddenState(
        val view: View,
        val visibility: Int,
        val width: Int,
        val height: Int
    ) {
        var appliedVisibility: Int = visibility
    }
}
