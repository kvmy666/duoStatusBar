package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R31 fix 1 / R31b fix 2: hold the adopted battery node **and its whole subtree** at 0x0 / INVISIBLE.
 *
 * The keyguard `StatBatteryMeterView#battery` box is 0x0 but its child `battery_icon_view` is VISIBLE
 * at `3,-25-85,26` and draws outside the parent (`.pm/evidence/phone-v3c/sysui-dump.txt:22246,:22252`),
 * so a parent-only hold is incomplete. Every held view therefore becomes `View.INVISIBLE` (never GONE).
 * The views stay attached and alive so the vendor's battery controllers keep updating them for
 * tint/charging reads.
 *
 * R31b: this class never writes `LayoutParams` width/height. Writing `0` is not a 0x0 hold — in a
 * `ConstraintLayout` it means `MATCH_CONSTRAINT`, so the QS battery measured 86x56 and the hold logged
 * `reason=not_zero` (`phone-r31/m.txt:8175`). The node's measured size is pinned to 0x0 by
 * [IosV3MeasureGate] (generic `View.measure` + `View.layout` hooks, because `ConstraintLayout.onLayout`
 * otherwise lays the child out at its solver size: `phone-r31b/m.txt:4148,:5878`), while the saved
 * layout params stay untouched and are never structurally swapped back on release (`crash.txt:277-330`).
 *
 * Only exact instances are held (identity set), never a class of views. The original visibility is
 * restored on release; the measure/layout and draw gates are unregistered. A vendor visibility restore is
 * re-hidden once by an `OnLayoutChangeListener`; a guard prevents a re-entrant loop.
 *
 * `visibleDescendants` counts the held descendants that are VISIBLE with a positive on-screen area and
 * whose ancestors *below* the node are visible. The node itself is deliberately excluded: the node is
 * made INVISIBLE, and a vendor restoring a child must still fail the proof (R31 fix 1).
 *
 * R31g adds [hostChildren]: the adopted battery stays VISIBLE as the draw host ([IosV3HostGate] owns
 * its measure/draw) and only its descendants are held INVISIBLE. The old [hold] API and its 0x0 proof
 * are unchanged for callers that still need them.
 */
internal class IosV3BatteryHold {

    private class Original(val visibility: Int)

    private class Entry(
        val node: View,
        val originals: MutableMap<View, Original>,
        val listener: View.OnLayoutChangeListener,
        /** R31g: hide only the children and keep the adopted battery as the draw host. */
        val hostMode: Boolean
    ) {
        @Volatile
        var reapplied: Boolean = false
    }

    private val held: MutableMap<View, Entry> =
        Collections.synchronizedMap(WeakHashMap<View, Entry>())

    /**
     * Records every view in [view]'s subtree, makes the whole subtree INVISIBLE, registers it with the
     * measure and draw gates and re-applies once if the vendor restores visibility. Layout params are
     * never read for a size check and never written.
     */
    fun hold(view: View) = hold(view, hostMode = false)

    /**
     * R31g host mode: hide every **descendant** of the adopted battery INVISIBLE (never GONE) and keep
     * the host itself at its stock visibility and out of the 0x0 measure/draw gates. [IosV3HostGate]
     * measures and draws the host; this hold only removes the stock children from that draw.
     *
     * Descendants are still registered with the draw gate, so a vendor that restores one between the
     * re-apply and the next layout cannot paint over the block. The exact original visibility is
     * restored on [release]; a vendor restore is answered once (same "once" policy as [hold]).
     */
    fun hostChildren(view: View) = hold(view, hostMode = true)

    private fun hold(view: View, hostMode: Boolean) {
        if (synchronized(held) { held.containsKey(view) }) return
        val entry = Entry(view, LinkedHashMap(), reapplyListener(view), hostMode)
        synchronized(held) { held[view] = entry }
        applyHold(entry)
    }

    /**
     * Restores each view's exact original visibility and unregisters both gates; idempotent. The
     * saved layout params are not rewritten: this class never changed them.
     */
    fun release(view: View) {
        val entry = synchronized(held) { held.remove(view) } ?: return
        val views = entry.originals.keys.toList()
        for (heldView in views) {
            runCatching { heldView.removeOnLayoutChangeListener(entry.listener) }
        }
        for ((heldView, original) in entry.originals) {
            if (heldView.visibility != original.visibility) {
                runCatching { heldView.visibility = original.visibility }
            }
        }
        IosV3DrawGate.unregister(views)
        IosV3MeasureGate.unregister(views)
        runCatching { view.requestLayout() }
    }

