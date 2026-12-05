package io.github.kvmy666.duostatusbar.hook

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.IdentityHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure clip-bounds extension for the Duo ring ink (R36 design §12 D2).
 *
 * Owner rule: the vendor's own `mTopClipping` top edge is never moved. [extend] therefore keeps
 * `rect.top` verbatim and extends only the bottom edge, plus the left/right edges when the ink reaches
 * past them. A rect whose only overflow is above `rect.top` is unchanged: we never widen upward.
 *
 * Returns a NEW rect; the vendor's rect is never mutated. An empty rect or a rect that already
 * contains the ink on the left/right/bottom edges returns null.
 */
internal object DuoClipExtension {

    fun extend(rect: Rect, ink: FloatArray, offsetX: Int, offsetY: Int): Rect? {
        if (rect.width() <= 0 || rect.height() <= 0) return null
        val left = floor(ink[0] + offsetX).toInt()
        val right = ceil(ink[2] + offsetX).toInt()
        val bottom = ceil(ink[3] + offsetY).toInt()
        if (left >= rect.left && right <= rect.right && bottom <= rect.bottom) return null
        return Rect(
            min(rect.left, left),
            rect.top,
            max(rect.right, right),
            max(rect.bottom, bottom)
        )
    }
}

/**
 * Exact clip ledger for the Duo hosts (R36 design §11 R-CLIP + §12 D2).
 *
 * It owns two vendor properties, both restored verbatim on the last release: the ancestor
 * `clipChildren`/`clipToPadding` flags (as 140's `allowOverflow` did), and the ancestor `clipBounds`
 * that the keyguard header re-applies on every layout. The clip-bounds part is one identity-scoped
 * `View.setClipBounds(Rect)` before-hook: when the vendor sets a rect on a registered ancestor, the
 * hook returns a copy extended to cover the ring ink box of every host under that ancestor. When the
 * ancestor is not registered, the hook returns before allocating anything.
 *
 * The hook is created only by [DuoRuntime], so iOS never registers or writes here.
 *
 * The overlapping-rendering force (R36-P2f F2, owner-approved P2c §2.4 option 1) is enabled by
 * [DuoRuntime] from P2d: while a registered host's ink overflows an ancestor, that ancestor's
 * effective `hasOverlappingRendering` is saved and forced off, then restored on release/leave.
 */
internal class DuoClipLedger {

    private companion object {
        /** Ancestor-walk cap; a real status-bar tree is far shorter. */
        const val MAX_CHAIN = 512
    }

    private class HostEntry(
        var width: Int,
        var height: Int,
        val translation: (() -> FloatArray)?
    )

    private class Saved(
        val clipChildren: Boolean,
        val clipToPadding: Boolean,
        var refs: Int,
        var vendorOriginal: Rect?,
        val hosts: IdentityHashMap<View, Boolean>
    ) {
        /** The ancestor's effective overlapping-rendering value before the ledger forced it off. */
        var overlapSaved: Boolean = true

        /** True only while this ledger holds the ancestor forced off. */
        var overlapForced: Boolean = false
    }

    /** ancestor -> its saved flags, last vendor original and registered hosts. */
    private val saved = IdentityHashMap<ViewGroup, Saved>()

    /** host -> the ancestor chain captured at acquire, so release never needs the live tree. */
    private val chains = IdentityHashMap<View, List<ViewGroup>>()

    /** host -> its registered size and live drawing translation. */
    private val registered = IdentityHashMap<View, HostEntry>()

    /** True only while the `setClipBounds` hook is installed (or a test marked it active). */
    @Volatile
    private var hookActive = false

    /** R36-P2f F2: enabled by the runtime from P2d; every other caller leaves the flag untouched. */
    @Volatile
    private var overlapEnabled = false

    private var unhook: (() -> Unit)? = null

    /** Set by our own guarded writes so the before-hook never treats them as a vendor call. */
    private val reapplyGuard: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    /** P2d seam: turn the R36-P2f overlap force on. */
    fun enableOverlap() {
        overlapEnabled = true
    }

