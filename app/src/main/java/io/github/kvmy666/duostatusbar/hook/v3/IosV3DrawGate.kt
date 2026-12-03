package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Canvas
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.Collections
import java.util.WeakHashMap

/**
 * R31 fix 1: a generic View-level draw suppression for exactly the identity set of held views.
 *
 * Holding the battery subtree at 0x0 / INVISIBLE is the primary rule, but a vendor may still draw a
 * held descendant (the keyguard child draws outside its 0x0 parent). This gate installs Xposed
 * before-hooks on `android.view.View.draw(Canvas)` and `dispatchDraw(Canvas)` and skips drawing only
 * for the exact registered identities. There is no brand or vendor gate: every UI is treated the same.
 *
 * The set is weak and identity-based, so a discarded surface cannot be retained. [install] is
 * idempotent and fail-silent: a failed install is one `L.w` line and the rest of the module keeps
 * working (the 0x0 / INVISIBLE hold still applies).
 */
internal object IosV3DrawGate {

    private const val VIEW_CLASS = "android.view.View"

    private val identities: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    @Volatile
    private var attempted: Boolean = false

    @Volatile
    private var installed: Boolean = false

    fun register(views: Collection<View>) {
        synchronized(identities) { identities.addAll(views) }
    }

    fun unregister(views: Collection<View>) {
        synchronized(identities) { views.forEach { identities.remove(it) } }
    }

    fun clear() {
        synchronized(identities) { identities.clear() }
    }

    fun shouldSkip(view: View): Boolean = synchronized(identities) { identities.contains(view) }

    /** True only when both the `draw` and `dispatchDraw` hooks installed in this process. */
    fun installedForTest(): Boolean = installed

    /**
     * Installs the two hooks once. Every failure is contained: the module continues with the hold-only
     * route, and exactly one warning names the failure class.
     */
    @Synchronized
    fun install(classLoader: ClassLoader) {
        if (attempted) return
        attempted = true
        try {
            XposedHelpers.findAndHookMethod(VIEW_CLASS, classLoader, "draw", Canvas::class.java, skipHook())
            XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "dispatchDraw",
                Canvas::class.java,
                skipHook()
            )
            installed = true
        } catch (t: Throwable) {
            installed = false
            runCatching { L.w("v3 draw gate: install failed ${t.javaClass.simpleName}") }
        }
    }

    private fun skipHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val view = param.thisObject as? View ?: return
            if (shouldSkip(view)) param.result = null
        }
    }
}
