package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Canvas
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R31g host-in-battery gate: the adopted stock battery view is the **host**; its parent, constraints,
 * LayoutParams, position and the vendor's fake copies stay untouched.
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
 *
 * The identity set is weak; the per-frame predicate reads a volatile snapshot. [install] is
 * idempotent and fail-silent: one `L.w` line names a failed install and the module keeps working with
 * the stock bar. There is no vendor/class gate: only the exact registered views are hosts.
 *
 * The [Spec.renderer] must already carry its current block (the engine calls
 * [IosBlockView.setBlock] before the draw pass). [drawHost] measures/lays the renderer out offscreen
 * on every size change; it never inserts the renderer into a view tree and never writes LayoutParams.
 */
internal object IosV3HostGate {

    private const val VIEW_CLASS = "android.view.View"

    data class Spec(
        val view: View,
        val renderer: IosBlockView,
        val width: Int,
        val height: Int
    )

    /**
     * The map value deliberately does not reference the weak key: a `WeakHashMap<View, Spec>` would
     * keep its own key alive through `Spec.view`. The public [spec] builds the data object on demand.
     */
    private class Entry(
        val renderer: IosBlockView,
        @Volatile var width: Int,
        @Volatile var height: Int,
        @Volatile var stockEnd: Int? = null
    )

    private val entries: MutableMap<View, Entry> =
        Collections.synchronizedMap(WeakHashMap<View, Entry>())

    @Volatile
    private var snapshot: Set<View> = emptySet()

    @Volatile
    private var attempted: Boolean = false

    @Volatile
    private var installed: Boolean = false

    /** One-shot: a failing size write must not flood the log on every frame. */
    private val measureFailureLogged = AtomicBoolean(false)

    /** One-shot: a host registered while the gate is unavailable must name the reason once. */
    private val unavailableLogged = AtomicBoolean(false)

    /**
     * Registers [view] as a host. Returns false, without an entry, when the gate did not install: the
     * caller must then leave the stock bar whole instead of hiding children under an un-hooked view.
     * The warning is emitted once (`v3 host: unavailable`), never per frame.
     */
    fun register(view: View, renderer: IosBlockView, width: Int, height: Int): Boolean {
        if (!installed) {
            if (unavailableLogged.compareAndSet(false, true)) {
                runCatching { L.w("v3 host: unavailable") }
            }
            return false
        }
        synchronized(entries) {
            entries[view] = Entry(renderer, width.coerceAtLeast(1), height.coerceAtLeast(1))
            snapshot = entries.keys.toSet()
        }
        return true
    }

    /** Updates the block size without replacing the renderer or the captured stock end edge. */
    fun update(view: View, width: Int, height: Int) {
        synchronized(entries) {
            val entry = entries[view] ?: return
            entry.width = width.coerceAtLeast(1)
            entry.height = height.coerceAtLeast(1)
        }
    }

    fun unregister(view: View) {
        synchronized(entries) {
            entries.remove(view)
            snapshot = entries.keys.toSet()
        }
    }

    /** Test isolation: forget every host, its stock end edge and the recorded install state. */
    fun clear() {
        synchronized(entries) {
            entries.clear()
            snapshot = emptySet()
        }
        attempted = false
        installed = false
        unavailableLogged.set(false)
    }

    fun spec(view: View): Spec? = synchronized(entries) {
        entries[view]?.let { Spec(view, it.renderer, it.width, it.height) }
    }

    fun isHost(view: View): Boolean = snapshot.contains(view)

    /** The parent's stock right edge captured by the last layout rewrite, or null before one. */
    fun stockEnd(view: View): Int? = synchronized(entries) { entries[view]?.stockEnd }

    /**
     * Pure measure policy shared by the Xposed hook and the in-process test fake: the block size, or
     * null for a non-host. Registered sizes are coerced to at least 1, so this never returns 0.
     */
    fun measureSize(view: View): IntArray? {
        if (!snapshot.contains(view)) return null
        val spec = spec(view) ?: return null
        return intArrayOf(spec.width, spec.height)
    }

