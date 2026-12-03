package io.github.kvmy666.duostatusbar.hook.v3

import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce

/**
 * R31 fix 1: knows when the main thread is inside a View traversal (measure/layout/draw).
 *
 * The crash (`crash.txt:277-330`) is a `removeView` during `View.layout`: the battery hold's
 * `ProofWaiter` reports `not_zero` from an `OnLayoutChangeListener`, the engine tears the block down
 * and `ConstraintLayout.onLayout` then reads a child it no longer owns. Every v3 tree mutation reached
 * from such a callback must therefore run on the next main-loop turn instead of inside the traversal.
 *
 * [install] hooks `ViewRootImpl.performTraversals()` (the whole traversal) and
 * `View.layout(int,int,int,int)` (nested callbacks) and keeps a thread-local depth. Both hooks are
 * fail-silent and only observe: a failure can never change what System UI draws. [run] executes
 * immediately outside a pass and posts a keyed, idempotent action otherwise. There is no vendor or
 * brand gate.
 */
internal object IosV3LayoutPass {

    private const val VIEW_ROOT_IMPL = "android.view.ViewRootImpl"
    private const val VIEW_CLASS = "android.view.View"

    /** Nesting count for the current thread; 0/absent means not in a traversal. */
    private val depth: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }

    private val pending = HashMap<String, Runnable>()
    private var logOnce = LogOnce()

    private val mainHandler: Handler? by lazy {
        runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    }

    @Volatile
    private var forcedInPass: Boolean = false

    @Volatile
    private var attempted: Boolean = false

    @Volatile
    private var installed: Boolean = false

    /** True while the current thread is inside a traversal or a `View.layout` call. */
    fun inPass(): Boolean = forcedInPass || depth.get() > 0

    /** True only on the main looper (the only thread allowed to mutate a view tree). */
    internal fun onMainThread(): Boolean {
        val main = Looper.getMainLooper() ?: return false
        return Looper.myLooper() === main
    }

    /**
     * Runs [action] now outside a traversal, or posts it once under [key] when this call is inside a
     * traversal (or off the main thread). `op` is the stable label logged once per distinct operation.
     */
    fun run(op: String, key: String, action: () -> Unit) {
        val defer = inPass() || !onMainThread()
        if (!defer) {
            runCatching { action() }
            return
        }
        val reason = if (inPass()) "in_layout" else "off_thread"
        synchronized(pending) {
            // Same key already queued for the next main-loop turn: one action is enough.
            if (pending.containsKey(key)) return
            val runnable = Runnable {
                synchronized(pending) { pending.remove(key) }
                runCatching { action() }
            }
            pending[key] = runnable
            logOnce.once("defer:$op") {
                runCatching { L.i("v3 defer: op=$op reason=$reason") }
            }
            val handler = mainHandler
            val posted = handler != null && runCatching { handler.post(runnable) }.getOrDefault(false)
            if (!posted) {
                // No main handler available: keep the old synchronous behaviour rather than dropping the
                // mutation; this only happens in an environment without a prepared main looper.
                pending.remove(key)
                runCatching { action() }
            }
        }
    }

    /** Cancels one queued action (a replaced/stopped owner must not run its stale mutation). */
    fun cancel(key: String) {
        val runnable = synchronized(pending) { pending.remove(key) }
        if (runnable != null) runCatching { mainHandler?.removeCallbacks(runnable) }
    }

    /** Cancels every queued v3 action; called when the runtime stops. */
    fun cancelAll() {
        val queued = synchronized(pending) {
            pending.values.toList().also { pending.clear() }
        }
        if (queued.isNotEmpty()) {
            runCatching { queued.forEach { mainHandler?.removeCallbacks(it) } }
        }
    }

    /** Test seam: mark the calling thread as inside a traversal without installing hooks. */
    fun forceInPassForTest(forced: Boolean) {
        forcedInPass = forced
    }

    /** Test seam: clear the forced flag, the thread depth and every queued action. */
    fun resetForTest() {
        forcedInPass = false
        runCatching { depth.remove() }
        cancelAll()
        logOnce = LogOnce()
    }

    /** True when both traversal hooks installed in this process (diagnostics/tests). */
    fun installedForTest(): Boolean = installed

    /**
     * Installs the two observation hooks once. A failure is contained: the module keeps its stock
     * behaviour and exactly one warning names the failure class.
     */
    @Synchronized
    fun install(classLoader: ClassLoader) {
        if (attempted) return
        attempted = true
        try {
            XposedHelpers.findAndHookMethod(
                VIEW_ROOT_IMPL,
                classLoader,
                "performTraversals",
                observeHook()
            )
            XposedHelpers.findAndHookMethod(
                VIEW_CLASS,
                classLoader,
                "layout",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                observeHook()
            )
            installed = true
        } catch (t: Throwable) {
            installed = false
            runCatching { L.w("v3 layout pass: install failed ${t.javaClass.simpleName}") }
        }
    }

    private fun observeHook(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) = enter()

        override fun afterHookedMethod(param: MethodHookParam) = leave()
    }

    private fun enter() {
        runCatching { depth.set(depth.get() + 1) }
    }

    private fun leave() {
        runCatching {
            val next = depth.get() - 1
            if (next <= 0) depth.remove() else depth.set(next)
        }
    }
}
