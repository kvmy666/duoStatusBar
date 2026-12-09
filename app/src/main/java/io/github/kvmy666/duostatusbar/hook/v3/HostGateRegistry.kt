package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.diag.HostFacts
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The renderer a host draws instead of its stock content. The gate owns the identity set, the measured
 * size and the layout rewrite; the renderer only paints into the host canvas at that size. It is not
 * clipped by the gate: an iOS renderer keeps its own clip so its pixels stay byte-identical.
 */
internal interface HostRenderer {
    fun draw(canvas: Canvas, width: Int, height: Int)
}

/**
 * Optional per-host layout policy. The default ([HostPlacements.IOS], used when none is registered)
 * is the historical iOS formula: keep the parent's stock right edge and grow left, vertically centred.
 * A mode that needs a different anchor (Duo's row-end + `offsetX` seat) registers its own policy, so
 * the iOS registrations stay byte-identical.
 */
internal fun interface HostPlacement {
    /** Recomputes the host bounds `(l,t,r,b)` for the vendor's `(left,top,right,bottom)`. */
    fun edges(
        host: View,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        width: Int,
        height: Int
    ): IntArray
}

internal object HostPlacements {

    /** The exact historical formula: `(r-width, t+(b-t-height)/2, r, newTop+height)`. */
    val IOS = HostPlacement { _, _, top, right, bottom, width, height ->
        val newTop = top + (bottom - top - height) / 2
        intArrayOf(right - width, newTop, right, newTop + height)
    }
}

/**
 * R43: a read-only per-host snapshot for the draw probe. The counters are the lock-free hook counters;
 * [rendererDrawn] is the existing [HostGateRegistry.drawCalls]; the host flags are read from the live
 * view at dump time so a probe line shows the host's current drawing properties, not registration time.
 */
internal data class HostProbe(
    val label: String,
    val drawHookEntered: Int,
    val dispatchDrawHookEntered: Int,
    val rendererDrawn: Int,
    val willNotDraw: Boolean,
    val layerType: Int,
    val hardwareAccelerated: Boolean,
    val width: Int,
    val height: Int
)

/**
 * Host-in-battery gate, now one instance per mode. The adopted stock battery view is the **host**; its
 * parent, constraints, LayoutParams, position and the vendor's fake copies stay untouched.
 *
 * For exactly the registered identities:
 *
 * - `measure(int,int)` before: set the measured size to the block size and skip the original measure.
 *   The size is never 0 (a 0 would mean `MATCH_CONSTRAINT` in a `ConstraintLayout`).
 * - `layout(l,t,r,b)` before: rewrite the bounds so the host keeps the parent's stock **end** edge
 *   (`r`) and grows left to `r - width`, vertically centred. The original layout then runs, so the
 *   host's own transforms/animations still apply.
 * - `draw(Canvas)` before: skip the stock battery (and its children) and draw [Spec.renderer] directly
 *   into the host canvas at the block size. The parent's transform/alpha applies to that canvas.
 * - `ViewGroup.dispatchDraw(Canvas)` before: the same draw for a WILL_NOT_DRAW host. A vendor battery
 *   is a `ViewGroup`; when the hardware renderer skips `View.draw` (the `PFLAG_SKIP_DRAW` path) the
 *   children are dispatched through `ViewGroup.dispatchDraw` and the `View.draw` hook never runs. This
 *   hook is what turns the historically blank host into the block. Register also clears WILL_NOT_DRAW
 *   for the hosted lifetime so the normal `View.draw` chain runs; `unregister`/`clear` restore the
 *   exact saved flag, because it is the vendor's own drawing property.
 *
 * The identity set is weak; the per-frame predicate reads a volatile snapshot. A registry is usable
 * when [HostGateRuntime] installed the process hooks or a test marked it installed. There is no
 * vendor/class gate: only the exact registered views are hosts.
 *
 * The [Spec.renderer] must already carry its current block. [drawHost] measures/lays a `View`
 * renderer out offscreen on every size change; it never inserts the renderer into a view tree and
 * never writes LayoutParams. It stays pure (no counters); the hooks call [drawViaHook], which records
 * the real draw.
 */