    /**
     * Pure layout policy: rewrites `(l,t,r,b)` to `(r-width, t + (b-t-height)/2, r, newTop+height)` so
     * the stock end edge is preserved and the host grows to the left. Returns null for a non-host.
     */
    fun rewriteLayout(view: View, left: Int, top: Int, right: Int, bottom: Int): IntArray? =
        synchronized(entries) {
            val entry = entries[view] ?: return null
            entry.stockEnd = right
            val width = entry.width
            val height = entry.height
            val newTop = top + (bottom - top - height) / 2
            intArrayOf(right - width, newTop, right, newTop + height)
        }

    /**
     * Pure draw policy: skips the stock view and draws the renderer into [canvas]. Returns false for a
     * non-host (stock draw stays) or when the offscreen measure/layout fails.
     */
    fun drawHost(view: View, canvas: Canvas): Boolean {
        val spec = spec(view) ?: return false
        val renderer = spec.renderer
        val prepared = runCatching {
            if (renderer.measuredWidth != spec.width || renderer.measuredHeight != spec.height) {
                renderer.measure(exactly(spec.width), exactly(spec.height))
            }
            if (renderer.width != spec.width || renderer.height != spec.height) {
                renderer.layout(0, 0, spec.width, spec.height)
            }
        }.isSuccess
        if (!prepared) return false
        renderer.renderDirect(canvas, spec.width, spec.height)
        return true
    }

    /** True when all three hooks installed in this process. */
    fun installedForTest(): Boolean = installed

    /**
     * Exercises the policy without Xposed; [clear] resets it. Marking also consumes the install attempt
     * so a later [install] under Robolectric cannot overwrite the seam with a failed Xposed attempt
     * (engine tests mark in setup and then call `start()`).
     */
    fun markInstalledForTest() {
        attempted = true
        installed = true
    }

    /**
     * Installs the measure, layout and draw hooks once. They are one unit: a failure removes whatever
     * installed and leaves the stock bar, with exactly one warning naming the failure class.
     */
    @Synchronized
    fun install(classLoader: ClassLoader) {
        if (attempted) return
        attempted = true
        val unhooks = ArrayList<XC_MethodHook.Unhook>(3)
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
            installed = true
        } catch (t: Throwable) {
            installed = false
            unhooks.forEach { runCatching { it.unhook() } }
            runCatching { L.w("v3 host gate: install failed ${t.javaClass.simpleName}") }
        }
    }

    private fun measureHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            val size = measureSize(view) ?: return
            val applied = runCatching {
                XposedHelpers.callMethod(view, "setMeasuredDimension", size[0], size[1])
            }
            if (applied.isFailure) {
                // Let the original measure run: a failed size write must not skip measure or leave a
                // host whose measured size the proof would then read as a false success.
                if (measureFailureLogged.compareAndSet(false, true)) {
                    runCatching {
                        L.w(
                            "v3 host gate: setMeasuredDimension failed " +
                                "${applied.exceptionOrNull()?.javaClass?.simpleName}"
                        )
                    }
                }
                return
            }
            // Skip the original measure so the parent's measure pass cannot restore a size.
            param.result = null
        }
    }

    private fun layoutHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            val args = param.args
            if (args.size < 4) return
            val left = args[0] as? Int ?: return
            val top = args[1] as? Int ?: return
            val right = args[2] as? Int ?: return
            val bottom = args[3] as? Int ?: return
            val edges = rewriteLayout(view, left, top, right, bottom) ?: return
            args[0] = edges[0]
            args[1] = edges[1]
            args[2] = edges[2]
            args[3] = edges[3]
        }
    }

    private fun drawHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            val canvas = param.args.getOrNull(0) as? Canvas ?: return
            val handled = runCatching { drawHost(view, canvas) }.getOrDefault(false)
            if (handled) param.result = null
        }
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
}
