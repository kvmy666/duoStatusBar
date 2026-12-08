package io.github.kvmy666.duostatusbar.hook.v3

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.util.Collections
import java.util.WeakHashMap

/** The one slot this lane may add to the in-memory list, and the one it must never add. */
private const val ICON_BLACKLIST = "icon_blacklist"
private const val AIRPLANE = "airplane"

/**
 * In-memory `icon_blacklist` augmentation (brainstorm Q11/Q12, PM conflict 1-2).
 *
 * The plan is pure list maths so it is unit-tested without Android. [augmented] keeps the user's own
 * order and appends only our owned slots; the owned list can never add `airplane` because iOS keeps the
 * system airplane icon. [restore] is the exact user list the engine feeds back on teardown. The list is
 * global, so it is [active] only when the block is proven on every surface that shows those slots;
 * otherwise the per-surface view hide owns the piece.
 */
internal data class IosV3HidePlan(
    val userList: Set<String>,
    val owned: Set<String>,
    val enabled: Boolean,
    val provenOnAllSurfaces: Boolean
) {

    val active: Boolean get() = enabled && provenOnAllSurfaces

    /** User order first, then the owned slots that are not already present; never an invented airplane. */
    fun augmented(): String {
        val out = LinkedHashSet<String>()
        for (token in userList) {
            if (token.isNotBlank()) out.add(token)
        }
        for (token in ownedTokens()) {
            if (token != AIRPLANE) out.add(token)
        }
        return out.joinToString(",")
    }

    /** The exact list the user had before activation. */
    fun restore(): String = userList.filter { it.isNotBlank() }.joinToString(",")

    /** The owned slots in their canonical order, for the one fact line. */
    fun ownedSlots(): String = ownedTokens().joinToString(",")

    private fun ownedTokens(): List<String> {
        val known = IOS_OWNED.filter { it in owned }
        val extra = owned.filterNot { it in IOS_OWNED || it == AIRPLANE }
        return known + extra
    }

    companion object {
        /** The slots the iOS block replaces; `airplane` is deliberately absent. */
        val IOS_OWNED = listOf("battery", "wifi", "mobile")
    }
}

/**
 * R41-C U8: the bound on re-asserting a hide when the vendor flips a leaf back.
 *
 * Field evidence (iOS QS) had no fight bound: `IosV3ViewHider.reassertNow` re-hid every re-shown node
 * forever. This pure guard caps a fight at [maxReasserts] re-asserts inside [windowMs], measured from
 * the first flip of a window. The 1st..Nth flip returns [Decision.Reassert]; the (N+1)th in the same
 * window returns [Decision.VendorFight] and the guard stays fighting until [reset]. A flip that arrives
 * after the window has elapsed starts a new window. It holds no view and does no I/O, so it is tested
 * on the JVM.
 *
 * The measured acceptance is 20 flips in 1 s -> stop at N: [onVendorReshow] therefore yields exactly
 * three [Decision.Reassert] then [Decision.VendorFight] for the rest of that window.
 *
 * A caller invokes this once per vendor re-show event (one layout pass / posted burst), never once per
 * re-shown leaf: a multi-icon relayout is one event and must spend one budget slot, not several.
 */
internal class HideReassertGuard(
    maxReasserts: Int = 3,
    windowMs: Long = 1000L
) {

    sealed class Decision {
        /** The vendor flipped a leaf back and there is still budget: re-hide it. */
        data class Reassert(val count: Int) : Decision()

        /** The vendor fought past the budget: stop and restore the stock row whole. */
        data class VendorFight(val count: Int) : Decision()
    }

    private val max = maxReasserts.coerceAtLeast(1)
    private val window = windowMs.coerceAtLeast(0L)

    private var windowStartMs: Long = 0L
    private var count: Int = 0
    private var fighting: Boolean = false

    /** Re-asserts performed in the current window (or [max] once fighting); never above [max]. */
    val reasserts: Int get() = count

    fun onVendorReshow(nowMs: Long): Decision {
        if (fighting) return Decision.VendorFight(count)
        // A flip after the window has elapsed starts a new window from this flip.
        if (count > 0 && nowMs - windowStartMs > window) {
            windowStartMs = nowMs
            count = 0
        }
        if (count == 0) windowStartMs = nowMs
        if (count >= max) {
            fighting = true
            return Decision.VendorFight(count)
        }
        count++
        return Decision.Reassert(count)
    }

    /** Clears the window and the fight latch so a fresh hide can re-assert again. */
    fun reset() {
        windowStartMs = 0L
        count = 0
        fighting = false
    }
}