internal class HostGateRegistry {

    /** The label used when a caller (a test seam) does not name the surface. */
    private companion object {
        const val DEFAULT_LABEL = "-"

        /** The same report-line bound as `DuoHideProof`/`BarTintDiag`; a long label cannot grow it. */
        const val MAX_PROOF_LINE = 240
    }

    data class Spec(
        val view: View,
        val renderer: HostRenderer,
        val width: Int,
        val height: Int
    )

    /**
     * The map value deliberately does not reference the weak key: a `WeakHashMap<View, Spec>` would
     * keep its own key alive through `Spec.view`. The public [spec] builds the data object on demand.
     */
    private class Entry(
        val renderer: HostRenderer,
        @Volatile var width: Int,
        @Volatile var height: Int,
        @Volatile var label: String,
        /** The vendor's own WILL_NOT_DRAW value, restored exactly on unregister/clear. */
        val savedWillNotDraw: Boolean,
        /** Optional non-iOS anchor; null keeps [HostPlacements.IOS]. */
        @Volatile var placement: HostPlacement? = null,
        @Volatile var stockEnd: Int? = null,
        @Volatile var drawCalls: Int = 0,
        @Volatile var lastDrawWidth: Int = 0,
        @Volatile var lastDrawHeight: Int = 0,
        /** R41: the elapsedRealtime of the last real draw, stamped once per draw under the lock. */
        @Volatile var lastDrawElapsedMs: Long = 0L,
        @Volatile var drawLogged: Boolean = false,
        /** R43: lock-free draw-probe counters, incremented on the real hook path only. */
        val drawHookEntered: AtomicInteger = AtomicInteger(0),
        val dispatchDrawHookEntered: AtomicInteger = AtomicInteger(0)
    )

    private val entries: MutableMap<View, Entry> =
        Collections.synchronizedMap(WeakHashMap<View, Entry>())

    @Volatile
    private var snapshot: Set<View> = emptySet()

    /**
     * R43: the lock-free hot-path index for the probe counters. It is rebuilt (never mutated) whenever
     * [entries]/[snapshot] change, so a host lookup is one volatile read plus one identity-map get and
     * the counters are the lock-free [AtomicInteger]s on the [Entry].
     */
    @Volatile
    private var probeIndex: Map<View, Entry> = emptyMap()

    /** Availability seam for tests; production install state lives in [HostGateRuntime]. */
    @Volatile
    private var markedInstalled: Boolean = false

    /** One-shot: a failing size write must not flood the log on every frame. */
    private val measureFailureLogged = AtomicBoolean(false)

    /** One-shot: a host registered while the gate is unavailable must name the reason once. */
    private val unavailableLogged = AtomicBoolean(false)

    /** True when the process hooks are installed or this registry was marked usable by a test. */
    fun available(): Boolean = HostGateRuntime.installed || markedInstalled

    /**
     * Registers [view] as a host. Returns false, without an entry, when the gate is unavailable: the
     * caller must then leave the stock bar whole instead of hiding children under an un-hooked view.
     * The warning is emitted once (`v3 host: unavailable`), never per frame.
     */
    fun register(
        view: View,
        renderer: HostRenderer,
        width: Int,
        height: Int,
        label: String = DEFAULT_LABEL,
        placement: HostPlacement? = null
    ): Boolean {
        if (!available()) {
            if (unavailableLogged.compareAndSet(false, true)) {
                StageTrace.stop("host_gate", "unavailable", view)
                runCatching { L.w("v3 host: unavailable") }
            }
            return false
        }
        synchronized(entries) {
            // A re-register of the same host keeps the original vendor flag; replacing an entry that
            // already cleared WILL_NOT_DRAW must not save `false` as the value to restore.
            val savedWillNotDraw = entries[view]?.savedWillNotDraw ?: view.willNotDraw()
            val existing = entries[view]
            if (existing != null && existing.renderer === renderer) {
                // R41-C U6: one host per row instance. A re-attach on the same row re-registers the
                // same view+renderer, so keep the Entry (and its stockEnd/draw proof) and only refresh
                // the size/label/placement; replacing it would reset the draw counter every churn.
                existing.width = width.coerceAtLeast(1)
                existing.height = height.coerceAtLeast(1)
                existing.label = label
                existing.placement = placement ?: existing.placement
            } else {
                entries[view] = Entry(
                    renderer,
                    width.coerceAtLeast(1),
                    height.coerceAtLeast(1),
                    label,
                    savedWillNotDraw,
                    placement = placement ?: existing?.placement
                )
            }
            snapshot = entries.keys.toSet()
            probeIndex = IdentityHashMap(entries)
            runCatching { view.setWillNotDraw(false) }
        }
        StageTrace.clear("duo_host_gate")
        StageTrace.clear("host_gate")
        return true
    }