    /**
     * Registers [host] under every ancestor: saves and clears the clip flags, and (when the hook is
     * live) saves the ancestor's current clip rect and re-applies the extension once. Shared
     * ancestors are reference-counted by their host set.
     */
    fun acquire(host: View, width: Int, height: Int, translation: (() -> FloatArray)? = null) {
        registered[host] = HostEntry(width.coerceAtLeast(1), height.coerceAtLeast(1), translation)
        val chain = ArrayList<ViewGroup>(8)
        var parent = host.parent as? ViewGroup
        var guard = 0
        while (parent != null && guard++ < MAX_CHAIN) {
            val group = parent
            var entry = saved[group]
            if (entry == null) {
                entry = Saved(
                    group.clipChildren,
                    group.clipToPadding,
                    0,
                    if (hookActive) group.clipBounds?.let { Rect(it) } else null,
                    IdentityHashMap()
                )
                saved[group] = entry
                group.clipChildren = false
                group.clipToPadding = false
            }
            entry.hosts[host] = true
            entry.refs = entry.hosts.size
            chain += group
            applyExtension(group, entry)
            applyOverlap(group, entry)
            parent = group.parent as? ViewGroup
        }
        chains[host] = chain
    }

    /** The ring size changed: re-apply the extension from the saved vendor original. */
    fun update(host: View, width: Int, height: Int) {
        val entry = registered[host] ?: return
        entry.width = width.coerceAtLeast(1)
        entry.height = height.coerceAtLeast(1)
        val chain = chains[host] ?: return
        for (group in chain) {
            val ancestor = saved[group] ?: continue
            applyExtension(group, ancestor)
            applyOverlap(group, ancestor)
        }
    }

    /**
     * Reference-counted release. When the last host leaves an ancestor, the ledger entry is removed
     * first, the clip flags are restored, and the vendor's LAST original clip rect is written back
     * exactly (including null) through the guarded setter.
     */
    fun release(host: View) {
        val chain = chains.remove(host) ?: run {
            val fallback = ArrayList<ViewGroup>(8)
            var parent = host.parent as? ViewGroup
            var guard = 0
            while (parent != null && guard++ < MAX_CHAIN) {
                fallback += parent
                parent = parent.parent as? ViewGroup
            }
            fallback
        }
        registered.remove(host)
        for (group in chain) {
            val entry = saved[group] ?: continue
            entry.hosts.remove(host)
            if (entry.hosts.isEmpty()) {
                saved.remove(group)
                group.clipChildren = entry.clipChildren
                group.clipToPadding = entry.clipToPadding
                restoreOverlap(group, entry)
                if (hookActive) guardedSetClipBounds(group, entry.vendorOriginal)
            } else {
                entry.refs = entry.hosts.size
                applyExtension(group, entry)
                applyOverlap(group, entry)
            }
        }
    }

    /** Restores every still-saved ancestor; used by stop after the per-host releases. */
    fun clear() {
        for ((group, entry) in saved) {
            group.clipChildren = entry.clipChildren
            group.clipToPadding = entry.clipToPadding
            restoreOverlap(group, entry)
            if (hookActive) guardedSetClipBounds(group, entry.vendorOriginal)
        }
        saved.clear()
        chains.clear()
        registered.clear()
    }

    /**
     * The before-hook body. O(1) identity check FIRST: a view that is not a registered ancestor
     * returns null before any allocation. Our own guarded write is a no-op. The vendor's rect is
     * saved as the last original and never mutated; the extended copy is returned only when it
     * actually changes.
     */
    fun onVendorSetClipBounds(view: View, rect: Rect?): Rect? {
        val group = view as? ViewGroup ?: return null
        val entry = saved[group] ?: return null
        if (reapplyGuard.get() == true) return null
        if (rect == null) {
            entry.vendorOriginal = null
            return null
        }
        // Keep a COPY, but do not allocate when the vendor re-sends the same value.
        if (entry.vendorOriginal != rect) entry.vendorOriginal = Rect(rect)
        val ink = unionInk(group, entry) ?: return null
        val extended = DuoClipExtension.extend(rect, ink, 0, 0) ?: return null
        DuoProbe.clipext(view, rect, extended)
        return extended
    }

