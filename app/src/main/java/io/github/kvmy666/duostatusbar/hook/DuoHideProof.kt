package io.github.kvmy666.duostatusbar.hook

import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.hook.diag.HostFacts
import io.github.kvmy666.duostatusbar.hook.v3.HideReassertGuard
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/**
 * R37 B2: the `duo hide proof` seam.
 *
 * A requested stock slot (mobile/wifi) that is still visible after a hide is the one fact that turns a
 * "hide applied" line into a false claim. This walks a bounded slice of the row and names the still
 * visible leaf with only a class/id token, its size, its flags and its alpha - never its text, tag,
 * content description or package path. It is called after a hide/layout pass (never per frame), adds
 * no listener and returns null when nothing leaked, so a healthy surface writes no line at all.
 */
internal object DuoHideProof {

    const val MAX_LINE = 240
    const val MAX_LEAVES = 4
    const val MAX_VIEWS = 128
    const val MAX_DEPTH = 8

    /** Room for ` reasserts=<n> state=<leak|trunc>` in the bounded line. */
    private const val TAIL_RESERVE = 24

    /** The bounded facts a leaked leaf contributes to the line. Pure, so it is JVM-testable. */
    data class LeafFact(
        val token: String,
        val width: Int,
        val height: Int,
        val visibility: Int,
        val shown: Boolean,
        val globalVisible: Boolean,
        val alpha: Float
    )

    /**
     * The exact report line. [leaves] is capped at [MAX_LEAVES] and the whole line at [MAX_LINE];
     * when a leaf does not fit, `state` becomes `trunc` rather than cutting a token in half.
     */
    fun line(
        surface: String,
        slots: List<String>,
        widthBefore: Int,
        widthAfter: Int,
        containerToken: String,
        containerWidth: Int,
        containerHeight: Int,
        containerVisibility: Int,
        leaves: List<LeafFact>,
        state: String,
        reasserts: Int = 0
    ): String {
        val sb = StringBuilder(160)
        sb.append("duo hide proof: surface=").append(surface)
        sb.append(" slots=").append(slots.joinToString(","))
        sb.append(" widthBefore=").append(widthBefore)
        sb.append(" widthAfter=").append(widthAfter)
        sb.append(" container=").append(containerToken)
        sb.append(" size=").append(containerWidth).append('x').append(containerHeight)
        sb.append(" vis=").append(containerVisibility)
        sb.append(" reasserts=").append(reasserts)
        sb.append(" leaves=")
        var stateOut = state
        var appended = 0
        for (leaf in leaves) {
            if (appended >= MAX_LEAVES) {
                stateOut = "trunc"
                break
            }
            val fact = leafFact(leaf)
            val candidate = if (appended == 0) fact else ";$fact"
            // Reserve room for " reasserts=<n> state=<leak|trunc>" so the final line is never cut.
            if (sb.length + candidate.length + TAIL_RESERVE > MAX_LINE) {
                stateOut = "trunc"
                break
            }
            sb.append(candidate)
            appended++
        }
        sb.append(" state=").append(stateOut)
        val out = sb.toString()
        return if (out.length <= MAX_LINE) out else out.take(MAX_LINE)
    }