    /**
     * Updates the block size and (when given) the surface label without replacing the renderer or the
     * captured stock end edge.
     */
    fun update(view: View, width: Int, height: Int, label: String? = null) {
        synchronized(entries) {
            val entry = entries[view] ?: return
            entry.width = width.coerceAtLeast(1)
            entry.height = height.coerceAtLeast(1)
            if (label != null) entry.label = label
        }
    }

    fun unregister(view: View) {
        val removed = synchronized(entries) {
            val previous = entries.remove(view)
            snapshot = entries.keys.toSet()
            probeIndex = IdentityHashMap(entries)
            previous
        }
        // Restore the vendor's drawing property exactly; this is never our state to keep.
        if (removed != null) runCatching { view.setWillNotDraw(removed.savedWillNotDraw) }
    }

    /** Test isolation: forget every host, restore its WILL_NOT_DRAW and reset this registry's seams. */
    fun clear() {
        val restore = synchronized(entries) {
            val values = entries.map { it.key to it.value.savedWillNotDraw }
            entries.clear()
            snapshot = emptySet()
            probeIndex = emptyMap()
            values
        }
        restore.forEach { (view, flag) -> runCatching { view.setWillNotDraw(flag) } }
        markedInstalled = false
        unavailableLogged.set(false)
        measureFailureLogged.set(false)
    }

    /** The number of real host draws recorded through a hook for [view] (0 for a non-host). */
    fun drawCalls(view: View): Int = synchronized(entries) { entries[view]?.drawCalls ?: 0 }

    /** The last real host draw size `[width, height]`, or null before the first draw. */
    fun lastDrawSize(view: View): IntArray? = synchronized(entries) {
        val entry = entries[view] ?: return null
        if (entry.drawCalls <= 0) null else intArrayOf(entry.lastDrawWidth, entry.lastDrawHeight)
    }

    /**
     * R41: a read-only snapshot of one host's draw evidence (label, last-draw time and call count),
     * copied out under the entries lock so a caller can compute an age without holding the registry.
     * Null when [view] is not a host; `lastDrawElapsedMs` is 0 before the first real draw.
     */
    internal data class DrawEvidence(
        val label: String,
        val lastDrawElapsedMs: Long,
        val drawCalls: Int
    )

    /** The draw evidence for [view], or null when it is not a registered host. */
    fun drawEvidence(view: View): DrawEvidence? = synchronized(entries) {
        val entry = entries[view] ?: return null
        DrawEvidence(entry.label, entry.lastDrawElapsedMs, entry.drawCalls)
    }

    /**
     * R43: one read-only [HostProbe] per registered host, built at dump time under the entries lock so
     * the live view flags and the counter values belong to the same host generation. Never called from
     * a frame; a per-host count is the only work.
     */
    internal fun probes(): List<HostProbe> = synchronized(entries) {
        entries.map { (view, entry) ->
            HostProbe(
                label = entry.label,
                drawHookEntered = entry.drawHookEntered.get(),
                dispatchDrawHookEntered = entry.dispatchDrawHookEntered.get(),
                rendererDrawn = entry.drawCalls,
                willNotDraw = runCatching { view.willNotDraw() }.getOrDefault(false),
                layerType = runCatching { view.layerType }.getOrDefault(View.LAYER_TYPE_NONE),
                hardwareAccelerated = runCatching { view.isHardwareAccelerated }
                    .getOrDefault(false),
                width = view.width,
                height = view.height
            )
        }
    }