/**
 * The pure substitution the `onTuningChanged` hook applies: only the `icon_blacklist` key, and only
 * while the plan is active. Every other key and value passes through untouched.
 */
internal fun iosV3BlacklistValue(
    key: String?,
    incoming: String?,
    plan: IosV3HidePlan?
): String? {
    if (key != ICON_BLACKLIST || plan?.active != true) return incoming
    return plan.augmented()
}

/**
 * Pure install/release bookkeeping for [IosV3BlacklistAugmenter].
 *
 * It is split out only so the "activate must re-install after deactivate" rule is testable without
 * Xposed or a live SystemUI: [available] means the AOSP controller class exists and the tuning hook
 * installed successfully at least once, [hooked] means the tuning hook is currently installed.
 * [ensureHooked] is idempotent and only flips [hooked] when the installer actually succeeded; any
 * failed install also clears [available], because the route then cannot hide anything.
 */
internal class BlacklistHookLifecycle {

    @Volatile
    private var classExists: Boolean = false

    @Volatile
    private var everHooked: Boolean = false

    @Volatile
    var hooked: Boolean = false
        private set

    /** True only when the AOSP class exists and the tuning hook installed successfully at least once. */
    val available: Boolean get() = classExists && everHooked

    fun probe(found: Boolean) {
        classExists = found
        if (!found) {
            everHooked = false
            hooked = false
        }
    }

    /** Installs once when the class exists; returns true only when a hook is (now) installed. */
    fun ensureHooked(install: () -> Boolean): Boolean {
        if (!classExists) return false
        if (hooked) return true
        if (!install()) {
            // A failed install (including a re-install after release) leaves the route unusable.
            everHooked = false
            hooked = false
            return false
        }
        everHooked = true
        hooked = true
        return true
    }

    fun release() {
        hooked = false
    }
}

/**
 * Feeds the system's own `StatusBarIconControllerImpl` tuner callback (design.md §3 A.2, brainstorm
 * Q11). Nothing is ever written to the secure setting: a restart of System UI or removal of the module
 * restores every stock icon. When the AOSP controller is absent the class is simply unavailable and
 * every call is a no-op; a failure here must never disturb the status bar.
 *
 * [lastUserValue] is the raw value seen on the tuning callback (or the supplier's fallback), so
 * [deactivate] can hand each live controller exactly the user's list before unhooking.
 *
 * `StatusBarIconControllerImpl` is normally constructed before the module attaches, so the constructor
 * hook alone finds no live instance. [hookController] therefore also hooks a small set of methods every
 * AOSP controller receives ([CAPTURE_METHODS]); the first such call captures the existing instance and
 * injects the active value. This existing-instance path is UNVERIFIED on device and must be proven by
 * R28/2.1.9 logs; the capture hooks are best-effort and do not gate [available].
 */
