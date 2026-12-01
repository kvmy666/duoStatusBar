package io.github.kvmy666.duostatusbar.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.rom.CapabilityTable
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.rom.RomResources
import java.util.Collections
import java.util.WeakHashMap

/**
 * R7 P2: the v2 battery owner.
 *
 * The status bar's battery is code-drawn on every mapped ROM (`.pm/R7-P0-map.md:13` correction 0.7),
 * so the resource map cannot produce the iOS battery. This object replaces the OEM icon drawable on
 * the stock battery `ImageView` in place and re-asserts it whenever the OEM binder pushes its own
 * drawable back:
 *
 *  - OxygenOS: `StatBatteryMeterView` (constructors + `onFinishInflate` find the icon view, which is
 *    named `battery_icon_view` and is not inflated in the constructor) and the `BatteryViewBinder`
 *    push methods, which re-set the OEM drawable after our update (`.pm/R7-P0-map.md:99-115`).
 *  - Samsung/Nothing/Motorola: the generic `com.android.systemui.battery.BatteryMeterView`, whose
 *    `mBatteryIconView` field is the leaf (`.pm/R7-P0-map.md:228`, `:244`, `:262`).
 *
 * Exactly one owner per icon: this object never installs a controller while inactive, so the stock
 * battery is untouched until [activate] and restored exactly on [deactivate]. Every hook is optional
 * and fail-silent; a missing class or method only increments a counter (AGENTS rule 5).
 */
internal object IosBatteryV2 : IosDiagnosticSource {

    private const val TAG = "ios v2 battery"

    /** Measured OxygenOS battery view (16.00.14 smali; both class names are in 16.99.12 dex). */
    private const val OPLUS_VIEW_CLASS =
        "com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView"

    /** Measured OxygenOS binder that re-pushes the OEM icon drawable. */
    private const val OPLUS_BINDER_CLASS =
        "com.oplus.systemui.statusbar.pipeline.battery.ui.binder.BatteryViewBinder"

    /** The AOSP-shaped battery view used by Samsung/Nothing/Motorola (and dormant elsewhere). */
    private const val AOSP_VIEW_CLASS = "com.android.systemui.battery.BatteryMeterView"

    /**
     * R4: Samsung's configuration listener. The measured smali
     * (`reverse/smali/samsung/smali/com/android/systemui/battery/BatteryMeterViewController$1.smali:32,123,273`)
     * removes `mBatteryIconView` and installs a fresh `SamsungBatteryMeterDrawable` on the **same**
     * `ImageView` on a density/font-scale change; `BatteryMeterViewController` registers this listener
     * (`BatteryMeterViewController.smali:515-527`, `ConfigurationControllerImpl.smali:442-458,528`).
     * Re-asserting our drawable after it gives the custom density a chance to replace our glyph.
     * Static proof only: main-process invocation is UNVERIFIED.
     */
    private const val SAMSUNG_CONTROLLER_CLASS =
        "com.android.systemui.battery.BatteryMeterViewController\$1"

    /** OxygenOS icon leaf name; the numeric id drifts between builds, so it is resolved by name. */
    private const val OPLUS_ICON_NAME = "battery_icon_view"

    /** OxygenOS bolt leaves; hidden while our glyph draws the bolt (`A-oxygenos-names.md:370-404`). */
    private val OPLUS_BOLT_NAMES = arrayOf("battery_charge_icon", "battery_charge_reverse")

    /** OxygenOS binder pushes that overwrite the icon drawable after our update. */
    private val OPLUS_BINDER_METHODS = arrayOf(
        "bind\$updateBatteryContentView",
        "bind\$updateBatteryIconStyle",
        "bind\$hideBatteryIcon",
        "bind\$updateChargingView"
    )

    private const val LOW_THRESHOLD_RESOURCE = "config_lowBatteryWarningLevel"

    /** R18: how many zero-size install refusals one view may accumulate before it is left alone. */
    private const val ZERO_SIZE_RETRY_CAP = 4

    private val logOnce = LogOnce()

    @Volatile
    private var installedFlag = false

    /**
     * R4: true only when **this family's** battery owner installed. Selection and activation must never
     * be satisfied by a foreign hook.
     *
     * R17D: ColorOS also proves the Oplus binder hook ([IosV2Profile.requiresOplusBinder]); OxygenOS
     * keeps its measured view-only rule.
     */
    internal fun installedFor(familyId: String): Boolean =
        CapabilityTable.legacyGate(familyId, "battery") &&
            IosV2Profile.batteryOwnerInstalled(
                familyId,
                oplusConstructorHooked,
                aospConstructorHooked,
                oplusBinderHooked
            )

    private var installDone = false

    // The OxygenOS view class, used only to recognise a hooked instance in a binder argument.
    @Volatile
    private var oplusClass: Class<*>? = null

    /**
     * R4: the two constructor-hook results tracked separately. Route/activation trust only the
     * family's own owner through [installedFor]; an Oplus hook on Samsung (or the reverse) must not
     * select the route.
     */
    @Volatile
    private var oplusConstructorHooked = false

    @Volatile
    private var aospConstructorHooked = false

    /**
     * R17D: true when at least one Oplus `BatteryViewBinder` method was really hooked. ColorOS needs
     * this too (a view-only hook can be overwritten by the binder); OxygenOS does not.
     */
    @Volatile
    private var oplusBinderHooked = false

    private val stateLock = Any()

    @Volatile
    private var active = false

    @Volatile
    private var contextRef: Context? = null

    @Volatile
    private var romRef: RomAdapter? = null

    private var percentInside = false
    private var lowThreshold = IosMapping.FALLBACK_LOW_THRESHOLD
    private var boltIds = IntArray(0)

    /** R7 P4: the settings snapshot each new controller bakes its per-icon transform from. */
    private var settingsRef: ModuleSettings? = null

    /** R7 P4: the computed battery transform fallback when no settings snapshot was supplied. */
    private var transformRef: IosUserTransform = IosUserTransform.IDENTITY

    /**
     * R7/D7: there is deliberately no process-global "last tint". A controller seeds its own colour
     * from [BarTint.fgColor] with its own view (the surface's recorded colour, never another bar's);
     * a callback only updates the controller of the view that delivered it.
     */
    private var batteryIconId = 0
    private var batteryIconPackage = ""

    /**
     * Every battery view the hooks have seen, even while inactive.
     *
     * Weak keys on purpose: the bar, keyguard and shade each own a view that the system may drop;
     * a dropped view needs no restore, and [activate] adopts whatever is still alive.
     */
    private val seen: MutableMap<View, Boolean> =
        Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    /** The active controller per view; empty while inactive (one owner per icon). */
    private val controllers: MutableMap<View, Controller> =
        Collections.synchronizedMap(WeakHashMap<View, Controller>())

