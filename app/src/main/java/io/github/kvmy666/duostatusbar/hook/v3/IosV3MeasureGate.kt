package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R31b fix 2 / R31c fix 1: a generic View-level measure **and layout** suppression for exactly the
 * identity set of held views.
 *
 * Writing `LayoutParams.width = 0` is not a 0x0 hold: `ConstraintLayout` reads 0 as
 * `MATCH_CONSTRAINT` and measures the child at its parent's size, so the QS battery kept measuring
 * 86x56 (`phone-r31/m.txt:8175`, `crash.txt:277-330`). This gate installs an Xposed before-hook on
 * the final `android.view.View.measure(int, int)` and replaces the measured size with 0x0 for the
 * exact registered identities, then skips the original measurement. It is a generic rule with no
 * brand, vendor or class gate: every UI is treated the same.
 *
 * R31c fix 1: the measure hook alone is not enough. Build 123 still logged
 * `state=failed reason=not_zero ... widthBefore=86 heightBefore=56` in
 * `ConstraintLayout#quick_qs_status_icons` (`phone-r31b/m.txt:4148,:5878`): after measuring,
 * `ConstraintLayout.onLayout` calls `child.layout(x, y, x + widget.w, y + widget.h)` with its solver
 * size, which restores the nonzero frame regardless of what `measure` reported
 * (`.pm/STATUS.md:197`). A second before-hook on `android.view.View.layout(int,int,int,int)` rewrites
 * the bounds to `(l, t, l, t)` for the same identity set and then lets the original layout run. Measure,
 * layout and `IosV3DrawGate` together hold the identity at 0x0 in all three phases.
 *
 * The identity set is weak and synchronized; [shouldZero] reads a volatile snapshot so the per-frame
 * path does not take the lock (the same pattern as [IosV3DrawGate]). [install] is idempotent and
 * fail-silent: a failed install is one `L.w` line and the rest of the module keeps working. If the
 * layout hook cannot install, the measure hook is removed too, so the hold fails its proof (nonzero
 * size -> no block) instead of half-hiding.
 */
internal object IosV3MeasureGate {

    private const val VIEW_CLASS = "android.view.View"

    private val identities: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    @Volatile
    private var snapshot: Set<View> = emptySet()

    @Volatile
    private var attempted: Boolean = false

    @Volatile
    private var installed: Boolean = false

    /** One-shot: a failing `setMeasuredDimension` call must not flood the log on every frame. */
    private val zeroCallFailureLogged = AtomicBoolean(false)

    fun register(views: Collection<View>) {
        synchronized(identities) {
            identities.addAll(views)
            snapshot = identities.toSet()
        }
    }

    fun unregister(views: Collection<View>) {
        synchronized(identities) {
            views.forEach { identities.remove(it) }
            snapshot = identities.toSet()
        }
    }

    /** Test isolation: forget every identity and the recorded install state. */
    fun clear() {
        synchronized(identities) {
            identities.clear()
            snapshot = emptySet()
        }
        // Reset both gates so a later test/reinstall can install again (test isolation).
        attempted = false
        installed = false
    }

    /** The single identity predicate shared by the Xposed hook and the tests. */
    fun shouldZero(view: View): Boolean = snapshot.contains(view)

    /** True when both the `measure` and `layout` hooks installed in this process. */
    fun installedForTest(): Boolean = installed

    /** Exercises the policy without Xposed; [clear] resets it. */
    fun markInstalledForTest() {
        installed = true
    }

    /**
     * Installs the measure and layout hooks once. Every failure is contained: the module continues
     * with the draw gate and the visibility hold, and exactly one warning names the failure class.
     *
     * The two hooks are one unit. If `measure` installs but `layout` does not, the measure hook is
     * removed again: a measured 0x0 that `ConstraintLayout.onLayout` can undo would be a half-hide
     * (the proof would still see a nonzero frame, so no block attaches, but the stale hook is not
     * left behind either). A failed `layout` install therefore leaves the identity suppressed by
     * neither hook, and the hold loses its proof instead of hiding anything incompletely.
     */
    @Synchronized
    fun install(classLoader: ClassLoader) {
        if (attempted) return
        attempted = true
        var measureUnhook: XC_MethodHook.Unhook? = null
        try {
            measureUnhook = XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "measure",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                zeroMeasureHook()
            )
            XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "layout",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                zeroLayoutHook()
            )
            installed = true
        } catch (t: Throwable) {
            installed = false
            // Fail safe: never keep the measure hook when the layout half could not install.
            runCatching { measureUnhook?.unhook() }
            runCatching { L.w("v3 measure gate: install failed ${t.javaClass.simpleName}") }
        }
    }

    /**
     * Pins the measured size to 0x0 and skips the original `measure`, so the parent's measure pass
     * cannot restore a size.
     */
    private fun zeroMeasureHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            if (!shouldZero(view)) return
            val zeroed = runCatching {
                XposedHelpers.callMethod(view, "setMeasuredDimension", 0, 0)
            }
            if (zeroed.isFailure) {
                // Do not claim a 0x0 result we did not set: let the original measure run so the hold
                // proof fails (no block) instead of keeping a stale nonzero measured size.
                if (zeroCallFailureLogged.compareAndSet(false, true)) {
                    runCatching {
                        L.w(
                            "v3 measure gate: setMeasuredDimension failed " +
                                "${zeroed.exceptionOrNull()?.javaClass?.simpleName}"
                        )
                    }
                }
                return
            }
            // Skip the original measure so the family's measure/layout code cannot restore a size.
            param.result = null
        }
    }

    /**
     * Rewrites the bounds of a held identity to `(l, t, l, t)` and lets the original layout run, so the
     * final frame is 0x0 even when a parent (`ConstraintLayout.onLayout`) lays it out at its own solver
     * size. Every other view keeps its exact bounds.
     */
    private fun zeroLayoutHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            if (!shouldZero(view)) return
            val args = param.args
            if (args.size < 4) return
            val left = args[0] as? Int ?: return
            val top = args[1] as? Int ?: return
            args[2] = left
            args[3] = top
        }
    }
}