    /** Releases every held battery; used by the engine on stop/detach. */
    fun releaseAll() {
        val views = synchronized(held) { held.keys.toList() }
        for (view in views) release(view)
    }

    fun heldCount(): Int = synchronized(held) { held.size }

    /**
     * Counts the held descendants that are VISIBLE, have a positive on-screen area, and whose
     * intermediate ancestors below [view] are VISIBLE. The node's own visibility is not consulted:
     * the hold makes the node INVISIBLE, yet a vendor restoring a child must still be detected.
     */
    fun visibleDescendants(view: View): Int = visibleDescendants(view, refresh = true)

    /**
     * Pure trace read: counts the same visible descendants without adopting, hiding or otherwise
     * mutating the hold. Used by the pull trace, which must not change the state it reports.
     */
    fun visibleDescendantsForTrace(view: View): Int = visibleDescendants(view, refresh = false)

    private fun visibleDescendants(view: View, refresh: Boolean): Int = synchronized(held) {
        val entry = held[view] ?: return 0
        if (refresh) {
            // R31 review fix 2: the subtree is live. A vendor battery that adds a child after the hold
            // must be adopted (saved, made INVISIBLE, gated, listener attached) before the count.
            this.refresh(entry)
        }
        var count = 0
        walkLive(view) { descendant ->
            if (descendant !== view &&
                descendant.visibility == View.VISIBLE &&
                descendant.width > 0 && descendant.height > 0 &&
                visibleBetween(descendant, view)
            ) {
                count++
            }
        }
        count
    }

    /**
     * R38 item 4: counts the held descendants that are visible **and can actually draw**. A child the
     * draw gate suppresses (a vendor restore the gate answers) cannot paint over the block, so it must
     * not fail the host proof. Read-only: no refresh, no adoption, no visibility write.
     */
    fun visibleDrawableDescendants(view: View, drawGateInstalled: Boolean): Int =
        synchronized(held) {
            val entry = held[view] ?: return 0
            var count = 0
            walkLive(view) { d ->
                if (d !== view && d.visibility == View.VISIBLE && d.width > 0 && d.height > 0 &&
                    visibleBetween(d, view)
                ) {
                    if (!(drawGateInstalled && IosV3DrawGate.shouldSkip(d))) count++
                }
            }
            count
        }

    /** True only when the node measures 0x0 and nothing in its subtree is still visibly drawing. */
    fun proven(view: View): Boolean {
        val entry = synchronized(held) { held[view] } ?: return false
        if (!entry.hostMode) {
            return view.width == 0 && view.height == 0 && visibleDescendants(view) == 0
        }
        val spec = IosV3HostGate.spec(view) ?: return false
        return hostProven(view, spec.width, spec.height)
    }

    /**
     * R31g host proof: the host measured/lays out at exactly the block size (the gate owns both
     * phases), no descendant is visible, and the parent's stock end edge was preserved by the layout
     * rewrite. Only meaningful for a view adopted with [hostChildren]; false for the old 0x0 hold.
     */
    fun hostProven(view: View, width: Int, height: Int): Boolean {
        val entry = synchronized(held) { held[view] } ?: return false
        if (!entry.hostMode) return false
        if (view.measuredWidth != width || view.measuredHeight != height) return false
        if (view.width != width || view.height != height) return false
        if (visibleDescendants(view) != 0) return false
        val stockEnd = IosV3HostGate.stockEnd(view) ?: return false
        return view.right == stockEnd
    }

    /**
     * Calls [callback] exactly once, with the node's zero state and the visible descendant count.
     *
     * An already-proven node (the keyguard 0x0 wrapper) proves immediately. Otherwise the proof is
     * evaluated on the first real layout change: the initial `post` is only an early success probe and
     * must never report `not_zero` while the node still measures its pre-layout stock size (the
     * phone-v3c QS failure mode). No polling, timers or retries.
     */
    fun awaitProof(view: View, callback: (nodeZero: Boolean, visibleDescendants: Int) -> Unit) {
        val waiter = ProofWaiter(view, callback)
        if (waiter.provenNow()) {
            waiter.check()
            return
        }
        runCatching { view.addOnLayoutChangeListener(waiter) }
        runCatching { view.post { waiter.checkIfProven() } }
    }