    private var receiver: BroadcastReceiver? = null
    private var receiverContext: Context? = null

    // Diagnostics are approximate on purpose; races are acceptable and the hot path must not throw.
    private var installs = 0
    private var reasserts = 0

    /**
     * R18 test seam: how many [Controller] instances [controllerFor] constructed. Production never
     * reads it; a test proves the zero-size precheck stops construction after the per-view cap.
     */
    private var controllerCreations = 0

    /**
     * R11: expected boot-time install retries (no reading yet, or a stock slot whose size is still
     * 0x0). `controllerFor` retries on every layout/binder event until the icon has a real box, so
     * counting these as failures made a healthy boot look broken (198 in the R11 dump).
     */
    private var retries = 0

    /**
     * R18: zero-size refusals per view. A hidden surface (0x0 stock box) is retried on every
     * layout/binder event until it gets a real box; this bounds that work per view instead of
     * counting the same refusal forever.
     */
    private val zeroSizeRefusals: MutableMap<View, Int> =
        Collections.synchronizedMap(WeakHashMap<View, Int>())

    /** R11: unexpected failures only (a thrown hook, a missing class, a foreign binder push). */
    private var failures = 0

    /**
     * R11: the first refusal/exception, one-shot, compacted to one token for the diagnostic line.
     * Explains the first [retries]/[failures] count in a report without repeating a log every frame.
     */
    private var firstFailure: String? = null
    private var lastLevel = -1
    private var lastState = "NONE"

    private var lastReading: IosBatteryReading? = null
    private var lastSaver = false

    /** REL210: each resolved/missing measured class, in install order, for the diag block. */
    private val classFacts: MutableList<String> = Collections.synchronizedList(ArrayList())

    val isActive: Boolean get() = active

    /** REL210: "ok:…/missing:…" for the measured battery classes. */
    internal val hookClassesForDiagnostics: String
        get() = synchronized(classFacts) { classFacts.joinToString(",") }.ifBlank { "none" }

    /** B2: the first refusal/exception token, or null when healthy; used by the battery miss line. */
    internal val firstFailureForDiagnostics: String? get() = firstFailure

    /** R27: the install counter as an int, so the dump no longer has to parse [diagnosticLines]. */
    internal val installsForDiagnostics: Int get() = installs

    /** R27: the failure counter as an int, so the dump no longer has to parse [diagnosticLines]. */
    internal val failuresForDiagnostics: Int get() = failures

    private fun noteClass(simpleName: String, resolved: Boolean) {
        classFacts.add((if (resolved) "ok:" else "missing:") + simpleName)
    }

    // ---------------------------------------------------------------------------------- install

    /**
     * Installs the process-wide battery hooks once. Never throws: a missing class leaves the stock
     * battery alive and counts one failure, and the diagnostic source is registered either way.
     *
     * R4: only the family's own owner is probed. `oxygenos` keeps the measured Oplus view/binder +
     * AOSP view probe and its exact failure messages; `samsung` probes only the AOSP view (an absent
     * Oplus class is not a Samsung failure and must not appear in `hooks ... battery=`). An
     * empty/unknown family keeps the historical any-class probe. R17D: ColorOS reports installed only
     * when the Oplus view *and* binder hooks really installed; OxygenOS keeps its view-only rule.
     */
    @Synchronized
    fun install(classLoader: ClassLoader, familyId: String = "") {
        if (installDone) return
        installDone = true
        IosDiagnostics.register(this)
        try {
            val plan = batteryProbePlan(familyId)
            var oplusHooked = false
            var aospHooked = false
            var oplus: Class<*>? = null

            if (IosBatteryProbe.OPLUS_VIEW in plan) {
                oplus = findClass(OPLUS_VIEW_CLASS, classLoader)
                noteClass(OPLUS_VIEW_CLASS.substringAfterLast('.'), oplus != null)
                oplusHooked = if (oplus != null) {
                    oplusClass = oplus
                    hookOplusView(oplus)
                } else {
                    countFailure("no OxygenOS battery view class")
                    false
                }
            }

            if (IosBatteryProbe.OPLUS_BINDER in plan) {
                val binder = findClass(OPLUS_BINDER_CLASS, classLoader)
                noteClass(OPLUS_BINDER_CLASS.substringAfterLast('.'), binder != null)
                if (binder != null) {
                    oplusBinderHooked = hookOplusBinder(binder, oplus)
                } else {
                    countFailure("no OxygenOS battery binder class")
                    oplusBinderHooked = false
                }
            }

            if (IosBatteryProbe.AOSP_VIEW in plan) {
                val aosp = findClass(AOSP_VIEW_CLASS, classLoader)
                noteClass(AOSP_VIEW_CLASS.substringAfterLast('.'), aosp != null)
                aospHooked = if (aosp != null) {
                    hookAospView(aosp)
                } else {
                    countFailure("no AOSP battery view class")
                    false
                }
            }

            oplusConstructorHooked = oplusHooked
            aospConstructorHooked = aospHooked
            // R4: Samsung re-creates its icon ImageView drawable on a density/font change; re-assert
            // after that listener so our glyph survives the configuration rebuild. A missing
            // controller class/method is reported once and is explicitly not a failure.
            if (familyId == "samsung" && aospHooked) hookSamsungController(classLoader)

            // R7 P5: a resolved class is not a working hook. V2 may only be selected when at least
            // one constructor hook was actually installed; otherwise the host stays the owner.
            // R17D: ColorOS also needs the binder hook; OxygenOS keeps its measured view-only rule.
            installedFlag = batteryHookInstalled(oplusHooked, aospHooked) &&
                (!IosV2Profile.requiresOplusBinder(familyId) || oplusBinderHooked)
            if (!installedFlag) {
                logOnce.once("ios-battery-no-class") {
                    L.w("$TAG no battery view hook installed - battery stays stock")
                }
            } else {
                L.i("install step: ios-battery-v2")
            }
        } catch (t: Throwable) {
            installedFlag = false
            countFailure(t)
            logOnce.once("ios-battery-install-failed") {
                L.w("$TAG install failed: ${t.javaClass.simpleName}")
            }
        }
    }

    private fun findClass(name: String, classLoader: ClassLoader): Class<*>? = try {
        XposedHelpers.findClass(name, classLoader)
    } catch (t: Throwable) {
        IosV2Log.branchOnce(
            "battery.findClass.${name.substringAfterLast('.')}",
            "class missing - stock battery kept"
        )
        null
    }