    fun spec(view: View): Spec? = synchronized(entries) {
        entries[view]?.let { Spec(view, it.renderer, it.width, it.height) }
    }

    fun isHost(view: View): Boolean = snapshot.contains(view)

    /** The number of registered hosts. Additive diagnostics/teardown seam. */
    fun count(): Int = synchronized(entries) { entries.size }

    /** True when no host is registered. Additive diagnostics/teardown seam. */
    fun isEmpty(): Boolean = synchronized(entries) { entries.isEmpty() }

    /** The parent's stock right edge captured by the last layout rewrite, or null before one. */
    fun stockEnd(view: View): Int? = synchronized(entries) { entries[view]?.stockEnd }

    /**
     * Pure measure policy shared by the Xposed hook and the in-process test fake: the block size, or
     * null for a non-host. The volatile identity check returns before any lock. Registered sizes are
     * coerced to at least 1, so this never returns 0.
     */
    fun measureSize(view: View): IntArray? {
        if (!snapshot.contains(view)) return null
        val spec = spec(view) ?: return null
        return intArrayOf(spec.width, spec.height)
    }

    /**
     * Pure layout policy: rewrites `(l,t,r,b)` using the registered [HostPlacement] (or the exact
     * historical iOS formula when none was registered). Returns null for a non-host; the volatile
     * identity check returns before the lock.
     */
    fun rewriteLayout(view: View, left: Int, top: Int, right: Int, bottom: Int): IntArray? {
        if (!snapshot.contains(view)) return null
        return synchronized(entries) {
            val entry = entries[view] ?: return null
            entry.stockEnd = right
            val width = entry.width
            val height = entry.height
            val placement = entry.placement ?: HostPlacements.IOS
            placement.edges(view, left, top, right, bottom, width, height)
        }
    }

    /**
     * Pure draw policy: skips the stock view and draws the renderer into [canvas]. Returns false for a
     * non-host (stock draw stays) or when the offscreen measure/layout fails. The volatile identity
     * check returns before the lock. It intentionally does not touch the draw counter, so policy tests
     * remain pure; the hooks use [drawViaHook].
     */
    fun drawHost(view: View, canvas: Canvas): Boolean {
        if (!snapshot.contains(view)) return false
        val spec = spec(view) ?: return false
        val renderer = spec.renderer
        val prepared = runCatching {
            // A View renderer keeps its historical offscreen measure/layout. A non-View renderer only
            // receives the canvas and the registered size.
            if (renderer is View) {
                if (renderer.measuredWidth != spec.width || renderer.measuredHeight != spec.height) {
                    renderer.measure(exactly(spec.width), exactly(spec.height))
                }
                if (renderer.width != spec.width || renderer.height != spec.height) {
                    renderer.layout(0, 0, spec.width, spec.height)
                }
            }
        }.isSuccess
        if (!prepared) return false
        renderer.draw(canvas, spec.width, spec.height)
        return true
    }

    /**
     * Draws the host and records that a real draw happened. The `View.draw` and
     * `ViewGroup.dispatchDraw` hooks and the in-process test doubles that mirror them call this, so
     * `drawCalls` is evidence of an actual draw, never of registration. The first successful draw per
     * registration emits exactly one `v3 host draw:` line.
     *
     * R43: the entry is counted for a registered host before the draw, split by the hook that ran
     * ([viaDispatch] = the `ViewGroup.dispatchDraw` path). A non-host returns immediately with no
     * counter change, exactly like the old `drawHost` early return; the draw/hide/skip result is
     * unchanged and the counters are lock-free.
     */
    fun drawViaHook(view: View, canvas: Canvas, viaDispatch: Boolean = false): Boolean {
        val entry = probeIndex[view] ?: return false
        if (viaDispatch) {
            entry.dispatchDrawHookEntered.incrementAndGet()
        } else {
            entry.drawHookEntered.incrementAndGet()
        }
        val handled = runCatching { drawHost(view, canvas) }.getOrDefault(false)
        if (handled) recordDraw(view)
        return handled
    }