    /**
     * Installs the one `View.setClipBounds(Rect)` before-hook. On failure it logs once through [L]
     * and returns null; the ledger then never writes a clip (fail silent, stock clip untouched).
     */
    fun install(classLoader: ClassLoader): (() -> Unit)? {
        try {
            val handle = XposedHelpers.findAndHookMethod(
                "android.view.View",
                classLoader,
                "setClipBounds",
                Rect::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val view = param.thisObject as? View ?: return
                            val rect = param.args.getOrNull(0) as? Rect
                            val extended = onVendorSetClipBounds(view, rect) ?: return
                            param.args[0] = extended
                        } catch (_: Throwable) {
                        }
                    }
                }
            )
            hookActive = true
            unhook = { runCatching { handle.unhook() } }
            return { uninstall() }
        } catch (t: Throwable) {
            L.w("duo clip hook failed: ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
    }

    /** Unhooks and deactivates the clip writes. Safe when [install] never ran. */
    fun uninstall() {
        val removal = unhook
        unhook = null
        hookActive = false
        removal?.invoke()
    }

    /** Test seam: activates the clip writes without Xposed (same path as a live install). */
    fun markHookActiveForTest() {
        hookActive = true
    }

    internal fun sizeForTest(): Int = saved.size

    // ------------------------------------------------------------------------------------- internals

    private fun applyExtension(group: View, entry: Saved) {
        if (!hookActive) return
        val original = entry.vendorOriginal ?: return
        val ink = unionInk(group, entry) ?: return
        val extended = DuoClipExtension.extend(original, ink, 0, 0) ?: return
        if (group.clipBounds == extended) return
        guardedSetClipBounds(group, extended)
        DuoProbe.clipext(group, original, extended)
    }

    /**
     * Forces translucent-alpha clipping off on [group] while the registered ink overflows its box.
     * The current effective value is saved once and restored verbatim when the ink fits again.
     */
    private fun applyOverlap(group: ViewGroup, entry: Saved) {
        if (!overlapEnabled) return
        val ink = unionInk(group, entry, strict = true) ?: return
        val overflows = floor(ink[0]) < 0f ||
            floor(ink[1]) < 0f ||
            ceil(ink[2]) > group.width.toFloat() ||
            ceil(ink[3]) > group.height.toFloat()
        if (overflows) {
            if (!entry.overlapForced) {
                entry.overlapSaved = group.getHasOverlappingRendering()
                entry.overlapForced = true
                group.forceHasOverlappingRendering(false)
                DuoProbe.overlap(group, entry.overlapSaved)
            }
        } else if (entry.overlapForced) {
            restoreOverlap(group, entry)
        }
    }

    /** Writes the saved effective value back and clears the forced marker. */
    private fun restoreOverlap(group: ViewGroup, entry: Saved) {
        if (!entry.overlapForced) return
        entry.overlapForced = false
        group.forceHasOverlappingRendering(entry.overlapSaved)
    }

    /**
     * The union of every registered host's ink box in [ancestor]-local coordinates. The true min top
     * is computed as well (index 1); [DuoClipExtension] still reads only the left/right/bottom edges.
     *
     * Two modes. The default tolerant mode (D2 clip extension) skips a host whose registration or
     * ancestor offset is unknown, so the remaining hosts keep the last good union and their vendor
     * clip is still extended. [strict] mode (F2 overlap) returns `null` on any unknown geometry.
     */
    private fun unionInk(ancestor: View, entry: Saved, strict: Boolean = false): FloatArray? {
        var minLeft = Float.POSITIVE_INFINITY
        var minTop = Float.POSITIVE_INFINITY
        var maxRight = Float.NEGATIVE_INFINITY
        var maxBottom = Float.NEGATIVE_INFINITY
        var any = false
        for (host in entry.hosts.keys) {
            val hostEntry = registered[host]
            if (hostEntry == null) {
                if (strict) return null else continue
            }
            val offset = offsetTo(ancestor, host)
            if (offset == null) {
                if (strict) return null else continue
            }
            val translation = hostEntry.translation?.invoke()
            val dx = translation?.getOrNull(0) ?: 0f
            val dy = translation?.getOrNull(1) ?: 0f
            val ink = RingGeometry.inkBoxPx(hostEntry.width, hostEntry.height, dx, dy)
            minLeft = min(minLeft, ink[0] + offset[0])
            minTop = min(minTop, ink[1] + offset[1])
            maxRight = max(maxRight, ink[2] + offset[0])
            maxBottom = max(maxBottom, ink[3] + offset[1])
            any = true
        }
        if (!any) return null
        return floatArrayOf(minLeft, minTop, maxRight, maxBottom)
    }

    /** Host offset in [ancestor]-local coordinates, summing `left - parent.scrollX` up the chain. */
    private fun offsetTo(ancestor: View, host: View): IntArray? {
        var x = 0
        var y = 0
        var current: View = host
        var guard = 0
        while (current !== ancestor) {
            if (guard++ > MAX_CHAIN) return null
            val parent = current.parent as? View ?: return null
            x += current.left - parent.scrollX
            y += current.top - parent.scrollY
            current = parent
        }
        return intArrayOf(x, y)
    }

    /** Writes our own clip rect with the re-entrancy guard held, so the hook leaves it alone. */
    private fun guardedSetClipBounds(view: View, rect: Rect?) {
        val previous = reapplyGuard.get()
        reapplyGuard.set(true)
        try {
            view.clipBounds = rect
        } finally {
            reapplyGuard.set(previous)
        }
    }
}
