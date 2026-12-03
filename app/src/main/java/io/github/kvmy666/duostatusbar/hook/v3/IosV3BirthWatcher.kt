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
 * R31d fix 1: the OOS shade header is born *after* process start, so the one attach the runtime runs at
 * start (and the aggregate expansion edge) can be the only two chances to see it. On the phone the
 * first pass logged `v3 attach: none surface=shade reason=no_shade_battery` once at process start
 * (`phone-r31c/m.txt:3292`), the shade header view arrived later (`:3300`) and the shade stayed stock
 * (`:4470`, 307 shade frames `block=hidden` in `x2/diagnostics-dump.txt`). QS, already present at start,
 * worked.
 *
 * This is the generic birth signal: one after-hook on [View.onAttachedToWindow] classifies the view and
 * posts one coalesced callback so the row has laid out. It is not a poll and it holds no strong view
 * reference after the post. The callback is supplied by the hook (`v3Attach`), which is a no-op while
 * the v3 runtime is stopped.
 *
 * R31e fix 1: the callback also receives the surface the born view structurally belongs to. A battery or
 * header under the simple-QS shade path (`isShadeCopy`) is SHADE; one under the QS-root path
 * (`isQsPath`) is QS; anything else (home/keyguard/split) is null and still triggers the full pass. The
 * classification is structural ancestry only, never a shown/alpha check: the collapsed shade header is
 * INVISIBLE at birth (`phone-r31d/dump.txt:11433`).
 *
 * Evidence for the measured ids (`phone-r31c/m.txt:3300`, `report/x2/diagnostics-dump.txt`,
 * `oox-shade-open.txt`):
 * `qs_frame > OplusQSSimpleHeader#simple_qs_footer > simple_qs_container > header_container >
 * OplusQuickQStatusBarHeader#header > ConstraintLayout#quick_qs_status_icons` with its own
 * `batteryRemainingIcon` (86x101). These are shapes, not brand gates.
 */
internal object IosV3BirthWatcher {

    /** The measured evidence this table comes from; kept next to the ids so the shape never drifts. */
    private const val EVIDENCE =
        "phone-r31c/m.txt:3292,3300,4470; x2/diagnostics-dump.txt shade block=hidden; " +
            "oox-shade-open.txt simple_qs_footer>...>quick_qs_status_icons> batteryRemainingIcon 86x101"

    /**
     * Ids whose attach is a header/battery birth: the AOSP strip and battery (`battery`,
     * `batteryRemainingIcon`, `system_icons`), the QS cluster (`quick_qs_status_icons`), the fake
     * end-side container, and the OOS keyguard/simple-QS headers. A new id is only added with evidence.
     */
    private val MEASURED_IDS = setOf(
        "battery",
        "batteryRemainingIcon",
        "quick_qs_status_icons",
        "system_icons",
        "status_bar_end_side_container_for_fake",
        "keyguard_header",
        "simple_qs_footer"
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
    private var onBirth: ((IosV3Surface?) -> Unit)? = null

    /**
     * Installs the single `View.onAttachedToWindow` after-hook. Fail-silent: a missing/hookless method
     * logs one `L.w` and leaves the module exactly as it was.
     */
    fun install(classLoader: ClassLoader, onBirth: (IosV3Surface?) -> Unit) {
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
                "v3 birth watcher install failed ($EVIDENCE): " +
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
        // Classify now, while the tree is known; the posted runnable captures only the enum.
        val surface = surfaceFor(view)
        val runnable = Runnable {
            // Release the burst before invoking, so a callback that attaches a new view can be seen.
            pending.set(false)
            runCatching { callback(surface) }
        }
        post(view, runnable)
        return true
    }

    /**
     * R31e fix 1: the surface a born view structurally belongs to, by ancestry only (never shown/alpha).
     * A simple-QS shade copy (including its battery/header) routes SHADE; a QS-root path routes QS;
     * everything else is null and still triggers the full idempotent attach pass.
     */
    internal fun surfaceFor(view: View): IosV3Surface? = when {
        IosV3QuickQsLocator.isShadeCopy(view) -> IosV3Surface.SHADE
        IosV3QuickQsLocator.isQsPath(view) -> IosV3Surface.QS
        else -> null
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
