package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Canvas
import android.view.View

/**
 * R31g iOS host-in-battery gate. This is now the thin compatibility facade over one
 * [HostGateRegistry]; the process hooks and the per-mode pointer live in [HostGateRuntime].
 *
 * The semantics are unchanged:
 *
 * - `measure(int,int)` before: set the measured size to the block size and skip the original measure.
 *   The size is never 0 (a 0 would mean `MATCH_CONSTRAINT` in a `ConstraintLayout`).
 * - `layout(l,t,r,b)` before: rewrite the bounds so the host keeps the parent's stock **end** edge
 *   (`r`) and grows left to `r - width`, vertically centred. The original layout then runs, so the
 *   host's own transforms/animations still apply.
 * - `draw(Canvas)` before: skip the stock battery (and its children) and draw [Spec.renderer] directly
 *   into the host canvas at the block size. The parent's transform/alpha applies to that canvas.
 * - `ViewGroup.dispatchDraw(Canvas)` before: the same draw for a WILL_NOT_DRAW host. Register also
 *   clears WILL_NOT_DRAW for the hosted lifetime; `unregister`/`clear` restore the exact saved flag.
 *
 * The identity set is weak; the per-frame predicate reads a volatile snapshot. [install] is
 * idempotent and fail-silent: one `L.w` line names a failed install and the module keeps working with
 * the stock bar. There is no vendor/class gate: only the exact registered views are hosts.
 *
 * iOS calls [activate] before any registration (from `IosV3Runtime.start`). A direct [register] while
 * no mode is active publishes this facade's registry (test/legacy compatibility).
 */
internal object IosV3HostGate {

    /** The label used when a caller (a test seam) does not name the surface. */
    private const val DEFAULT_LABEL = "-"

    private val iosGate = HostGateRegistry()

    data class Spec(
        val view: View,
        val renderer: IosBlockView,
        val width: Int,
        val height: Int
    )

    /**
     * Registers [view] as an iOS host. Returns false, without an entry, when the gate did not install:
     * the caller must then leave the stock bar whole instead of hiding children under an un-hooked
     * view. A direct registration with no active mode publishes [iosGate], so legacy/test callers keep
     * working without an explicit [activate].
     */
    fun register(
        view: View,
        renderer: IosBlockView,
        width: Int,
        height: Int,
        label: String = DEFAULT_LABEL
    ): Boolean {
        val registered = iosGate.register(view, renderer, width, height, label)
        if (registered && HostGateRuntime.active == null) {
            HostGateRuntime.activate(iosGate)
        }
        return registered
    }

    /**
     * Updates the block size and (when given) the surface label without replacing the renderer or the
     * captured stock end edge.
     */
    fun update(view: View, width: Int, height: Int, label: String? = null) {
        iosGate.update(view, width, height, label)
    }

    fun unregister(view: View) {
        iosGate.unregister(view)
    }

    /** Test isolation: forget every host, restore its WILL_NOT_DRAW and reset the install state. */
    fun clear() {
        iosGate.clear()
        HostGateRuntime.resetForTest()
    }

    /** The number of real host draws recorded through a hook for [view] (0 for a non-host). */
    fun drawCalls(view: View): Int = iosGate.drawCalls(view)

    /** The last real host draw size `[width, height]`, or null before the first draw. */
    fun lastDrawSize(view: View): IntArray? = iosGate.lastDrawSize(view)

    /**
     * R41: the last-draw evidence (label/time/calls) for [view], or null when it is not a host. The
     * time is the host's own `SystemClock.elapsedRealtime()` stamp, preferred over a child-view scan.
     */
    fun drawEvidence(view: View): HostGateRegistry.DrawEvidence? = iosGate.drawEvidence(view)

    fun spec(view: View): Spec? {
        val spec = iosGate.spec(view) ?: return null
        val renderer = spec.renderer as? IosBlockView ?: return null
        return Spec(spec.view, renderer, spec.width, spec.height)
    }

    fun isHost(view: View): Boolean = iosGate.isHost(view)

    /** The number of registered hosts; a stopped runtime must leave this at zero. */
    fun count(): Int = iosGate.count()

    /** True when no host is registered; a stopped runtime must leave this true. */
    fun isEmpty(): Boolean = iosGate.isEmpty()

    /** The parent's stock right edge captured by the last layout rewrite, or null before one. */
    fun stockEnd(view: View): Int? = iosGate.stockEnd(view)

    /** Pure measure policy: the block size, or null for a non-host. */
    fun measureSize(view: View): IntArray? = iosGate.measureSize(view)

    /** Pure layout policy: keeps the stock end edge and centres vertically. Null for a non-host. */
    fun rewriteLayout(view: View, left: Int, top: Int, right: Int, bottom: Int): IntArray? =
        iosGate.rewriteLayout(view, left, top, right, bottom)

    /** Pure draw policy; [drawViaHook] records the real draw. */
    fun drawHost(view: View, canvas: Canvas): Boolean = iosGate.drawHost(view, canvas)

    /** Draws the host and records that a real draw happened. */
    fun drawViaHook(view: View, canvas: Canvas): Boolean = iosGate.drawViaHook(view, canvas)

    /** True when all four hooks installed in this process. */
    fun installedForTest(): Boolean = iosGate.installedForTest()

    /**
     * Exercises the policy without Xposed; [clear] resets it. Marking also consumes the install
     * attempt so a later [install] under Robolectric cannot overwrite the seam with a failed Xposed
     * attempt (engine tests mark in setup and then call `start()`).
     */
    fun markInstalledForTest() {
        HostGateRuntime.markInstalledForTest()
        iosGate.markInstalledForTest()
    }

    /**
     * Installs the measure, layout, draw and ViewGroup.dispatchDraw hooks once through
     * [HostGateRuntime]. They are one unit: a failure removes whatever installed and leaves the stock
     * bar, with exactly one warning naming the failure class.
     */
    fun install(classLoader: ClassLoader) {
        HostGateRuntime.install(classLoader)
    }

    /** Points the process hooks at this iOS registry; called by `IosV3Runtime.start`. */
    fun activate() {
        HostGateRuntime.activate(iosGate)
    }

    /** Leaves iOS only if this registry is still the active one; called by `IosV3Runtime.stop`. */
    fun deactivate() {
        HostGateRuntime.deactivate(iosGate)
    }
}