    private fun hookOplusView(cls: Class<*>): Boolean {
        val capture = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                onBatteryViewHook(param)
            }
        }
        val constructors = hookSafely("oplus-constructors") {
            XposedBridge.hookAllConstructors(cls, capture)
        }
        // The icon view does not exist in the constructor: `onFinishInflate` is the retry point.
        hookSafely("oplus-onFinishInflate") { XposedBridge.hookAllMethods(cls, "onFinishInflate", capture) }
        // R9: the 2.0.5 dump showed installs=0 because the icon child often has no stock intrinsic
        // when the first constructors/finish-inflate callbacks run. One retry per attach/layout event
        // installs as soon as the real box exists; once installed this callback returns immediately.
        hookSafely("oplus-onAttachedToWindow") {
            XposedBridge.hookAllMethods(cls, "onAttachedToWindow", capture)
        }
        hookSafely("oplus-onLayout") {
            XposedBridge.hookAllMethods(cls, "onLayout", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    retryOnLayout(param)
                }
            })
        }
        hookSafely("oplus-onDarkChanged") {
            XposedBridge.hookAllMethods(cls, "onDarkChanged", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    onDark(param)
                }
            })
        }
        return constructors
    }

    /**
     * R17D: hooks the Oplus binder pushes and reports whether at least one method was really hooked.
     * false when the view class is absent or no push method resolved. ColorOS requires this too
     * ([IosV2Profile.requiresOplusBinder]); OxygenOS keeps its measured view-only rule.
     */
    private fun hookOplusBinder(cls: Class<*>, oplus: Class<*>?): Boolean {
        if (oplus == null) return false
        var hooked = false
        for (name in OPLUS_BINDER_METHODS) {
            val result = hookSafely("oplus-binder-$name") {
                XposedBridge.hookAllMethods(cls, name, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val view = param.args.firstOrNull { it != null && oplus.isInstance(it) }
                                as? View ?: return
                            reassertFor(view)
                        } catch (t: Throwable) {
                            // Covers the reassert path: a foreign push that cannot be repaired.
                            countFailure(t)
                            IosV2Log.failureOnce("battery.binderPush", t)
                        }
                    }
                })
            }
            if (result) hooked = true
        }
        return hooked
    }

    private fun hookAospView(cls: Class<*>): Boolean {
        val capture = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                onBatteryViewHook(param)
            }
        }
        val constructors = hookSafely("aosp-constructors") {
            XposedBridge.hookAllConstructors(cls, capture)
        }
        hookSafely("aosp-onAttachedToWindow") {
            XposedBridge.hookAllMethods(cls, "onAttachedToWindow", capture)
        }
        hookSafely("aosp-onConfigurationChanged") {
            XposedBridge.hookAllMethods(cls, "onConfigurationChanged", capture)
        }
        // Present on Samsung; absent on some builds, which `hookAllMethods` tolerates.
        hookSafely("aosp-onDarkChanged") {
            XposedBridge.hookAllMethods(cls, "onDarkChanged", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    onDark(param)
                }
            })
        }
        return constructors
    }

    /**
     * R4: Samsung's `BatteryMeterViewController$1.onDensityOrFontScaleChanged` rebuilds the icon
     * drawable; re-assert ours after it. Missing class/method is a normal "not on this build" fact,
     * logged once, and must never be counted as a failure (AGENTS rule 5).
     */
    private fun hookSamsungController(classLoader: ClassLoader) {
        val cls = try {
            XposedHelpers.findClass(SAMSUNG_CONTROLLER_CLASS, classLoader)
        } catch (t: Throwable) {
            logOnce.once("ios-battery-samsung-controller-missing") {
                L.i("$TAG: samsung controller=missing class - drawable not re-asserted")
            }
            return
        }
        val hooked = try {
            XposedBridge.hookAllMethods(
                cls,
                "onDensityOrFontScaleChanged",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        reassertAllOwned()
                    }
                }
            )
        } catch (t: Throwable) {
            logOnce.once("ios-battery-samsung-controller-missing") {
                L.i("$TAG: samsung controller=missing method - drawable not re-asserted")
            }
            return
        }
        if (hooked.isNotEmpty()) {
            logOnce.once("ios-battery-samsung-controller-ok") {
                L.i("$TAG: samsung controller=ok")
            }
        } else {
            logOnce.once("ios-battery-samsung-controller-missing") {
                L.i("$TAG: samsung controller=missing method - drawable not re-asserted")
            }
        }
    }

    /**
     * R4: the Samsung configuration listener replaced the icon drawable. Repair every live controller
     * in place; a controller that is not installed is ignored by [Controller.reapplyAfterConfig].
     * Guarded because this runs from a SystemUI configuration callback.
     *
     * R17C: [Controller.reapplyAfterConfig] adopts the freshly minted Samsung drawable as the new
     * stock, so [Controller.restore] returns the post-configuration drawable, not the install one.
     */
    private fun reassertAllOwned() {
        val live = try {
            synchronized(controllers) { controllers.values.toList() }
        } catch (t: Throwable) {
            countFailure(t)
            return
        }
        var repaired = 0
        for (controller in live) {
            try {
                if (controller.reapplyAfterConfig()) repaired++
            } catch (t: Throwable) {
                countFailure(t)
                IosV2Log.failureOnce("battery.reassertAll", t)
            }
        }
        if (repaired > 0) reasserts += repaired
    }

    private inline fun hookSafely(what: String, block: () -> Collection<*>): Boolean {
        return try {
            block().isNotEmpty()
        } catch (t: Throwable) {
            countFailure(t)
            logOnce.once("ios-battery-hook-$what") {
                L.w("$TAG hook $what failed: ${t.javaClass.simpleName}")
            }
            false
        }
    }

    /** A battery view appeared/changed: record it and install or repair, never throw into SystemUI. */
    private fun onBatteryViewHook(param: XC_MethodHook.MethodHookParam) {
        try {
            (param.thisObject as? View)?.let { controllerFor(it) }
        } catch (t: Throwable) {
            countFailure(t)
            IosV2Log.failureOnce("battery.viewHook", t)
        }
    }

    /** One install retry per layout event while the controller is still missing; no scheduled loop. */
    private fun retryOnLayout(param: XC_MethodHook.MethodHookParam) {
        try {
            val view = param.thisObject as? View ?: return
            if (!active) return
            if (synchronized(controllers) { controllers.containsKey(view) }) return
            controllerFor(view)
        } catch (t: Throwable) {
            countFailure(t)
            IosV2Log.failureOnce("battery.onLayout", t)
        }
    }

    private fun onDark(param: XC_MethodHook.MethodHookParam) {
        try {
            // R27: report the callback that actually delivered this tint, not an inferred one.
            val observation = BarTint.observationOf(param.args, param.method.name)
            val color = observation.rawColor
            if (color == 0) return
            BarTint.update(color, param.thisObject, observation = observation)
            (param.thisObject as? View)?.let { applySurfaceTint(it, color) }
        } catch (t: Throwable) {
            countFailure(t)
            IosV2Log.failureOnce("battery.onDark", t)
        }
    }

    /**
     * R7/D7: the callback only reaches the controller that owns this exact surface view, and the value
     * is the element's monochrome tint (never a raw theme colour). The old global `lastTint` applied one
     * bar's colour to a controller created later for another bar.
     */
    private fun applySurfaceTint(view: View, color: Int) {
        controllers[view]?.setTint(BarTint.monochrome(color))
    }

    /** Test seam: the production tint path for one surface view, without the Xposed callback. */
    internal fun onDarkForTest(color: Int, view: View) {
        if (color == 0) return
        BarTint.update(color, view)
        applySurfaceTint(view, color)
    }

    // --------------------------------------------------------------------------------- activate

    /**
     * iOS owns the battery on [rom]. Requires the hook and a v2 battery family; anything else
     * deactivates, so a stale activation can never leave a view replaced.
     *
     * [settings] carries the user's per-icon offset/scale (R7 P4) and takes precedence over
     * [transform], which is the caller-computed fallback; both default to identity.
     */
    @Synchronized
    fun activate(
        context: Context,
        rom: RomAdapter,
        percentInside: Boolean,
        lowThreshold: Int,
        settings: ModuleSettings? = null,
        transform: IosUserTransform = IosUserTransform.IDENTITY
    ) {
        if (!IosV2Profile.batteryFamily(rom.id) || !installedFor(rom.id)) {
            deactivate()
            return
        }
        val app = context.applicationContext ?: context
        this.contextRef = app
        this.romRef = rom
        this.percentInside = percentInside
        this.lowThreshold = resolveLowThreshold(app, lowThreshold)
        this.settingsRef = settings
        this.transformRef = transform
        this.batteryIconId = 0
        this.batteryIconPackage = ""
        this.boltIds = resolveBoltIds(app, rom)
        installs = 0
        reasserts = 0
        // `failures` is process-lifetime on purpose: a class/method that was absent at install time
        // must stay visible in the dump after the first activation resets the volume counters.
        // R7 P5: an in-place re-activation must not install from the previous session's reading if
        // the sticky read fails now. Existing controllers keep their last level via update(null, ...);
        // a new controller stays stock until a real reading arrives.
        lastReading = null
        lastSaver = false
        active = true
        registerReceiver(app)
        // R7 P5: the sticky read decides whether an install is allowed at all (a null reading keeps
        // the stock icon), so read first, install the recorded views, then push the level.
        refresh()
        installRecordedViews()
        refresh()
    }

    /**
     * The framework's own low-battery warning level, validated by [IosMapping.lowThreshold].
     *
     * An unreadable config falls back to the caller's value; both go through the same validator, so
     * an out-of-range value can never become a threshold.
     */
    private fun resolveLowThreshold(context: Context, caller: Int): Int {
        val raw = try {
            val id = context.resources.getIdentifier(LOW_THRESHOLD_RESOURCE, "integer", "android")
            if (id == 0) null else context.resources.getInteger(id)
        } catch (t: Throwable) {
            IosV2Log.failureOnce("battery.lowThreshold", t)
            null
        }
        val resolved = IosMapping.lowThreshold(raw ?: caller)
        if (resolved.fallback) {
            logOnce.once("ios-battery-low-fallback") {
                L.i("$TAG low threshold unreadable - using ${resolved.value}")
            }
        }
        return resolved.value
    }

    private fun resolveBoltIds(context: Context, rom: RomAdapter): IntArray {
        if (IosV2Profile.batteryOwner(rom.id) != IosBatteryOwner.OPLUS) return IntArray(0)
        val ids = ArrayList<Int>(OPLUS_BOLT_NAMES.size)
        for (name in OPLUS_BOLT_NAMES) {
            val id = RomResources.id(context, rom, name)
            if (id != 0) ids.add(id)
        }
        return ids.toIntArray()
    }

    private fun registerReceiver(context: Context) {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        val next = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                refresh()
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(
                    next,
                    filter,
                    null,
                    Handler(Looper.getMainLooper()),
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(next, filter, null, Handler(Looper.getMainLooper()))
            }
            receiver = next
            receiverContext = context
        } catch (t: Throwable) {
            countFailure(t)
            IosV2Log.failureOnce("battery.registerReceiver", t)
            receiver = null
            receiverContext = null
        }
    }

    private fun installRecordedViews() {
        val views = synchronized(seen) { seen.keys.toList() }
        for (view in views) {
            controllerFor(view)
        }
    }

    /** Restores every live battery icon, unregisters the receiver and drops the controllers. */
    @Synchronized
    fun deactivate() {
        active = false
        unregisterReceiver()
        val live = synchronized(controllers) { controllers.values.toList() }
        controllers.clear()
        for (controller in live) {
            try {
                controller.restore()
            } catch (t: Throwable) {
                countFailure(t)
            }
        }
        contextRef = null
        romRef = null
        settingsRef = null
        transformRef = IosUserTransform.IDENTITY
        batteryIconId = 0
        batteryIconPackage = ""
        boltIds = IntArray(0)
        // R18: a fresh activation gets a fresh zero-size retry budget per view.
        synchronized(zeroSizeRefusals) { zeroSizeRefusals.clear() }
        // A fresh activation must read the sticky state again; a stale reading from the previous
        // session could otherwise install a glyph before the bar has a level.
        lastReading = null
        lastSaver = false
    }

    private fun unregisterReceiver() {
        val current = receiver
        val context = receiverContext
        receiver = null
        receiverContext = null
        if (current != null && context != null) {
            try {
                context.unregisterReceiver(current)
            } catch (t: Throwable) {
                IosV2Log.failureOnce("battery.unregisterReceiver", t)
            }
        }
    }

    // ---------------------------------------------------------------------------------- refresh

    /** Re-reads the sticky battery broadcast and the saver state, then updates every controller. */
    fun refresh() {
        if (!active) return
        val context = contextRef ?: return
        val reading = readStickyBattery(context)
        val saver = try {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.isPowerSaveMode ?: false
        } catch (t: Throwable) {
            IosV2Log.failureOnce("battery.powerSave", t)
            false
        }
        if (reading == null) {
            IosV2Log.branchOnce("battery.sticky", "no sticky reading - battery stays stock")
            return
        }
        lastReading = reading
        lastSaver = saver
        lastLevel = reading.level
        lastState = IosMapping.batteryState(
            reading.level, lowThreshold, saver, reading.plugged, reading.status
        ).name
        val live = synchronized(controllers) { controllers.values.toList() }
        for (controller in live) {
            try {
                controller.update(reading, saver)
            } catch (t: Throwable) {
                countFailure(t)
            }
        }
        // R7 P5: a view recorded while the sticky read was missing was deliberately left stock.
        // Now that a reading exists, the install it refused is retried.
        if (lastReading != null) installRecordedViews()
    }

    // ------------------------------------------------------------------------------ controllers

    /**
     * Records [view] and, while active, installs (or retries) its controller.
     *
     * Called from constructors and `onFinishInflate`; the first call often sees a view whose icon child
     * is not inflated yet, so a null image is not an error. The next callback retries.
     */
    private fun controllerFor(view: View): Controller? {
        synchronized(seen) { seen[view] = true }
        val state = synchronized(stateLock) {
            if (!active) return null
            val ctx = contextRef ?: run {
                IosV2Log.branchOnce("battery.context", "context missing - install deferred")
                return null
            }
            val rom = romRef ?: run {
                IosV2Log.branchOnce("battery.rom", "rom missing - install deferred")
                return null
            }
            ActiveState(
                context = ctx,
                rom = rom,
                bolts = boltIds,
                percentInside = percentInside,
                lowThreshold = lowThreshold,
                reading = lastReading,
                saver = lastSaver,
                settings = settingsRef,
                transform = transformRef
            )
        }
        // R7 P5: never install an invisible glyph. A missing sticky reading leaves the stock icon.
        if (state.reading == null) {
            IosV2Log.branchOnce("battery.install", "no reading - stock battery kept")
            return null
        }

        // One synchronized block for the check-and-create, so two hook callbacks cannot both install
        // a controller for the same view (the loser would overwrite the winner's original drawable).
        return synchronized(controllers) {
            val existing = controllers[view]
            if (existing != null) {
                // R7 P5: the constructor values are no longer the live settings; apply them on every
                // re-activation/apply so a scale/toggle change reaches an already-installed icon.
                existing.applySettings(
                    state.settings,
                    state.percentInside,
                    state.lowThreshold,
                    state.transform
                )
                // The OEM binder may have pushed its drawable on configuration/attach; repair in place.
                if (existing.reassert()) reasserts++
                return@synchronized existing
            }

            val image = imageFor(view, state.context, state.rom) ?: return@synchronized null
            // R18: bound the zero-size boot retry. Once this view has burned its four refusals, stop
            // before constructing a controller, so a permanently hidden surface is not retried at all.
            val (stockWidth, stockHeight) = stockSize(image)
            if ((stockWidth <= 0 || stockHeight <= 0) && zeroSizeCapReached(view)) {
                return@synchronized null
            }
            val controller = Controller(
                view,
                image,
                state.bolts,
                state.context,
                state.percentInside,
                state.lowThreshold,
                state.settings,
                state.transform
            )
            controllerCreations++
            // R7 P5: the first reading belongs to the install, exactly as the production path sees it;
            // installing an empty controller would refuse forever and the v2 battery would never draw.
            // R11: a refusal here is the expected boot retry (no reading / zero-size stock slot), so it
            // is counted as a retry with a one-shot reason, not as an unexpected failure.
            if (!controller.install(state.reading, state.saver)) {
                noteInstallRefused(controller)
                return@synchronized null
            }
            installs++
            controllers[view] = controller
            controller
        }
    }

    /** One activation's immutable controller inputs, copied under [stateLock]. */
    private data class ActiveState(
        val context: Context,
        val rom: RomAdapter,
        val bolts: IntArray,
        val percentInside: Boolean,
        val lowThreshold: Int,
        val reading: IosBatteryReading?,
        val saver: Boolean,
        val settings: ModuleSettings?,
        val transform: IosUserTransform
    )

    // ------------------------------------------------------------------ R18 zero-size retry bound

    /**
     * R18: the stock icon box read by both [Controller.install] and the bounded-retry precheck, so the
     * install guard and the cap decision cannot diverge. An intrinsic size wins; a laid-out view size
     * is the fallback, exactly as before.
     */
    private fun stockSize(image: ImageView): Pair<Int, Int> {
        val stock = image.drawable
        val width = stock?.intrinsicWidth?.takeIf { it > 0 } ?: image.width
        val height = stock?.intrinsicHeight?.takeIf { it > 0 } ?: image.height
        return width to height
    }

    private fun zeroSizeCapReached(view: View): Boolean =
        synchronized(zeroSizeRefusals) { (zeroSizeRefusals[view] ?: 0) >= ZERO_SIZE_RETRY_CAP }

    /**
     * R18: record one zero-size refusal for [view].
     *
     * @return false when the view already reached the cap and the refusal must not be counted.
     */
    private fun recordZeroSizeRefusal(view: View): Boolean = synchronized(zeroSizeRefusals) {
        val current = zeroSizeRefusals[view] ?: 0
        if (current >= ZERO_SIZE_RETRY_CAP) return false
        zeroSizeRefusals[view] = current + 1
        true
    }

    /** R18: a real install (positive size) or a deactivation clears this view's retry budget. */
    private fun resetZeroSizeRefusals(view: View) {
        synchronized(zeroSizeRefusals) { zeroSizeRefusals.remove(view) }
    }

    /**
     * The OEM binder pushed its own drawable: [controllerFor] repairs an existing controller in place
     * and counts a real repair, or installs on first sight (after the push, so ours is final).
     */
    private fun reassertFor(view: View) {
        controllerFor(view)
    }

    /** The OxygenOS icon leaf by name, or the AOSP `mBatteryIconView` / first ImageView child. */
    private fun imageFor(view: View, context: Context, rom: RomAdapter): ImageView? {
        val oplus = oplusClass?.isInstance(view) == true || view.javaClass.name == OPLUS_VIEW_CLASS
        if (oplus) {
            val id = oplusIconId(context, rom)
            if (id == 0) return null
            return try {
                view.findViewById<View>(id) as? ImageView
            } catch (t: Throwable) {
                IosV2Log.failureOnce("battery.iconById", t)
                null
            }
        }
        val field = try {
            XposedHelpers.getObjectField(view, "mBatteryIconView") as? ImageView
        } catch (t: Throwable) {
            IosV2Log.failureOnce("battery.iconField", t)
            null
        }
        return field ?: iconFieldByType(view) ?: firstImageView(view)
    }

    /**
     * R17C: the icon leaf by declared field type, when the measured `mBatteryIconView` name is gone.
     *
     * Samsung creates the `ImageView` programmatically and gives it no resource id
     * (`BatteryMeterView.smali:281-291`), so a renamed field would otherwise fall through to
     * [firstImageView]. Every reflection step is guarded; an unreadable field keeps the stock battery.
     */
    internal fun iconFieldByType(view: View): ImageView? {
        var cls: Class<*>? = view.javaClass
        while (cls != null) {
            val fields = try {
                cls.declaredFields
            } catch (t: Throwable) {
                null
            }
            if (fields != null) {
                for (field in fields) {
                    try {
                        if (!ImageView::class.java.isAssignableFrom(field.type)) continue
                        field.isAccessible = true
                        (field.get(view) as? ImageView)?.let { return it }
                    } catch (t: Throwable) {
                        // Per-field failure: skip it and keep looking.
                    }
                }
            }
            cls = try {
                cls.superclass
            } catch (t: Throwable) {
                null
            }
        }
        return null
    }

    private fun oplusIconId(context: Context, rom: RomAdapter): Int {
        val cached = batteryIconId
        if (cached != 0 && batteryIconPackage == rom.systemUiPackage) return cached
        val id = RomResources.id(context, rom, OPLUS_ICON_NAME)
        if (id != 0) {
            batteryIconId = id
            batteryIconPackage = rom.systemUiPackage
        }
        return id
    }

    private fun firstImageView(root: View): ImageView? {
        val group = root as? ViewGroup ?: return null
        val stack = ArrayDeque<View>()
        for (i in 0 until group.childCount) stack.add(group.getChildAt(i))
        while (stack.isNotEmpty()) {
            val view = stack.removeFirst()
            if (view is ImageView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) stack.add(view.getChildAt(i))
            }
        }
        return null
    }

    /** An unexpected failure that threw: keep the exception class and message of the first one (R11). */
    private fun countFailure(t: Throwable) {
        failures++
        firstFailureOnce("failure ${t.javaClass.simpleName}: ${t.message.orEmpty()}")
    }

    /** A missing hook target: a real diagnostic failure, but there is no exception to name. */
    private fun countFailure(reason: String) {
        failures++
        firstFailureOnce("failure $reason")
    }

    /**
     * R11: an expected install refusal, counted separately from [failures]. `Controller.install`
     * returns false until a sticky reading exists and the stock icon has a positive size, and the
     * host retries on every layout/binder event, so these are boot retries, not failures.
     */
    private fun countRetry(reason: String) {
        retries++
        firstFailureOnce("retry $reason")
        IosV2Log.retry("battery.install", reason)
    }

    /** Records and logs the first reason once; compacted to a single token for the dump (R11). */
    private fun firstFailureOnce(reason: String) {
        if (firstFailure != null) return
        firstFailure = reason.replace(Regex("\\s+"), "_").take(120)
        logOnce.once("ios-battery-first-failure") {
            L.w("$TAG first failure: $reason")
        }
    }

    /**
     * Test seam: the accounting `controllerFor` applies when `install` refuses. Production calls this
     * from `controllerFor`; keeping it internal lets a Robolectric test prove a 0x0 stock slot is a
     * retry and not a failure without the Xposed hooks.
     */
    internal fun noteInstallRefused(controller: Controller) {
        val reason = controller.installFailure ?: "install refused"
        // R18: the zero-size boot retry is capped per view; the "no reading" refusal is not capped
        // (it resolves itself as soon as the sticky broadcast arrives) and keeps its reason text.
        if (reason.startsWith("stock size") &&
            !recordZeroSizeRefusal(controller.ownerViewForTest)
        ) {
            return
        }
        countRetry(reason)
    }

    /** Test seam: zero the process-lifetime counters so a test can assert deltas (R11). */
    internal fun resetCountersForTest() {
        installs = 0
        reasserts = 0
        controllerCreations = 0
        retries = 0
        failures = 0
        firstFailure = null
        synchronized(zeroSizeRefusals) { zeroSizeRefusals.clear() }
    }

    /**
     * Test seam (R18): put the object in the state [controllerFor] needs (active, context, ROM, a
     * reading and the defaults) without the sticky read or the receiver. Production [activate] keeps
     * its own semantics; call [deactivate] in a `finally` to restore the process state.
     */
    internal fun activateForTest(
        context: Context,
        rom: RomAdapter,
        reading: IosBatteryReading,
        percentInside: Boolean = false,
        lowThreshold: Int = IosMapping.FALLBACK_LOW_THRESHOLD,
        settings: ModuleSettings? = null,
        transform: IosUserTransform = IosUserTransform.IDENTITY
    ) {
        this.contextRef = context.applicationContext ?: context
        this.romRef = rom
        this.percentInside = percentInside
        this.lowThreshold = lowThreshold
        this.settingsRef = settings
        this.transformRef = transform
        this.boltIds = IntArray(0)
        this.batteryIconId = 0
        this.batteryIconPackage = ""
        this.lastReading = reading
        this.lastSaver = false
        this.lastLevel = reading.level
        this.lastState = IosMapping.batteryState(
            reading.level,
            lowThreshold,
            false,
            reading.plugged,
            reading.status
        ).name
        active = true
    }

    /** Test seam (R18): [controllerFor] through its private entry point, reporting install success. */
    internal fun controllerForForTest(view: View): Boolean = controllerFor(view) != null

    /** Test seam (R7/D7): the controller created for [view], so its per-surface tint is observable. */
    internal fun controllerForTest(view: View): Controller? = controllerFor(view)

    /** Test seam (R18): live controllers (one per installed icon). */
    internal val controllerCountForTest: Int
        get() = synchronized(controllers) { controllers.size }

    /** Test seam (R18): [Controller] instances [controllerFor] constructed (the cap stops these). */
    internal val controllerCreationsForTest: Int get() = controllerCreations

    /**
     * Test seam (R4): publish the constructor-hook results and, R17D, whether the Oplus binder hooked,
     * without Xposed, so the owner rule can be exercised. [installedFlag] keeps the historical
     * any-owner back-compat value; family selection uses [installedFor]. Call with `false, false` in a
     * `finally` to restore the process state.
     */
    internal fun setOwnerHooksForTest(
        oplusHooked: Boolean,
        aospHooked: Boolean,
        oplusBinderHooked: Boolean = false
    ) {
        oplusConstructorHooked = oplusHooked
        aospConstructorHooked = aospHooked
        this.oplusBinderHooked = oplusBinderHooked
        installedFlag = batteryHookInstalled(oplusHooked, aospHooked)
    }

    // -------------------------------------------------------------------------------- diagnostics

    override fun diagnosticLines(): List<String> {
        val views = synchronized(seen) { seen.size }
        return listOf(
            "ios v2 battery: active=$active installed=$installedFlag views=$views " +
                "installs=$installs reasserts=$reasserts retries=$retries failures=$failures " +
                "firstFailure=${firstFailure ?: "none"} level=$lastLevel state=$lastState"
        )
    }

    // -------------------------------------------------------------------------------- controller

    /**
     * One battery icon replacement. Pure Android views and drawables, so it is exercised by
     * `IosBatteryV2Test` without Xposed: [view] is the battery container (bolt children live inside),
     * [image] is the icon leaf.
     */
    internal class Controller(
        private val view: View,
        private val image: ImageView,
        private val boltIds: IntArray = IntArray(0),
        private val context: Context,
        percentInside: Boolean,
        lowThreshold: Int,
        settings: ModuleSettings? = null,
        transform: IosUserTransform = IosUserTransform.IDENTITY
    ) {

        private var original: Drawable? = null
        private var ours: IosGlyphDrawable? = null
        private var visual: IosVisual? = null

        /**
         * The stock icon visibility captured at [install]. The measured OxygenOS
         * `bind$hideBatteryIcon` sets the ImageView visibility to 8 and clears its drawable
         * (`A-oxygenos-names.md:380,392`), so our glyph must be made visible and the captured value
         * restored on [restore].
         */
        private var originalVisibility = View.VISIBLE
        private var reading: IosBatteryReading? = null
        private var saver = false
        // R27-A1: seed the icon's own surface from its stock icons before reading the tint, so the
        // battery follows the bar it lives in instead of the day/night fallback.
        private var tint = run {
            val probe = BarTint.nearestRegisteredRoot(view) ?: view
            BarTint.seedSurface(probe)
            BarTint.fgColor(context, view)
        }
        private val boltVisibility = ArrayList<Pair<View, Int>>()
        private var installedFlag = false

        /** R7 P4/P5: live settings, mutable so a re-activation reaches an installed icon. */
        private var percentInside = percentInside
        private var lowThreshold = lowThreshold
        private var settings = settings
        private var fallbackTransform = transform

        /** The stock slot size captured at [install], the input to the live transform recompute. */
        private var stockWidth = 0
        private var stockHeight = 0

        /** R7 P4: the per-icon transform applied to every visual after [install]. */
        private var userTransform: IosUserTransform = transform

        /** The visual last pushed to the drawable (test seam). */
        val visualForTest: IosVisual? get() = visual

        /** True between [install] and [restore] (test seam). */
        val installedForTest: Boolean get() = installedFlag

        /**
         * R18: the container view this controller owns. Minimal test seam: the per-view zero-size
         * retry budget is keyed by this view, and the refusal accounting needs it without exposing
         * the map itself.
         */
        internal val ownerViewForTest: View get() = view

        /**
         * R11: why [install] last returned false ("no reading" / "stock size 0x0 <= 0"), read by the
         * object's retry accounting and the diagnostic; null after a successful install.
         */
        var installFailure: String? = null
            private set

        /**
         * Captures the stock drawable and size, swaps in our glyph and hides the OEM bolt(s).
         *
         * [initialReading]/[saver] are the first snapshot and are stored before any guard, because the
         * production path ([controllerFor]) constructs the controller and installs it with that state
         * instead of calling [update] first (R7 P5). Returns false (and changes nothing) when there is
         * no battery reading yet (keep the stock icon rather than install an invisible glyph) or the
         * stock size is unusable (C2). R11: each refusal records [installFailure] so the caller counts
         * it as an expected boot retry instead of an unexplained failure.
         */
        fun install(initialReading: IosBatteryReading? = null, saver: Boolean = false): Boolean {
            if (installedFlag) return true
            if (initialReading != null) this.reading = initialReading
            this.saver = saver
            if (reading == null) {
                installFailure = "no reading"
                return false
            }
            val stock = image.drawable
            // R18: the same helper the bounded-retry precheck reads, so the cap and the install guard
            // can never disagree about what "zero size" means.
            val (width, height) = IosBatteryV2.stockSize(image)
            if (width <= 0 || height <= 0) {
                installFailure = "stock size ${width}x${height} <= 0"
                return false
            }

            // The transform depends on the glyph's actual inner box, so it is resolved here once the
            // stock slot is known (R7 P4); a null settings snapshot keeps the caller's fallback.
            stockWidth = width
            stockHeight = height
            userTransform = resolveTransform()
            val next = visualFor()
            // R9: the layout owns the real size, so the drawable fills its artboard-sized leaf; the
            // user scale must not be baked into the drawable transform (that was the slider bug).
            val drawable = IosDrawables.create(
                IosIconKind.BATTERY,
                next,
                width,
                height,
                relativeSize = false,
                captureColorFilter = true
            )
            original = stock
            // `bind$hideBatteryIcon` can leave the leaf GONE with no drawable; capture the stock
            // visibility for restore, then make the icon visible for our glyph.
            originalVisibility = image.visibility
            if (image.visibility != View.VISIBLE) image.visibility = View.VISIBLE
            ours = drawable
            visual = next
            image.setImageDrawable(drawable)
            hideBolts()
            installedFlag = true
            installFailure = null
            // R18: a positive-size install clears this view's zero-size retry budget.
            IosBatteryV2.resetZeroSizeRefusals(view)
            IosSlotLayout.registerBattery(view, image)
            return true
        }

        /**
         * R7 P5: adopt the current settings on an already-installed controller.
         *
         * `percentInside`/`lowThreshold`/the transform were constructor values in P2, so a settings
         * change after the icon was installed never reached it. Recompute from the stock size captured
         * at install and push a fresh visual; before install only the fields are updated.
         */
        fun applySettings(
            settings: ModuleSettings?,
            percentInside: Boolean,
            lowThreshold: Int,
            fallbackTransform: IosUserTransform
        ) {
            this.settings = settings
            this.percentInside = percentInside
            this.lowThreshold = lowThreshold
            this.fallbackTransform = fallbackTransform
            userTransform = if (stockWidth > 0 && stockHeight > 0) {
                resolveTransform()
            } else {
                fallbackTransform
            }
            if (!installedFlag) return
            pushVisual()
            // R9: a live slider tick resizes this registered battery slot; the drawable stays identity.
            IosSlotLayout.reapply(settings)
        }

        /** The system's resolved icon colour; a zero-alpha value is not a colour (M17). */
        fun setTint(color: Int) {
            if (color == 0 || Color.alpha(color) == 0) return
            if (color == tint) return
            tint = color
            if (!installedFlag) return
            pushVisual()
        }

        /** Pushes a new battery snapshot; a null [reading] keeps the last known level. */
        fun update(reading: IosBatteryReading?, saver: Boolean) {
            if (reading != null) this.reading = reading
            this.saver = saver
            if (!installedFlag) return
            pushVisual()
        }

        /**
         * Re-installs our drawable when the OEM binder replaced it, makes the icon visible again
         * (`bind$hideBatteryIcon` sets it to 8) and re-hides the OEM bolt that the
         * `bind$updateChargingView` push made visible again (R7 P5). True only on a real repair.
         */
        fun reassert(): Boolean {
            val drawable = ours ?: return false
            hideBolts()
            var repaired = false
            if (image.visibility != View.VISIBLE) {
                image.visibility = View.VISIBLE
                repaired = true
            }
            if (image.drawable !== drawable) {
                image.setImageDrawable(drawable)
                repaired = true
            }
            // The OEM can rebuild the container params on its own bind; re-assert the R9 slot too.
            IosSlotLayout.registerBattery(view, image)
            return repaired
        }

        /**
         * R17C: Samsung's `BatteryMeterViewController$1.onDensityOrFontScaleChanged` removes the icon,
         * mints a new `SamsungBatteryMeterDrawable` and sets it on the same `ImageView`
         * (`BatteryMeterViewController$1.smali:116-120,265-273`), so the stock glyph and its size
         * changed. Adopt the freshly minted drawable as the new stock and rebuild our glyph at its new
         * size; [restore] then returns the post-configuration stock, not the install-time one.
         *
         * Returns true only when a real rebuild happened. A drawable that is still ours (or absent, or
         * with no usable size) is just re-asserted, exactly as before.
         */
        fun reapplyAfterConfig(): Boolean {
            if (!installedFlag) return false
            val current = image.drawable
            if (current == null || current === ours) return reassert()
            val width = current.intrinsicWidth.takeIf { it > 0 } ?: image.width
            val height = current.intrinsicHeight.takeIf { it > 0 } ?: image.height
            if (width <= 0 || height <= 0) return reassert()

            original = current
            stockWidth = width
            stockHeight = height
            userTransform = resolveTransform()
            val next = visualFor()
            val drawable = IosDrawables.create(
                IosIconKind.BATTERY,
                next,
                width,
                height,
                relativeSize = false,
                captureColorFilter = true
            )
            ours = drawable
            visual = next
            image.setImageDrawable(drawable)
            hideBolts()
            IosSlotLayout.registerBattery(view, image)
            return true
        }

        /** Returns the exact original drawable/visibility and every bolt visibility; the other half of P4's path. */
        fun restore() {
            if (!installedFlag) return
            IosSlotLayout.restoreFor(image)
            image.setImageDrawable(original)
            image.visibility = originalVisibility
            restoreBolts()
            original = null
            ours = null
            visual = null
            installedFlag = false
        }

        private fun visualFor(): IosVisual {
            val snapshot = reading
                ?: return IosVisual(
                    visible = false,
                    tint = tint,
                    percentInside = percentInside,
                    userTransform = userTransform
                )
            return IosMapping.battery(
                snapshot.level,
                lowThreshold,
                saver,
                snapshot.plugged,
                snapshot.status,
                tint,
                percentInside
            ).copy(userTransform = userTransform)
        }

        /** Recomputes the visual from the live fields and hands it to the installed drawable. */
        private fun pushVisual() {
            val next = visualFor()
            visual = next
            ours?.update(next)
        }

        /**
         * R9: the layout owns the scale, so the V2 drawable transform is identity. The caller's
         * fallback is used only when no settings snapshot exists (a test/host seam), never to bake a
         * user scale into the installed drawable. Any failure falls back to identity (C11).
         */
        private fun resolveTransform(): IosUserTransform {
            if (settings == null) return fallbackTransform
            return IosUserTransform(scale = IosGeometry.Relative.V2_DRAW_SCALE)
        }

        /**
         * Hides every OEM bolt and records its original visibility once, so [reassert] is idempotent
         * and [restore] can never restore a GONE we wrote ourselves.
         */
        private fun hideBolts() {
            if (boltIds.isEmpty()) return
            for (id in boltIds) {
                val bolt = try {
                    view.findViewById<View>(id)
                } catch (t: Throwable) {
                    IosV2Log.failureOnce("battery.boltById", t)
                    null
                }
                if (bolt == null) continue
                val recorded = boltVisibility.firstOrNull { it.first === bolt }
                if (recorded == null) {
                    boltVisibility.add(bolt to bolt.visibility)
                }
                if (bolt.visibility != View.GONE) bolt.visibility = View.GONE
            }
        }

        private fun restoreBolts() {
            for ((bolt, visibility) in boltVisibility) {
                try {
                    bolt.visibility = visibility
                } catch (t: Throwable) {
                    IosV2Log.failureOnce("battery.restoreBolt", t)
                }
            }
            boltVisibility.clear()
        }
    }
}

