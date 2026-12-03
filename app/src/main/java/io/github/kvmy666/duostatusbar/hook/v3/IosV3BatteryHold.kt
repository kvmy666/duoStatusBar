package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import android.view.ViewGroup
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R31 fix 1: hold the adopted battery node **and its whole subtree** at 0x0 / INVISIBLE.
 *
 * The keyguard `StatBatteryMeterView#battery` box is 0x0 but its child `battery_icon_view` is VISIBLE
 * at `3,-25-85,26` and draws outside the parent (`.pm/evidence/phone-v3c/sysui-dump.txt:22246,:22252`),
 * so a parent-only hold is incomplete. Every held view therefore becomes `View.INVISIBLE` (never GONE)
 * and the node's layout params become 0x0. The views stay attached and alive so the vendor's battery
 * controllers keep updating them for tint/charging reads.
 *
 * Only exact instances are held (identity set), never a class of views. The original layout params and
 * visibility are restored on release. A vendor layout/visibility restore is re-zeroed once by an
 * `OnLayoutChangeListener`; a guard prevents a re-entrant loop.
 *
 * `visibleDescendants` counts the held descendants that are VISIBLE with a positive on-screen area and
 * whose ancestors *below* the node are visible. The node itself is deliberately excluded: the node is
 * made INVISIBLE, and a vendor restoring a child must still fail the proof (R31 fix 1).
 */
internal class IosV3BatteryHold {

    private class Original(
        val width: Int,
        val height: Int,
        val hasParams: Boolean,
        val visibility: Int
    )

    private class Entry(
        val node: View,
        val views: List<View>,
        val originals: Map<View, Original>,
        val listener: View.OnLayoutChangeListener,
        var reapplied: Boolean = false
    )

    private val held: MutableMap<View, Entry> =
        Collections.synchronizedMap(WeakHashMap<View, Entry>())

    /**
     * Records every view in [view]'s subtree, zeroes the node's layout params, makes the whole subtree
     * INVISIBLE, registers it with the draw gate and re-applies once if the vendor restores it.
     */
    fun hold(view: View) {
        if (synchronized(held) { held.containsKey(view) }) return
        if (view.layoutParams == null) return
        val views = collect(view)
        val originals = LinkedHashMap<View, Original>(views.size)
        for (heldView in views) {
            val params = heldView.layoutParams
            originals[heldView] = Original(
                width = params?.width ?: 0,
                height = params?.height ?: 0,
                hasParams = params != null,
                visibility = heldView.visibility
            )
        }
        val entry = Entry(view, views, originals, reapplyListener(view))
        synchronized(held) { held[view] = entry }
        applyHold(entry)
        IosV3DrawGate.register(views)
        for (heldView in views) {
            runCatching { heldView.addOnLayoutChangeListener(entry.listener) }
        }
    }

    /** Restores each view's exact original params/visibility; idempotent. */
    fun release(view: View) {
        val entry = synchronized(held) { held.remove(view) } ?: return
        for (heldView in entry.views) {
            runCatching { heldView.removeOnLayoutChangeListener(entry.listener) }
        }
        for ((heldView, original) in entry.originals) {
            if (original.hasParams) {
                val params = heldView.layoutParams
                if (params != null &&
                    (params.width != original.width || params.height != original.height)
                ) {
                    params.width = original.width
                    params.height = original.height
                    runCatching { heldView.layoutParams = params }
                }
            }
            if (heldView.visibility != original.visibility) {
                runCatching { heldView.visibility = original.visibility }
            }
        }
        IosV3DrawGate.unregister(entry.views)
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
    fun visibleDescendants(view: View): Int {
        val entry = synchronized(held) { held[view] } ?: return 0
        var count = 0
        for (descendant in entry.views) {
            if (descendant === view) continue
            if (descendant.visibility != View.VISIBLE) continue
            if (descendant.width <= 0 || descendant.height <= 0) continue
            if (visibleBetween(descendant, view)) count++
        }
        return count
    }

    /** True only when the node measures 0x0 and nothing in its subtree is still visibly drawing. */
    fun proven(view: View): Boolean =
        view.width == 0 && view.height == 0 && visibleDescendants(view) == 0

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
            val visible = runCatching { visibleDescendants(view) }.getOrDefault(0)
            runCatching { callback(nodeZero, visible) }
        }
    }

    private fun collect(node: View): List<View> {
        val out = ArrayList<View>()
        walk(node, out)
        return out
    }

    private fun walk(view: View, out: MutableList<View>) {
        out += view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) walk(view.getChildAt(index), out)
        }
    }

    private fun applyHold(entry: Entry) {
        val params = entry.node.layoutParams
        if (params != null && (params.width != 0 || params.height != 0)) {
            params.width = 0
            params.height = 0
            runCatching { entry.node.layoutParams = params }
            runCatching { entry.node.requestLayout() }
        }
        for (heldView in entry.views) {
            if (heldView.visibility != View.INVISIBLE) {
                runCatching { heldView.visibility = View.INVISIBLE }
            }
        }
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
     */
    private fun reapplyListener(node: View): View.OnLayoutChangeListener =
        View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val entry = synchronized(held) { held[node] } ?: return@OnLayoutChangeListener
            if (entry.reapplied || !needsReapply(entry)) return@OnLayoutChangeListener
            entry.reapplied = true
            applyHold(entry)
        }

    private fun needsReapply(entry: Entry): Boolean {
        val params = entry.node.layoutParams
        if (params != null && (params.width != 0 || params.height != 0)) return true
        return entry.views.any { it.visibility != View.INVISIBLE }
    }
}
