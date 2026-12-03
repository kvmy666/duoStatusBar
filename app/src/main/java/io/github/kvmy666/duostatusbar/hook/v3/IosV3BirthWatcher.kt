package io.github.kvmy666.duostatusbar.hook.v3

import android.os.Handler
import android.os.Looper
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Generic birth signal for a header/battery row.
 *
 * A shade header can be born *after* process start, and its row may be INVISIBLE or at alpha 0 at
 * birth. One after-hook on [View.onAttachedToWindow] therefore asks the hook to run one coalesced
 * attach pass after the row has laid out. It is not a poll and it holds no strong view reference after
 * the post. The callback is supplied by the hook (`v3Attach`), which is a no-op while the v3 runtime is
 * stopped. Roles are learned later from panel behaviour, not from the born view's ancestry.
 */
internal object IosV3BirthWatcher {

    /**
     * Generic ids whose attach is a header/battery birth: the AOSP strip and battery (`battery`,
     * `batteryRemainingIcon`, `system_icons`), the QS cluster (`quick_qs_status_icons`), the fake
     * end-side container, and the keyguard header. A new id is only added with evidence.
     */
    private val MEASURED_IDS = setOf(
        "battery",
        "batteryRemainingIcon",
        "quick_qs_status_icons",
        "system_icons",
        "status_bar_end_side_container_for_fake",
        "keyguard_header"
    )

    /** Battery implementation class names, matched case-insensitively (never a vendor/brand gate). */
    private val BATTERY_CLASS_TOKENS = listOf("batterymeter", "batteryview", "batteryicon")

    /**
     * Weak identity set: `View` does not override `equals`, so [WeakHashMap] compares by identity while
     * letting a collected view disappear. Guarded because it is a plain map.
     */
    private val seen = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** One pending callback per process/burst. */
    private val pending = AtomicBoolean(false)

    /** One hook per process; a second [install] only replaces the callback. */
    private val installed = AtomicBoolean(false)

    @Volatile
    private var onBirth: (() -> Unit)? = null

    /**
     * Installs the single `View.onAttachedToWindow` after-hook. Fail-silent: a missing/hookless method
     * logs one `L.w` and leaves the module exactly as it was.
     */
    fun install(classLoader: ClassLoader, onBirth: () -> Unit) {
        this.onBirth = onBirth
        if (!installed.compareAndSet(false, true)) return
        try {
            XposedHelpers.findAndHookMethod(
                "android.view.View",
                classLoader,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        // Cheap first: while v3 is off the hook must not resolve a resource name or
                        // allocate a lowercase class string. `handleForTest` deliberately skips this.
                        if (!IosV3Status.active) return
                        val view = param.thisObject as? View ?: return
                        handle(view)
                    }
                }
            )
            L.i("v3 birth watcher installed")
        } catch (t: Throwable) {
            // A later genuine install may retry; the runtime stays on the start/panel-edge triggers.
            installed.set(false)
            L.w(
                "v3 birth watcher install failed: " +
                    "${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    /**
     * Classifies [view] and posts the coalesced birth callback without Xposed. Returns true when the view
     * is a header/battery birth (whether this call queued the callback or a burst was already pending).
     */
    internal fun handleForTest(view: View): Boolean = handle(view)

    /** Clears the test state (hook, callback, pending burst and seen views). Production never calls it. */
    internal fun resetForTest() {
        onBirth = null
        pending.set(false)
        installed.set(false)
        synchronized(seen) { seen.clear() }
    }

    private fun handle(view: View): Boolean {
        if (!matches(view)) return false
        // A view that already fired is never a second birth: vendor reattach loops stay cheap.
        synchronized(seen) {
            if (!seen.add(view)) return false
        }
        // A burst is one callback. If one is already queued this attach is folded into it.
        if (!pending.compareAndSet(false, true)) return true
        val callback = onBirth
        if (callback == null) {
            pending.set(false)
            return true
        }
        val runnable = Runnable {
            // Release the burst before invoking, so a callback that attaches a new view can be seen.
            pending.set(false)
            runCatching { callback() }
        }
        post(view, runnable)
        return true
    }

    private fun matches(view: View): Boolean {
        val id = IosV3NodeNames.idName(view)
        if (id in MEASURED_IDS) return true
        if (id.contains("battery", ignoreCase = true)) return true
        val name = IosV3NodeNames.typeName(view).lowercase(Locale.ROOT)
        return BATTERY_CLASS_TOKENS.any { name.contains(it) }
    }

    /**
     * Prefer the view's own post so the row has laid out. A view not attached yet (or a Robolectric
     * fixture) cannot run its own run queue, so fall back to the main handler. The runnable captures no
     * view: the queued callback holds no strong tree reference.
     */
    private fun post(view: View, runnable: Runnable) {
        if (runCatching { view.isAttachedToWindow }.getOrDefault(false)) {
            if (runCatching { view.post(runnable) }.getOrDefault(false)) return
        }
        runCatching { Handler(Looper.getMainLooper()).post(runnable) }
    }
}