    private fun recordDraw(view: View) {
        val first = synchronized(entries) {
            val entry = entries[view] ?: return
            entry.drawCalls += 1
            entry.lastDrawWidth = entry.width
            entry.lastDrawHeight = entry.height
            // One clock read per real draw, inside the same block; no allocation is added to the path.
            entry.lastDrawElapsedMs = SystemClock.elapsedRealtime()
            if (entry.drawCalls == 1 && !entry.drawLogged) {
                entry.drawLogged = true
                "v3 host draw: surface=${entry.label} calls=1 " +
                    "lastPx=${entry.lastDrawWidth}x${entry.lastDrawHeight}" to entry.label
            } else {
                null
            }
        } ?: return
        runCatching { L.i(first.first) }
        // B4: the proof reads the host's live geometry outside the registry lock. It is built only on
        // the first draw and only for a non-Duo host, so no per-frame work and no Duo log change.
        val proof = runCatching { hostDrawProof(view, first.second) }.getOrNull()
        if (proof != null) runCatching { L.i(proof) }
    }

    /**
     * R37 B4: the first-draw proof for a non-Duo host. [HostFacts.viewToken] on the parent keeps the
     * line to a class/id token; the method is pure and bounded (no locks, no tree walk).
     */
    internal fun hostDrawProof(view: View, label: String): String? {
        if (label.startsWith("duo")) return null
        val location = IntArray(2)
        runCatching { view.getLocationInWindow(location) }
        val globalVisible = runCatching {
            view.getGlobalVisibleRect(android.graphics.Rect())
        }.getOrDefault(false)
        val alpha = String.format(Locale.US, "%.2f", view.alpha)
        val parent = HostFacts.viewToken(view.parent as? View)
        val line = "v3 host draw proof: surface=$label at=${location[0]},${location[1]} " +
            "bounds=${view.left},${view.top},${view.right},${view.bottom} " +
            "size=${view.width}x${view.height} globalVisible=$globalVisible alpha=$alpha " +
            "vis=${view.visibility} windowVis=${view.windowVisibility} " +
            "attached=${view.isAttachedToWindow} parent=$parent"
        return if (line.length <= MAX_PROOF_LINE) line else line.take(MAX_PROOF_LINE)
    }

    /** Records a failed size write once; the hook then lets the original measure run. */
    internal fun noteMeasureFailure(error: Throwable?) {
        if (measureFailureLogged.compareAndSet(false, true)) {
            StageTrace.stop("host_gate", "measure_failed")
            L.stack("HostGateRegistry.measure", error)
            runCatching {
                L.w(
                    "v3 host gate: setMeasuredDimension failed " +
                        "${error?.javaClass?.simpleName}"
                )
            }
        }
    }

    /** True when the process hooks are installed or this registry was marked usable by a test. */
    fun installedForTest(): Boolean = available()

    /** Marks this registry usable without Xposed; [clear] resets it. */
    fun markInstalledForTest() {
        markedInstalled = true
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
}

/**
 * The process-wide hook owner. The four `View`/`ViewGroup` hooks are installed once and dispatch
 * through one volatile pointer to the active mode's [HostGateRegistry]. An inactive or unknown
 * identity is an O(1) early return, so a Duo host never runs an iOS lookup and vice versa.
 */
internal object HostGateRuntime {

    private const val VIEW_CLASS = "android.view.View"
    private const val VIEW_GROUP_CLASS = "android.view.ViewGroup"

    @Volatile
    var active: HostGateRegistry? = null

    @Volatile
    private var attempted: Boolean = false

    @Volatile
    var installed: Boolean = false
        private set

    fun activate(registry: HostGateRegistry) {
        active = registry
    }

    fun deactivate(registry: HostGateRegistry) {
        if (active === registry) active = null
    }