    /**
     * Read-only probe. Returns one line only when a requested-slot leaf is still visible, measured,
     * `isShown` and globally visible after the hide; null otherwise. Bounded to [MAX_VIEWS] views and
     * [MAX_DEPTH] levels, so a broken/cyclic tree cannot spin the caller.
     */
    fun probeNow(
        surface: String,
        slots: Collection<String>,
        widthBefore: Int,
        widthAfter: Int,
        container: View?,
        root: View?,
        globalVisibleOf: (View) -> Boolean = { view ->
            runCatching { view.getGlobalVisibleRect(Rect()) }.getOrDefault(false)
        },
        isShownOf: (View) -> Boolean = { view -> runCatching { view.isShown }.getOrDefault(false) },
        reasserts: Int = 0
    ): String? {
        if (root == null) return null
        val wanted = slots.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return null
        val leaves = ArrayList<LeafFact>(MAX_LEAVES)
        var matched = 0
        var truncated = false
        val pending = ArrayDeque<Pair<View, Int>>()
        pending.addLast(root to 0)
        var visited = 0
        while (pending.isNotEmpty()) {
            if (visited >= MAX_VIEWS) {
                truncated = true
                break
            }
            val (view, depth) = pending.removeLast()
            visited++
            val slot = slotOf(view)
            if (slot != null && slot in wanted) {
                val shown = isShownOf(view)
                val globalVisible = globalVisibleOf(view)
                if (view.visibility == View.VISIBLE && view.width > 0 && view.height > 0 &&
                    shown && globalVisible
                ) {
                    matched++
                    if (leaves.size < MAX_LEAVES) {
                        leaves += LeafFact(
                            token = HostFacts.viewToken(view),
                            width = view.width,
                            height = view.height,
                            visibility = view.visibility,
                            shown = shown,
                            globalVisible = globalVisible,
                            alpha = view.alpha
                        )
                    } else {
                        truncated = true
                    }
                }
            }
            if (depth >= MAX_DEPTH) continue
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    val child = view.getChildAt(index) ?: continue
                    pending.addLast(child to depth + 1)
                }
            }
        }
        if (matched == 0 || leaves.isEmpty()) return null
        return line(
            surface = surface,
            slots = wanted.toList(),
            widthBefore = widthBefore,
            widthAfter = widthAfter,
            containerToken = HostFacts.viewToken(container),
            containerWidth = container?.width ?: 0,
            containerHeight = container?.height ?: 0,
            containerVisibility = container?.visibility ?: 0,
            leaves = leaves,
            state = if (truncated) "trunc" else "leak",
            reasserts = reasserts
        )
    }

    private fun leafFact(leaf: LeafFact): String =
        leaf.token + ":" + leaf.width + "x" + leaf.height +
            ":vis=" + leaf.visibility +
            ":shown=" + leaf.shown +
            ":gv=" + leaf.globalVisible +
            ":alpha=" + String.format(Locale.US, "%.2f", leaf.alpha)

    /** The container's own slot key, else the resource entry name; never the tag or text. */
    private fun slotOf(view: View): String? {
        IosV3IgnoredSlots.readSlot(view)?.let { return it }
        val id = view.id
        if (id == View.NO_ID) return null
        return try {
            view.resources.getResourceEntryName(id).trim().lowercase().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * R41-C U8: keeps a stock leaf the Duo runtime hid hidden after the vendor flips it back.
 *
 * The Duo hide is a one-shot ignore-list apply. This owner watches exactly the leaves it hid (one
 * listener per owned leaf, bounded walk on `IosV3IgnoredSlots.readSlot`), coalesces every leaf layout
 * into at most one posted re-apply per container (`View.post`, one `queued` flag), and only re-applies
 * when a leaf is actually re-shown (`VISIBLE` with a real size and a visible chain up to the container).
 * [HideReassertGuard] bounds a vendor fight: after `N` reasserts inside `T`, the fight is reported once,
 * every listener is removed and the caller releases the stock row whole. Nothing mutates a view inside
 * layout; all work runs on the posted main-loop turn.
 *
 * Maps are weak/identity-safe: the hold is keyed weakly by container, and no value strongly reaches its
 * key, so a dropped/re-inflated row is not retained. `install` is idempotent per container and releases
 * the previous hold first.
 */
internal object DuoHideHold {

    private const val MAX_VIEWS = 128
    private const val MAX_DEPTH = 8

    private class Entry(
        val surface: String,
        val slots: List<String>,
        val reapply: () -> Unit,
        val onVendorFight: () -> Unit,
        val nowMs: () -> Long
    ) {
        val guard = HideReassertGuard()
        val leaves: MutableMap<View, View.OnLayoutChangeListener> =
            Collections.synchronizedMap(WeakHashMap<View, View.OnLayoutChangeListener>())

        @Volatile
        var queued: Boolean = false

        @Volatile
        var released: Boolean = false

        @Volatile
        var fighting: Boolean = false

        @Volatile
        var reasserts: Int = 0
    }

    /** Weak keys: a discarded row must not be retained by the hold. */
    private val holds: MutableMap<ViewGroup, Entry> =
        Collections.synchronizedMap(WeakHashMap<ViewGroup, Entry>())

    /**
     * Registers (or replaces) the hold for [container]. The previous hold, if any, is released first so
     * a re-apply never leaves two listener sets on the same leaves.
     */
    fun install(
        surface: String,
        container: ViewGroup,
        slots: List<String>,
        reapply: () -> Unit,
        onVendorFight: () -> Unit,
        nowMs: () -> Long = { SystemClock.uptimeMillis() }
    ) {
        val previous = synchronized(holds) { holds.remove(container) }
        if (previous != null) detach(previous)

        val entry = Entry(surface, slots.toList(), reapply, onVendorFight, nowMs)
        val containerRef = WeakReference(container)
        for (leaf in ownedLeaves(container, entry.slots)) {
            val leafRef = WeakReference(leaf)
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val liveLeaf = leafRef.get() ?: return@OnLayoutChangeListener
                val liveContainer = containerRef.get() ?: return@OnLayoutChangeListener
                if (entry.released || entry.fighting) return@OnLayoutChangeListener
                if (!leafReshown(liveLeaf, liveContainer)) return@OnLayoutChangeListener
                schedule(entry, liveContainer)
            }
            entry.leaves[leaf] = listener
            runCatching { leaf.addOnLayoutChangeListener(listener) }
        }
        synchronized(holds) { holds[container] = entry }
    }

    /** Removes the hold and every listener for [container]; idempotent. */
    fun release(container: ViewGroup) {
        val entry = synchronized(holds) { holds.remove(container) } ?: return
        detach(entry)
    }

    /** Removes every hold; used when the runtime stops or the master key is cleared. */
    fun releaseAll() {
        val snapshot = synchronized(holds) {
            val copy = holds.entries.map { it.key to it.value }
            holds.clear()
            copy
        }
        for ((_, entry) in snapshot) detach(entry)
    }

    fun reassertsFor(container: ViewGroup): Int =
        synchronized(holds) { holds[container] }?.reasserts ?: 0

    fun vendorFightFor(container: ViewGroup): Boolean =
        synchronized(holds) { holds[container] }?.fighting ?: false

    /** Test seam: total listener registrations still held across every container. */
    fun listenerCountForTest(): Int =
        synchronized(holds) { holds.values.sumOf { entry -> entry.leaves.size } }

    private fun schedule(entry: Entry, container: ViewGroup) {
        if (entry.queued || entry.released || entry.fighting) return
        entry.queued = true
        val posted = runCatching {
            container.post {
                entry.queued = false
                if (entry.released || entry.fighting) return@post
                runReapply(entry, container)
            }
        }.getOrDefault(false)
        if (!posted) entry.queued = false
    }

    private fun runReapply(entry: Entry, container: ViewGroup) {
        if (entry.released || entry.fighting) return
        // A layout change while every leaf stays hidden is not a vendor flip: do nothing.
        if (!anyLeafReshown(entry, container)) return
        when (val decision = entry.guard.onVendorReshow(entry.nowMs())) {
            is HideReassertGuard.Decision.Reassert -> {
                entry.reasserts = decision.count
                runCatching { entry.reapply() }
            }
            is HideReassertGuard.Decision.VendorFight -> {
                entry.reasserts = decision.count
                entry.fighting = true
                // Stop watching and hand the stock row back whole; the runtime records/logs once.
                removeListeners(entry)
                runCatching { entry.onVendorFight() }
            }
        }
    }

    /** The owned leaves for [slots] under [container], bounded so a cyclic tree cannot spin. */
    private fun ownedLeaves(container: ViewGroup, slots: List<String>): List<View> {
        val wanted = slots.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        val out = ArrayList<View>()
        val pending = ArrayDeque<View>()
        pending.addLast(container)
        var visited = 0
        while (pending.isNotEmpty() && visited < MAX_VIEWS) {
            val view = pending.removeLast()
            visited++
            val slot = runCatching { IosV3IgnoredSlots.readSlot(view) }.getOrNull()
            if (slot != null && slot in wanted) out += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) pending.addLast(view.getChildAt(index))
            }
        }
        return out
    }

    /** A leaf is re-shown only when it is VISIBLE, measured, and the whole chain up to the container is. */
    private fun leafReshown(view: View, container: ViewGroup): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        var node: View? = view
        var depth = 0
        while (node != null && depth++ < MAX_DEPTH) {
            if (node.visibility != View.VISIBLE) return false
            if (node === container) return true
            node = node.parent as? View
        }
        return false
    }

    private fun anyLeafReshown(entry: Entry, container: ViewGroup): Boolean {
        val snapshot = synchronized(entry.leaves) { entry.leaves.keys.toList() }
        return snapshot.any { runCatching { leafReshown(it, container) }.getOrDefault(false) }
    }

    private fun removeListeners(entry: Entry) {
        val snapshot = synchronized(entry.leaves) {
            val copy = entry.leaves.entries.map { it.key to it.value }
            entry.leaves.clear()
            copy
        }
        for ((leaf, listener) in snapshot) {
            runCatching { leaf.removeOnLayoutChangeListener(listener) }
        }
    }

    private fun detach(entry: Entry) {
        entry.released = true
        removeListeners(entry)
    }
}
