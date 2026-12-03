package io.github.kvmy666.duostatusbar.hook.v3

import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R31b fix 2: a generic View-level measure suppression for exactly the identity set of held views.
 *
 * Writing `LayoutParams.width = 0` is not a 0x0 hold: `ConstraintLayout` reads 0 as
 * `MATCH_CONSTRAINT` and measures the child at its parent's size, so the QS battery kept measuring
 * 86x56 (`phone-r31/m.txt:8175`, `crash.txt:277-330`). This gate installs an Xposed before-hook on
 * the final `android.view.View.measure(int, int)` and replaces the measured size with 0x0 for the
 * exact registered identities, then skips the original measurement. It is a generic rule with no
 * brand, vendor or class gate: every UI is treated the same.
 *
 * The identity set is weak and synchronized; [shouldZero] reads a volatile snapshot so the per-frame
 * path does not take the lock (the same pattern as [IosV3DrawGate]). [install] is idempotent and
 * fail-silent: a failed install is one `L.w` line and the rest of the module keeps working.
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

    /** True when the `measure` hook installed in this process. */
    fun installedForTest(): Boolean = installed

    /** Exercises the policy without Xposed; [clear] resets it. */
    fun markInstalledForTest() {
        installed = true
    }

    /**
     * Installs the one measure hook once. Every failure is contained: the module continues with the
     * draw gate and the visibility hold, and exactly one warning names the failure class.
     */
    @Synchronized
    fun install(classLoader: ClassLoader) {
        if (attempted) return
        attempted = true
        try {
            XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "measure",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                zeroHook()
            )
            installed = true
        } catch (t: Throwable) {
            installed = false
            runCatching { L.w("v3 measure gate: install failed ${t.javaClass.simpleName}") }
        }
    }

    private fun zeroHook(): XC_MethodHook = object : XC_MethodHook() {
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
}