    /** Test seam: mark the hooks installed and consume the install attempt, as the legacy gate did. */
    fun markInstalledForTest() {
        attempted = true
        installed = true
    }

    /** Test seam: forget the hooks, the active pointer and the install attempt. */
    fun resetForTest() {
        attempted = false
        installed = false
        active = null
    }

    /**
     * Installs the measure, layout, draw and ViewGroup.dispatchDraw hooks once. They are one unit: a
     * failure removes whatever installed and leaves the stock bar, with exactly one warning naming the
     * failure class. The dispatchDraw hook is the path a WILL_NOT_DRAW ViewGroup host actually uses.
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
            StageTrace.stop("host_gate", "install_failed")
            L.stack("HostGateRuntime.install", t)
            runCatching { L.w("v3 host gate: install failed ${t.javaClass.simpleName}") }
        }
    }

    private fun measureDispatch(registry: HostGateRegistry, view: View): IntArray? =
        registry.measureSize(view)

    private fun layoutDispatch(
        registry: HostGateRegistry,
        view: View,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): IntArray? = registry.rewriteLayout(view, left, top, right, bottom)

    private fun drawDispatch(
        registry: HostGateRegistry,
        view: View,
        canvas: Canvas,
        viaDispatch: Boolean = false
    ): Boolean = registry.drawViaHook(view, canvas, viaDispatch)

    /** Test seam: the active registry's measure policy, or null when no mode is active. */
    internal fun measureForTest(view: View): IntArray? = active?.let { measureDispatch(it, view) }

    /** Test seam: the active registry's layout policy, or null when no mode is active. */
    internal fun layoutForTest(view: View, left: Int, top: Int, right: Int, bottom: Int): IntArray? =
        active?.let { layoutDispatch(it, view, left, top, right, bottom) }

    /** Test seam: the active registry's draw policy, or false when no mode is active. */
    internal fun drawForTest(view: View, canvas: Canvas): Boolean =
        active?.let { drawDispatch(it, view, canvas) } ?: false

    private fun measureHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            // One volatile read; an inactive mode pays nothing else. An unknown identity returns
            // from the registry's O(1) snapshot check.
            val registry = active ?: return
            val view = param.thisObject as? View ?: return
            val size = measureDispatch(registry, view) ?: return
            val applied = runCatching {
                XposedHelpers.callMethod(view, "setMeasuredDimension", size[0], size[1])
            }
            if (applied.isFailure) {
                // Let the original measure run: a failed size write must not skip measure or leave a
                // host whose measured size the proof would then read as a false success.
                registry.noteMeasureFailure(applied.exceptionOrNull())
                return
            }
            // Skip the original measure so the parent's measure pass cannot restore a size.
            param.result = null
        }
    }

    private fun layoutHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val registry = active ?: return
            val view = param.thisObject as? View ?: return
            val args = param.args
            if (args.size < 4) return
            val left = args[0] as? Int ?: return
            val top = args[1] as? Int ?: return
            val right = args[2] as? Int ?: return
            val bottom = args[3] as? Int ?: return
            val edges = layoutDispatch(registry, view, left, top, right, bottom) ?: return
            args[0] = edges[0]
            args[1] = edges[1]
            args[2] = edges[2]
            args[3] = edges[3]
        }
    }

    private fun drawHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val registry = active ?: return
            val view = param.thisObject as? View ?: return
            val canvas = param.args.getOrNull(0) as? Canvas ?: return
            val handled = drawDispatch(registry, view, canvas)
            if (handled) param.result = null
        }
    }

    /**
     * The WILL_NOT_DRAW ViewGroup path: the renderer would otherwise never run because the hardware
     * renderer jumps straight to `ViewGroup.dispatchDraw`. Skipping the original with `result = null`
     * also skips the stock children, exactly like the `View.draw` hook.
     */
    private fun dispatchHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val registry = active ?: return
            val view = param.thisObject as? ViewGroup ?: return
            val canvas = param.args.getOrNull(0) as? Canvas ?: return
            val handled = drawDispatch(registry, view, canvas, viaDispatch = true)
            if (handled) param.result = null
        }
    }
}