    private inner class ProofWaiter(
        private val view: View,
        private val callback: (nodeZero: Boolean, visibleDescendants: Int) -> Unit
    ) : View.OnLayoutChangeListener {

        private val done = AtomicBoolean(false)

        override fun onLayoutChange(
            v: View,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            oldLeft: Int,
            oldTop: Int,
            oldRight: Int,
            oldBottom: Int
        ) {
            // The first real layout is the proof point, even when it is still nonzero (a failure).
            check()
        }

        /** Early success probe: only a node that is already proven may call back before layout. */
        fun checkIfProven() {
            if (done.get()) return
            if (provenNow()) check()
        }

        fun provenNow(): Boolean {
            if (view.width != 0 || view.height != 0) return false
            return runCatching { visibleDescendants(view) }.getOrDefault(0) == 0
        }

        fun check() {
            if (!done.compareAndSet(false, true)) return
            runCatching { view.removeOnLayoutChangeListener(this) }
            val nodeZero = view.width == 0 && view.height == 0
            // R31b: `check` also runs from onLayoutChange, i.e. INSIDE the parent's layout pass.
            // Adopting a live child there writes visibility/listeners/gates mid-layout and re-enters
            // layout (the ConstraintLayout NPE). Read-only snapshot; adoption stays on the posted and
            // public proof paths, which run outside layout.
            val visible = runCatching { visibleDescendants(view, refresh = false) }.getOrDefault(0)
            runCatching { callback(nodeZero, visible) }
        }
    }

    private fun walkLive(view: View, action: (View) -> Unit) {
        action(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) walkLive(view.getChildAt(index), action)
        }
    }

    /**
     * R31 review fix 2: adopt every view currently in the subtree that the hold has not seen yet.
     * The original visibility is saved, the view is made INVISIBLE, registered with the measure and
     * draw gates and given the re-apply listener. Called before every proof and on every apply, so a
     * child a vendor adds after the hold is still counted, hidden and released exactly.
     */
    private fun refresh(entry: Entry): List<View> = synchronized(held) {
        val added = ArrayList<View>(4)
        walkLive(entry.node) { view ->
            // R31g host mode keeps the adopted battery itself visible (the draw gate replaces it); only
            // its descendants are hidden. The host is also deliberately absent from the 0x0 gates.
            if (entry.hostMode && view === entry.node) return@walkLive
            if (!entry.originals.containsKey(view)) {
                entry.originals[view] = Original(visibility = view.visibility)
                added += view
                runCatching { view.addOnLayoutChangeListener(entry.listener) }
                if (view.visibility != View.INVISIBLE) {
                    runCatching { view.visibility = View.INVISIBLE }
                }
            }
        }
        if (added.isNotEmpty()) {
            IosV3DrawGate.register(added)
            if (!entry.hostMode) IosV3MeasureGate.register(added)
        }
        added
    }

    private fun applyHold(entry: Entry) {
        refresh(entry)
        for (heldView in entry.originals.keys) {
            if (heldView.visibility != View.INVISIBLE) {
                runCatching { heldView.visibility = View.INVISIBLE }
            }
        }
        // Trigger one measure so the gate can pin the node (and the adopted subtree) to 0x0. The
        // visibility change usually requests this already; the explicit request covers a node that
        // was already INVISIBLE when the hold started.
        runCatching { entry.node.requestLayout() }
    }

    private fun visibleBetween(descendant: View, node: View): Boolean {
        var parent = descendant.parent
        while (parent is View) {
            if (parent === node) return true
            if (parent.visibility != View.VISIBLE) return false
            parent = parent.parent
        }
        return false
    }

    /**
     * "Once" re-apply: the vendor restoring the node size or any held view's visibility is answered
     * with one more zero/INVISIBLE pass, and the flag stops a loop if the vendor insists again.
     *
     * R31b: this callback fires INSIDE a parent layout pass. Writing layout params or starting fresh
     * adoption here re-enters layout and crashed `ConstraintLayout` with a `View.getLayoutParams()`
     * NPE (`crash.txt:277-330`). Mark the entry and defer the actual re-apply to the next frame; the
     * queued action re-checks that the same entry is still held before touching anything.
     */
    private fun reapplyListener(node: View): View.OnLayoutChangeListener =
        View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val entry = synchronized(held) { held[node] } ?: return@OnLayoutChangeListener
            if (entry.reapplied || !needsReapply(entry)) return@OnLayoutChangeListener
            entry.reapplied = true
            IosV3LayoutPass.run("battery_reapply", "battery_reapply:${System.identityHashCode(node)}") {
                val current = synchronized(held) { held[node] }
                if (current === entry) applyHold(current)
            }
        }

    private fun needsReapply(entry: Entry): Boolean {
        if (entry.hostMode) {
            // The host keeps its stock (nonzero) frame by design; only a restored descendant matters.
            return entry.originals.keys.any { it.visibility != View.INVISIBLE }
        }
        if (entry.node.width != 0 || entry.node.height != 0) return true
        return entry.originals.keys.any { it.visibility != View.INVISIBLE }
    }
}