internal class IosV3BlacklistAugmenter(
    private val classLoader: ClassLoader,
    private val userValue: () -> String?
) {

    private val lock = Any()
    private val live: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val captured: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val injection = ThreadLocal<Boolean>()
    private val logOnce = LogOnce()
    private val lifecycle = BlacklistHookLifecycle()

    @Volatile
    private var plan: IosV3HidePlan? = null

    @Volatile
    private var lastUserValue: String? = null

    @Volatile
    private var unhooks: List<XC_MethodHook.Unhook> = emptyList()

    /** The AOSP controller class, probed once; null when this ROM does not expose it. */
    private val controllerClass: Class<*>? = try {
        XposedHelpers.findClassIfExists(CONTROLLER_CLASS, classLoader)
    } catch (_: Throwable) {
        null
    }

    /** True when the AOSP controller class exists, not whether a hook is currently installed. */
    val available: Boolean
        get() = lifecycle.available

    internal fun hookedForTest(): Boolean = lifecycle.hooked

    init {
        lifecycle.probe(controllerClass != null)
        if (controllerClass != null) install()
    }

    /** Applies the plan to the live controllers. An inactive plan restores first; unavailable is a no-op. */
    fun activate(plan: IosV3HidePlan) {
        if (!available) return
        if (!plan.active) {
            if (this.plan?.active == true) deactivate()
            this.plan = null
            return
        }
        // deactivate() removed the hooks; re-install before injecting so an IOS -> DUO -> IOS switch
        // intercepts icon_blacklist again. A failed install leaves the plan inactive.
        if (!hookedForTest() && !install()) return
        this.plan = plan
        val value = plan.augmented()
        for (instance in snapshot()) inject(instance, value)
        logOnce.once("v3.hide.${plan.enabled}.${plan.ownedSlots()}") {
            L.i(
                "v3 hide: route=blacklist enabled=${plan.enabled} " +
                    "slots=${plan.ownedSlots()} reason=proven"
            )
        }
    }

    /** Hands every live controller the user's own list, then unhooks. Idempotent. */
    fun deactivate() {
        val current = plan
        val raw = lastUserValue ?: current?.restore() ?: userValue()
        if (current != null && raw != null) {
            for (instance in snapshot()) inject(instance, raw)
        }
        plan = null
        val pending = synchronized(lock) {
            val hooks = unhooks
            unhooks = emptyList()
            hooks
        }
        for (hook in pending) {
            try {
                hook.unhook()
            } catch (_: Throwable) {
            }
        }
        lifecycle.release()
    }

    /** Installs the controller hooks; idempotent. Returns true when `onTuningChanged` is hooked. */
    private fun install(): Boolean {
        val cls = controllerClass ?: return false
        return lifecycle.ensureHooked { hookController(cls) }
    }

    private fun hookController(cls: Class<*>): Boolean {
        val handles = ArrayList<XC_MethodHook.Unhook>()
        try {
            handles += XposedBridge.hookAllConstructors(cls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = onCreated(param.thisObject)
            })
        } catch (_: Throwable) {
        }
        // Best-effort: the controller usually exists before we attach, so capture it on first use. The
        // methods every AOSP controller receives are hooked; absent ones are skipped. This does not gate
        // availability - only the onTuningChanged hook does.
        val captureHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) = onCreated(param.thisObject)
        }
        for (name in CAPTURE_METHODS) {
            try {
                handles += XposedBridge.hookAllMethods(cls, name, captureHook)
            } catch (_: Throwable) {
            }
        }
        val tuningHooked = try {
            handles += XposedHelpers.findAndHookMethod(
                cls,
                "onTuningChanged",
                String::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) = onTuning(param)
                }
            )
            true
        } catch (_: Throwable) {
            false
        }
        if (!tuningHooked) {
            // Without the tuning hook the plan can never be applied; drop the constructor hook too.
            for (hook in handles) {
                try {
                    hook.unhook()
                } catch (_: Throwable) {
                }
            }
            return false
        }
        synchronized(lock) { unhooks = handles }
        return true
    }

    private fun onCreated(instance: Any?) {
        if (instance == null) return
        val first = synchronized(lock) {
            live.add(instance)
            captured.add(instance)
        }
        val current = plan
        // The capture hook fires on every controller call; inject only the first time per instance.
        if (first && current?.active == true) inject(instance, current.augmented())
    }

    private fun onTuning(param: XC_MethodHook.MethodHookParam) {
        // Our own controller call re-enters this hook; never mistake the augmented value for the user's.
        if (injection.get() == true) return
        val key = param.args.getOrNull(0) as? String
        if (key != ICON_BLACKLIST) return
        val incoming = param.args.getOrNull(1) as? String
        lastUserValue = incoming
        val current = plan
        if (current?.active != true) return
        param.args[1] = current.augmented()
    }

    private fun inject(instance: Any, value: String) {
        val previous = injection.get()
        injection.set(true)
        try {
            XposedHelpers.callMethod(instance, "onTuningChanged", ICON_BLACKLIST, value)
        } catch (_: Throwable) {
        } finally {
            if (previous == true) injection.set(true) else injection.remove()
        }
    }

    private fun snapshot(): List<Any> = synchronized(lock) { live.toList() }

    private companion object {
        const val CONTROLLER_CLASS =
            "com.android.systemui.statusbar.phone.StatusBarIconControllerImpl"

        /** AOSP methods every controller instance receives; used only to capture an existing instance. */
        val CAPTURE_METHODS = listOf(
            "setIcon", "setIconVisibility", "addIconGroup", "removeIconGroup", "onSetIcon", "handleSet"
        )
    }
}
