package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Duo-side hold for the stock battery and its whole subtree, applied from the moment a Duo surface is
 * attached - never gated on the element being ready, boxed or visible.
 *
 * The v3 engine's [io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryHold] pins the node to 0x0. Duo
 * cannot use that shape: the status-bar battery also occupies a layout slot next to the ring, so
 * collapsing it re-seats the siblings (and the ring's own translation is computed from that layout).
 * The owner rule here is therefore **subtree + layout-level + draw** with the stock slot preserved:
 *
 *  - every view in the battery subtree is made [View.INVISIBLE] (never GONE), including a child that
 *    draws outside the parent box;
 *  - the node's captured stock size is pinned through a generic `measure`/`layout` hook, so a vendor
 *    cannot collapse or resize the slot (the ring keeps the exact bounds it had before the hold);
 *  - `View.draw` and `ViewGroup.dispatchDraw` skip the identities, so a vendor re-showing a held view
 *    still cannot paint it (the dispatch path is the one a `WILL_NOT_DRAW` battery group uses);
 *  - a layout change inside the subtree re-applies the hold after the pass (never synchronously), and
 *    the caller re-resolves the row/container so a re-inflated battery is adopted too.
 *
 * Layout params are never read for a size check and never written. Only the exact battery instances
 * (and their descendants) are registered; the Duo Rive view is never part of a hold. Owners are
 * reference-counted so two surfaces that resolve the same view cannot release each other's hold, and
 * [releaseAll] is the master-key/teardown release.
 */
internal object DuoStockHold {

    private const val VIEW_CLASS = "android.view.View"
    private const val VIEW_GROUP_CLASS = "android.view.ViewGroup"

    private class Original(val visibility: Int)

    /**
     * One held subtree. Nothing here may strongly reach the root - [held] is weak-keyed, so a value
     * that reached its key would undo the weak key and keep a dropped/re-inflated surface alive for
     * the process lifetime.
     *
     *  - [originals] is weak-keyed; while the subtree is attached the view tree itself keeps the
     *    views alive, so the hold still sees and restores them.
     *  - [listener] captures only a [WeakReference] to the root; if the root is collected the hold
     *    simply ends instead of retaining it.
     *  - [owners] are the caller's slot references; they add no view reference of their own.
     */
    private class Entry(
        val listener: View.OnLayoutChangeListener,
        val owners: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
    ) {
        val originals: MutableMap<View, Original> =
            Collections.synchronizedMap(WeakHashMap<View, Original>())

        @Volatile
        var width: Int = 0

        @Volatile
        var height: Int = 0

        /** One queued re-apply per subtree, so a vendor restore cannot flood the main queue. */
        @Volatile
        var reapplyQueued: Boolean = false
    }

    /** Weak keys: a discarded surface must not be retained by the hold itself. */
    private val held: MutableMap<View, Entry> =
        Collections.synchronizedMap(WeakHashMap<View, Entry>())

    private val drawIdentities: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    private val sizes: MutableMap<View, IntArray> = WeakHashMap()

    @Volatile
    private var drawSnapshot: Set<View> = emptySet()

    @Volatile
    private var sizeSnapshot: Map<View, IntArray> = emptyMap()

    @Volatile
    private var attempted: Boolean = false

    @Volatile
    private var installed: Boolean = false

    private val measureFailureLogged = AtomicBoolean(false)

    /**
     * Holds [view] (its whole subtree) for [owner], or adds [owner] to an existing hold. Idempotent per
     * owner; a repeat re-applies the hold so a child added or a visibility restored by the vendor is
     * adopted without waiting for a new attach.
     */
    fun hold(view: View, owner: Any) {
        ensureInstalled(view)
        val existing = synchronized(held) { held[view] }
        if (existing != null) {
            existing.owners.add(owner)
            refresh(existing, view)
            return
        }
        val entry = Entry(reapplyListener(view))
        entry.owners.add(owner)
        synchronized(held) { held[view] = entry }
        refresh(entry, view)
    }

    /** Releases [owner]'s claim; the stock subtree is restored only when no owner remains. */
    fun release(view: View, owner: Any) {
        val entry = synchronized(held) { held[view] } ?: return
        val empty = synchronized(held) {
            entry.owners.remove(owner)
            entry.owners.isEmpty()
        }
        if (empty) restore(view, entry)
    }

    /** Releases every claim belonging to [owner]; used when a Duo slot is dropped or detached. */
    fun releaseOwner(owner: Any) {
        for ((view, entry) in entries()) {
            val empty = synchronized(held) {
                entry.owners.remove(owner)
                entry.owners.isEmpty()
            }
            if (empty) restore(view, entry)
        }
    }

    /** Master-key / full-teardown release: restores every held subtree, whatever its owners. */
    fun releaseAll() {
        for ((view, entry) in entries()) restore(view, entry)
    }

    fun heldCount(): Int = synchronized(held) { held.size }

    /** True when [view] is currently held (by [owner] when given). */
    fun holds(view: View, owner: Any? = null): Boolean {
        val entry = synchronized(held) { held[view] } ?: return false
        return owner == null || synchronized(held) { entry.owners.contains(owner) }
    }

    /** The stock size pinned for [view], or null when it is not held (or not measured yet). */
    fun pinnedSize(view: View): IntArray? = sizeSnapshot[view]

    /** The pure draw policy the production hooks and the test doubles share. */
    fun shouldSuppressDraw(view: View): Boolean = drawSnapshot.contains(view)

    /** Test isolation: restore nothing, forget every identity and the recorded install state. */
    fun clear() {
        synchronized(held) { held.clear() }
        synchronized(sizes) {
            sizes.clear()
            sizeSnapshot = emptyMap()
        }
        synchronized(drawIdentities) {
            drawIdentities.clear()
            drawSnapshot = emptySet()
        }
        attempted = false
        installed = false
        measureFailureLogged.set(false)
    }

    /** Test seam: exercise the policy without Xposed. */
    fun markInstalledForTest() {
        attempted = true
        installed = true
    }

    fun installedForTest(): Boolean = installed

    /**
     * The live (view, entry) pairs. Reading the map under its lock keeps a strong root for the caller,
     * so a release cannot race a collection of the key it is restoring; an already-collected key is
     * simply absent from the weak map.
     */
    private fun entries(): List<Pair<View, Entry>> = synchronized(held) {
        held.entries.mapNotNull { entry ->
            val view = entry.key ?: return@mapNotNull null
            view to entry.value
        }
    }

    private fun refresh(entry: Entry, node: View) {
        val added = ArrayList<View>(4)
        synchronized(entry.originals) {
            walkLive(node) { view ->
                if (!entry.originals.containsKey(view)) {
                    entry.originals[view] = Original(view.visibility)
                    added += view
                    runCatching { view.addOnLayoutChangeListener(entry.listener) }
                }
            }
        }
        // Subtree first: a child that draws outside the parent must be invisible as well.
        for ((view, _) in originalsSnapshot(entry)) {
            if (view.visibility != View.INVISIBLE) {
                runCatching { view.visibility = View.INVISIBLE }
            }
        }
        if (added.isNotEmpty()) registerDraw(added)
        captureSize(entry, node)
    }

    private fun captureSize(entry: Entry, node: View) {
        if (entry.width > 0 && entry.height > 0) return
        val width = when {
            node.width > 0 -> node.width
            node.measuredWidth > 0 -> node.measuredWidth
            else -> 0
        }
        val height = when {
            node.height > 0 -> node.height
            node.measuredHeight > 0 -> node.measuredHeight
            else -> 0
        }
        if (width <= 0 || height <= 0) return
        entry.width = width
        entry.height = height
        synchronized(sizes) {
            sizes[node] = intArrayOf(width, height)
            sizeSnapshot = WeakHashMap(sizes)
        }
    }

    private fun restore(view: View, entry: Entry) {
        // Only restore while this is still the live entry: a concurrent release must not undo a newer
        // hold that replaced it (the hold map itself is weak-keyed and may have dropped a dead root).
        val current = synchronized(held) {
            if (held[view] === entry) {
                held.remove(view)
                true
            } else {
                false
            }
        }
        if (!current) return
        val originalViews = originalsSnapshot(entry)
        for ((originalView, _) in originalViews) {
            runCatching { originalView.removeOnLayoutChangeListener(entry.listener) }
        }
        for ((originalView, original) in originalViews) {
            if (originalView.visibility != original.visibility) {
                runCatching { originalView.visibility = original.visibility }
            }
        }
        unregisterDraw(originalViews.map { it.first })
        synchronized(sizes) {
            sizes.remove(view)
            sizeSnapshot = WeakHashMap(sizes)
        }
        runCatching { view.requestLayout() }
    }

    /** A strong snapshot of [entry]'s weak keys, taken under the map lock; collected views vanish. */
    private fun originalsSnapshot(entry: Entry): List<Pair<View, Original>> =
        synchronized(entry.originals) {
            entry.originals.entries.mapNotNull { original ->
                val view = original.key ?: return@mapNotNull null
                view to original.value
            }
        }

    private fun registerDraw(views: Collection<View>) {
        synchronized(drawIdentities) {
            drawIdentities.addAll(views)
            drawSnapshot = weakSetCopy(drawIdentities)
        }
    }

    private fun unregisterDraw(views: Collection<View>) {
        synchronized(drawIdentities) {
            views.forEach { drawIdentities.remove(it) }
            drawSnapshot = weakSetCopy(drawIdentities)
        }
    }

    /** A weak-keyed copy: the volatile snapshot read by the draw hooks never retains a key. */
    private fun weakSetCopy(views: Collection<View>): Set<View> {
        val copy: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
        copy.addAll(views)
        return copy
    }

    private fun walkLive(view: View, action: (View) -> Unit) {
        action(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) walkLive(view.getChildAt(index), action)
        }
    }

    /**
     * A vendor re-show or a vendor-added child changes the subtree's layout; answer it on the next
     * main-loop turn. Mutating views from inside `onLayoutChange` re-enters the parent's layout (the
     * crash the v3 hold documents), so this is deliberately posted, once per subtree.
     *
     * The listener holds only a [WeakReference] to the root: registering it on every view must not
     * turn [Entry] into a strong value -> key path that defeats the weak hold map.
     */
    private fun reapplyListener(node: View): View.OnLayoutChangeListener {
        val root = WeakReference(node)
        return View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val live = root.get() ?: return@OnLayoutChangeListener
            val entry = synchronized(held) { held[live] } ?: return@OnLayoutChangeListener
            if (entry.reapplyQueued) return@OnLayoutChangeListener
            entry.reapplyQueued = true
            val posted = runCatching {
                live.post {
                    entry.reapplyQueued = false
                    val stillLive = root.get() ?: return@post
                    val current = synchronized(held) { held[stillLive] }
                    if (current === entry) refresh(entry, stillLive)
                }
            }.getOrDefault(false)
            if (!posted) entry.reapplyQueued = false
        }
    }

    private fun ensureInstalled(view: View) {
        if (installed || attempted) return
        val loader = runCatching { view.javaClass.classLoader }.getOrNull() ?: return
        install(loader)
    }

    /**
     * Installs the measure, layout, draw and `ViewGroup.dispatchDraw` hooks once. They are one unit; a
     * failure removes whatever installed and leaves the stock bar whole (one warning names the class).
     */
    @Synchronized
    fun install(classLoader: ClassLoader) {
        if (attempted) return
        attempted = true
        val unhooks = ArrayList<XC_MethodHook.Unhook>(4)
        try {
            unhooks += XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "measure",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                measureHook()
            )
            unhooks += XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "layout",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                layoutHook()
            )
            unhooks += XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "draw",
                Canvas::class.java,
                drawHook()
            )
            unhooks += XposedHelpers.findAndHookMethod(
                VIEW_GROUP_CLASS,
                classLoader,
                "dispatchDraw",
                Canvas::class.java,
                dispatchHook()
            )
            installed = true
        } catch (t: Throwable) {
            installed = false
            unhooks.forEach { runCatching { it.unhook() } }
            runCatching { L.w("duo stock hold: install failed ${t.javaClass.simpleName}") }
        }
    }

    /** Pins the held node to its captured stock size; the slot therefore never collapses. */
    private fun measureHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            val size = pinnedSize(view) ?: return
            val applied = runCatching {
                XposedHelpers.callMethod(view, "setMeasuredDimension", size[0], size[1])
            }
            if (applied.isFailure) {
                if (measureFailureLogged.compareAndSet(false, true)) {
                    runCatching {
                        L.w(
                            "duo stock hold: setMeasuredDimension failed " +
                                "${applied.exceptionOrNull()?.javaClass?.simpleName}"
                        )
                    }
                }
                return
            }
            param.result = null
        }
    }

    /** Keeps the stock size while letting the parent decide the position (no LayoutParams write). */
    private fun layoutHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            val size = pinnedSize(view) ?: return
            val args = param.args
            if (args.size < 4) return
            val left = args[0] as? Int ?: return
            val top = args[1] as? Int ?: return
            args[2] = left + size[0]
            args[3] = top + size[1]
        }
    }

    private fun drawHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            if (shouldSuppressDraw(view)) param.result = null
        }
    }

    /** The `WILL_NOT_DRAW` ViewGroup path: the hardware renderer reaches `dispatchDraw` directly. */
    private fun dispatchHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? ViewGroup ?: return
            if (shouldSuppressDraw(view)) param.result = null
        }
    }
}