/**
 * R7 P5: the battery owner exists only when a constructor hook was really installed. A class that was
 * merely found is not enough; otherwise the V2 route could be picked with a battery that never binds.
 * R4: this stays the "either owner" back-compat result; selection uses
 * [IosV2Profile.batteryOwnerInstalled] per family.
 */
internal fun batteryHookInstalled(oplusConstructorHook: Boolean, aospConstructorHook: Boolean): Boolean =
    oplusConstructorHook || aospConstructorHook

/** R4: the battery classes the install pass may probe on a family. */
internal enum class IosBatteryProbe { OPLUS_VIEW, OPLUS_BINDER, AOSP_VIEW }

/**
 * R4: which measured battery classes to probe for [familyId].
 *
 * OxygenOS and ColorOS/realme probe the Oplus view + binder and then the AOSP view exactly as before;
 * Samsung probes only its own AOSP-shaped view (so the absent Oplus classes never appear as `missing:`
 * or as failures); an empty/unknown family keeps the historical any-class probe.
 */
internal fun batteryProbePlan(familyId: String): List<IosBatteryProbe> = when (familyId) {
    "oxygenos", "coloros" -> listOf(
        IosBatteryProbe.OPLUS_VIEW,
        IosBatteryProbe.OPLUS_BINDER,
        IosBatteryProbe.AOSP_VIEW
    )
    "samsung" -> listOf(IosBatteryProbe.AOSP_VIEW)
    else -> listOf(
        IosBatteryProbe.OPLUS_VIEW,
        IosBatteryProbe.OPLUS_BINDER,
        IosBatteryProbe.AOSP_VIEW
    )
}
