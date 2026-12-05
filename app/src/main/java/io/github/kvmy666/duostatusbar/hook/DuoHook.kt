package io.github.kvmy666.duostatusbar.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.Breadcrumb
import io.github.kvmy666.duostatusbar.hook.events.flashlightStateFromDispatch
import io.github.kvmy666.duostatusbar.hook.rom.CapabilityLog
import io.github.kvmy666.duostatusbar.hook.rom.CapabilityTable
import io.github.kvmy666.duostatusbar.hook.rom.OplusMarker
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.rom.RomDetection
import io.github.kvmy666.duostatusbar.hook.rom.RomMarkers
import io.github.kvmy666.duostatusbar.hook.rom.RomResolver
import io.github.kvmy666.duostatusbar.hook.rom.RomResources
import io.github.kvmy666.duostatusbar.hook.surface.StatusSurface
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceRegistry
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceSnapshot
import io.github.kvmy666.duostatusbar.hook.v3.Decision
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BirthWatcher
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Capabilities
import io.github.kvmy666.duostatusbar.hook.v3.IosV3CrashGuard
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HeaderLocator
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Runtime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.trace.PullTrace
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.SettingsBridge
import io.github.kvmy666.duostatusbar.ui.RestartPolicy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fires [onReady] once, as soon as [view] is attached, shown and laid out with a real box.
 *
 * The shade header is built before the shade opens, and its icon area is 0x0/GONE until the panel
 * expands (measured A/B: `split_shade_status_bar vis=4`, `shade_header_system_icons 136x63 vis=0`).
 * A `post` at capture time therefore attached too early and the bounded retry expired long before the
 * first open. This waits for the header itself to become usable; the host retry stays as the fallback.
 */
internal class ShadeHeaderTrigger(
    private val view: View,
    private val onReady: (View) -> Unit
) {
    private var armed = false
    private var fired = false

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (isReady()) fire()
        true
    }

    private val layoutChange = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (isReady()) fire()
    }

    fun arm() {
        if (armed) return
        armed = true
        try {
            view.viewTreeObserver.addOnPreDrawListener(preDraw)
            view.addOnLayoutChangeListener(layoutChange)
        } catch (t: Throwable) {
            L.w("shade header trigger arm: ${t.javaClass.simpleName}: ${t.message}")
            detach()
        }
    }

    fun detach() {
        armed = false
        try {
            view.viewTreeObserver.removeOnPreDrawListener(preDraw)
        } catch (_: Throwable) {
        }
        try {
            view.removeOnLayoutChangeListener(layoutChange)
        } catch (_: Throwable) {
        }
    }

    private fun isReady(): Boolean = try {
        view.isAttachedToWindow && view.isShown && view.width > 0 && view.height > 0
    } catch (_: Throwable) {
        false
    }

    private fun fire() {
        if (fired) return
        fired = true
        detach()
        L.i("shade header trigger: ready (${view.width}x${view.height})")
        try {
            onReady(view)
        } catch (t: Throwable) {
            L.w("shade header trigger: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}

/**
 * Phase 3 entry point for the SystemUI process.
 *
 * Finds the status bar the same OEM-agnostic way the Phase 0 probe did — by watching
 * `WindowManagerImpl.addView` for the window whose layout params say `TYPE_STATUS_BAR` — then hands
 * that view to [DuoIconHost] and starts [DuoStateMonitor].
 *
 * The status bar is inflated a few seconds into boot, so the attach is retried on a short schedule;
 * if it never succeeds nothing is hidden and the stock status bar is untouched (FR-21).
 */
class DuoHook(private val lp: XC_LoadPackage.LoadPackageParam) {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * R4/D8: the one owner of every surface root. The old fields below stay as the view references the
     * rest of the hook needs, but every replacement is recorded here so a rotation, a second shade
     * window or a re-inflated keyguard strip is a real re-adoption (and re-arms the hide budget), not a
     * silently ignored callback.
     */
    private val surfaces = SurfaceRegistry()

    /**
     * True while an [scheduleAttach] callback is queued or retrying. A status sampled inside the first
     * 2.5 s delay must say `attached=pending` instead of the indistinguishable `attached=false`.
     */
    @Volatile
    private var attachPending = false

    /**
     * Defense in depth for a direct [install] call: MainHook owns the per-process claim
     * ([ProcessState.claimInstall]), so this only stops the same host instance from running its install
     * body twice. A failed install leaves it set; MainHook's claim reset is what allows a retry with a
     * fresh host, which is the path that matters.
     */
    private val installEntered = AtomicBoolean(false)

    /**
     * R3 A6: the one cached feature snapshot every Duo/iOS entry point checks. It is recomputed in
     * [start], [enable], [settingsApply] and after an attach, never inside a hot hook.
     */
    private var features: FeatureSet =
        FeatureSet(BarOwner.NONE, DuoRenderer.NONE, emptySet(), SharedHook.entries.toSet())

    /** The settings revision whose [featureLogLine] was already written, so boot/apply log once. */
    private var loggedFeatureRevision: Long = Long.MIN_VALUE
    private var loggedFeatureOwner: BarOwner? = null

    /**
     * R36b-P1: the owner frozen at the first authoritative settings read in this process. A live
     * settings change may only ask for another owner; it cannot change the runtime without a restart.
     */
    private val modeFreeze = ModeFreeze()

    /** The owner a live settings change asked for but this process keeps frozen; null when none. */
    @Volatile
    private var modePending: BarOwner? = null

    /** The Duo-only registrations that are currently installed; diffed on every feature change. */
    private val registrations = RegistrationSet<DuoRegistration, () -> Unit>(
        installer = { installDuoRegistration(it) },
        uninstaller = { remove -> remove() }
    )

    /**
     * The boot hook set (shade header, vendor QS cluster, icon container, tint, orientation) is installed
     * once per process. A live enable re-enters [enable] and must not double every callback.
     */
    private val hooksInstalled = AtomicBoolean(false)

    /** The one pending post-shade-layout pass, so overlapping layout passes do not stack settles. */
    private var shadeSettle: Runnable? = null

    /** R3 A6: the header attach is attempted at most once per settle, not on every layout tick. */
    private var shadeSettleHeaderAttempted = false

    /** Panel expansion state from SystemUI; authoritative for main/extras visibility. */
    private var qsExpanded = false
    private var notificationExpanded = false
    private var shadedOrQsExpanded = false

    /** True only after the per-panel callback installed. Without it, keep attach fallback ownership. */
    @Volatile
    private var panelHookInstalled = false

    /** Last logged panel owner, so owner changes are logged once instead of every panel event. */
    private var lastPanelOwner: String? = null

    /** The shade window that already owns the one layout listener. */
    private var shadeLayoutWindow: View? = null

    /** The one shared shade layout listener, kept so it can be removed when no owner remains (D). */
    private var shadeLayoutListener: View.OnLayoutChangeListener? = null

    /**
     * The status-bar layout listener is installed once per root. A live disable/re-enable must not
     * stack a second listener on the same view: every extra callback runs the hide pass on every
     * status-bar layout, which is the same 1 Hz battery drain the single listener already avoids.
     */
    private var layoutListenerRoot: View? = null
    private var layoutListener: View.OnLayoutChangeListener? = null

    /**
     * A context to read the settings and register the settings receiver with. It is the [Application]
     * once one exists, and the status-bar window's own context on a ROM where the module is injected
     * after the Application was created (see [start]).
     */
    private var app: Context? = null
    private var host: DuoIconHost? = null

    /**
     * R36b-P2b: the Duo runtime that owns the bar while [Mode.DUO] is current. It replaces the legacy
     * per-surface [DuoIconHost] attach; [host] stays null and is torn down until P2e deletes the legacy
     * code. [lastDuoSettings] is the last settings snapshot the factory/settings path handed it.
     */
    private var duoRuntime: DuoRuntime? = null
    private var lastDuoSettings: ModuleSettings? = null

    /** R3 A6: the same bound for the plain-Duo extra bars, which had no throttle at all. */
    private var lastDuoExtraAttachAt = 0L

    /** The orientation whose settings are currently applied, so a config change can switch sets. */
    private var appliedOrientation = Configuration.ORIENTATION_UNDEFINED

    /** The next [settingsApply] came from a rotation, so the saved size for that orientation is drawn. */
    private val orientationPending = AtomicBoolean(false)
    private var monitor: DuoStateMonitor? = null
    private var statusBarRoot: View? = null

    /**
     * R34/B4: the one-shot deferred iOS start waiting for the home bar's next pre-draw, plus the
     * view/listener used to cancel it. It serves the late FIRST transition - the first authoritative
     * read arrives through the settings receiver after an unreachable boot, while the key still holds
     * the install-time legacy Duo owner - not a post-freeze live switch. Pre-draw runs after
     * measure/layout, so v3 measures the stock row that [stopDuoRuntime] restored, not the row Duo's
     * hides were still zeroing.
     */
    private var deferredIosStart: Runnable? = null
    private var deferredIosRoot: View? = null
    private var deferredIosPreDraw: ViewTreeObserver.OnPreDrawListener? = null

    /** How many unreachable-provider re-reads have been scheduled since the last successful read. */
    private var settingsRereadAttempt = 0

    /**
     * R29: the v3 runtime built by the master key's IOS factory, and the settings it was started with.
     * Both are null while the beta is off; the key owns their lifetime.
     */
    @Volatile private var v3: IosV3Runtime? = null
    @Volatile private var v3Settings: ModuleSettings? = null

    /** Re-entrancy guard for the v3 attach pass (the HOME root read adopts the bar and re-enters). */
    @Volatile private var v3AttachRunning = false

    /**
     * R34 A3 fix 1: the coalesced attach after a real icon birth. The `onViewAdded` hook may fire for
     * a burst of icons in one populating pass, so the generation is bumped once and the attach runs on
     * the next main-loop turn instead of synchronously per icon.
     */
    private val birthAttachRunnable = Runnable {
        // R34 fix C: a queued birth attach must not run against a stopped/other-mode owner.
        if (!IosV3Status.active || !features.iosRuntime) return@Runnable
        IosV3Status.noteRowBirth()
        v3Attach()
    }

    /**
     * R31b fix 4: the one crash guard for this SystemUI process. Created lazily on the first settings
     * decision; [IosV3CrashGuard.begin] is idempotent per process for a beta value and re-evaluates
     * when the beta flips (never on an unrelated settings revision).
     */
    @Volatile private var v3CrashGuardInstance: IosV3CrashGuard? = null

    /** One health note post per process, so repeated settings applies cannot stack timers. */
    private val v3HealthyScheduled = AtomicBoolean(false)

    /** The one queued slow re-read while the boot gate waits for an unreachable provider. */
    private var gateRetry: Runnable? = null

    /** How many slow gate re-reads have been posted; feeds [GateRetry.delayFor] and is reset on cancel. */
    private var gateRetryAttempt = 0

    /** One-shot logging gates, so a repeated apply does not flood the report with the same cause. */
    private val logOnce = LogOnce()

    /** Wall-clock ms of the last restart broadcast accepted by this process, for per-process debounce. */
    @Volatile private var lastRestartRequestAt = 0L

    /**
     * The keyguard/shade window (FR-03b). On the lock screen the `StatusBar` window still draws our
     * element, but the keyguard's own status bar is a *second* bar in this window and sits on top of
     * it, so its stock icons have to be hidden too or the lock screen shows both.
     */
    private var shadeRoot: View? = null

    /** The pulled-down shade's header, handed over by [hookShadeHeader]. */
    private var shadeHeader: View? = null

    /** Waits for a captured header to be shown and laid out before the first attach. */
    private var shadeHeaderTrigger: ShadeHeaderTrigger? = null

    /**
     * The keyguard bar's own icon strip inside the shade window (FR-03b). Resolved from the adapter's
     * `keyguardContainerId`, never guessed. The refresh roots provider reads it live, so a strip that
     * is inflated after the window was adopted is still picked up.
     */
    private var keyguardRoot: View? = null

    /** Sends status and the one-shot diagnostic dump to the app. */
    private val reporter = HookReporter(
        { statusBarRoot },
        { duoRuntime?.duo ?: host?.duo },
        // The shade/keyguard window and the shade header are separate windows the status-bar dump never
        // reaches; their tree is what shows where the shade element actually sits (Issue #1).
        { listOf("shade window" to shadeRoot, "shade header" to shadeHeader) },
        // Read live: a status sampled during the attach delay must say `pending`, not `false`.
        { attachPending },
        // R27: the directly adopted keyguard root is more reliable than the structural fallback.
        { keyguardRootForDiagnostics() },
        // R27: the hide ledger and both surface registries feed the gated iOS dump. The host may be
        // null (iOS mode tears the Duo host down), in which case the dump keeps the live inference.
        { host?.hideFactsForDiagnostics().orEmpty() },
        { surfaceSnapshotForDiagnostics() },
        { host?.surfaceSnapshotForDiagnostics().orEmpty() },
        // R36b-P1: the pending owner word for the app status line (`off` for NONE).
        { modePending?.let { ModeFreeze.modeName(it) } }
    )

    /**
     * The ROM adapter, used only to resolve resource ids against SystemUI's package.
     *
     * A plain field, not `lazy`: the SystemUI markers need a context to read the installed APK/class, and
     * a lazy initializer that happened to run before `app` existed would freeze the UNKNOWN result for
     * the whole process. It starts as the UNKNOWN resolution (old brand behaviour) and [start] reassigns
     * it as soon as a context exists. The first use happens inside hooks, after [start].
     *
     * R17D: [install] also re-resolves it from the host classloader ([OplusMarker]) before the
     * family-gated iOS battery install, so a realme/ColorOS SystemUI is already `coloros` there. The
     * same record is passed to [RomResolver.noteInstallMarkers], so [start] and every later context
     * caller merge it. That resolution needs no context and is oxygenOS-neutral: OxygenOS ignores
     * markers, so CPH2747's adapter is byte-identical with and without one.
     */
    private var rom: RomAdapter = RomDetection.forThisRom(
        Build.MANUFACTURER.orEmpty(),
        Build.BRAND.orEmpty(),
        Build.PRODUCT.orEmpty(),
        Build.DISPLAY.orEmpty(),
        Build.VERSION.SDK_INT,
        RomMarkers.UNKNOWN
    )

    /**
     * The debounced "settings changed" apply. A drag on the app's size/position slider broadcasts on
     * every tick; running the whole re-read for each one puts a burst of binder calls on System UI's
     * main thread. Waiting for the burst to settle keeps the bar responsive and, more importantly,
     * keeps the watchdog from restarting System UI.
     */
    private val settingsApply = Runnable {
        val ctx = app ?: return@Runnable
        L.guard("DuoHook settings changed") {
            // R36 P0: the only other switch read (a settings change), never per frame.
            DuoProbe.apply(ctx, lp.classLoader)
            // R34/B4: a newer apply owns the decision; a pending live Duo->iOS start must not fire
            // after this read and override it.
            cancelDeferredIosStart()
            val applySavedSize = orientationPending.getAndSet(false)
            val guard = DuoGuard(ctx)
            // One immutable session per apply: stage, settings, override, revision and authority all
            // come from the same read. There is deliberately no second provider read here.
            val snap = guard.session(IosAvailability.effective())
            val stage = snap.stage
            val override = snap.override
            val snapshot = snap.settings
            // R6/D13/D14: an explicit iOS-off is a turn-off even when no iOS owner is live (for
            // example after an activation failure fell back to Duo), so it clears the refusal and a
            // later request can try the route again. Only an authoritative answer may do that: a
            // LAST_GOOD/NONE snapshot must not erase a recorded route failure.
            if (snap.authoritative && snapshot != null && !snapshot.iosMode) {
                IosAvailability.routeFailed = false
            }
            // C11: a live iOS owner counts as an element for the unreachable keep decision, so an
            // outage cannot silently release the element.
            val iosLive = IosV3Status.active ||
                ModeKeyController.current() == Mode.IOS
            if (snapshot == null && !snap.authoritative) {
                // Fail off: an unreachable settings provider must not leave the trace recording.
                PullTrace.enabled = false
                // NONE or REJECTED: there is no settings answer to apply. That is not an off, so keep
                // the live element and re-read instead of tearing anything down (C11). With an element
                // the fast budget is used, exactly like the old KEEP/WAIT split; without one the slow
                // boot re-read is used.
                if (applySavedSize) orientationPending.set(true)
                if (duoRuntime?.duo != null || host?.duo != null || iosLive) scheduleSettingsReread() else scheduleGateRetry(ctx)
                reporter.report(ctx, stage, null, features.owner)
                return@guard
            }
            // R33: iOS mode always means the v3 engine. There is no beta opt-in and no V2 fallback:
            // every live settings change (a drag included) takes this branch without restarting the key
            // or the engines. A tripped crash guard keeps the stock bar instead of starting V2.
            val iosSettings = snapshot ?: ModuleSettings.DEFAULT
            // R36b-P1: the owner was frozen at the first authoritative read; a live settings change
            // may only ask for another owner. `next` is the frozen owner's set (or the provisional
            // derived set while the process has no authoritative answer yet).
            val next = frozenFeatures(snap, snapshot)
            // Kill switch (settings/DuoPrefs.kt:27-29): `duo_statusbar_stage 0` is the safety exception
            // and tears a live Duo/iOS runtime down now. It is not an app mode change, so it does not
            // wait for a restart; the override 1/2 force-on and app mode changes stay frozen (pending).
            if (snap.source == SettingsSource.ADB_OVERRIDE && snap.override == DuoGuard.OFF) {
                // frozenFeatures already forced the owner; repeat the idempotent force so this kill
                // branch owns its own state and cannot leave a pending request behind.
                modeFreeze.force(BarOwner.NONE)
                if (ModeKeyController.current() == Mode.IOS) leaveV3()
                commitFeatures(stage, snapshot, override, next, snap.revision)
                stopDuoRuntime()
                applyDuoRegistrations()
                reporter.report(ctx, stage, snapshot, features.owner)
                return@guard
            }
            if (modePending != null && modeFreeze.current() == BarOwner.NONE) {
                // Nothing is installed in a frozen-off process: report the pending request and keep
                // the stock bar instead of starting the requested runtime.
                reporter.report(ctx, stage, snapshot, features.owner)
                return@guard
            }
            val v3Wanted = next.iosRuntime
            // Track the constant engine identity, never the settings revision: DuoPrefs bumps the
            // revision on every save, so an unrelated change could clear a trip. The guard is always
            // called with `true` because v3 is now the only iOS path.
            val guardDecision = beginV3Guard(ctx, true)
            val v3Allowed = guardDecision == Decision.Enabled
            PullTrace.enabled = iosSettings.v3PullTrace && v3Allowed
            v3Settings = iosSettings
            IosV3Status.beta = v3Allowed
            if (v3Wanted && v3Allowed) {
                commitFeatures(stage, snapshot, override, next, snap.revision)
                logOnce.once("settings-ios-v3-on") { L.i("settings apply: iOS v3 on") }
                IosAvailability.routeFailed = false
                // R34/B4: capture the live Duo owner before stopDuoRuntime() drops it. Only the late
                // first transition after an unreachable boot needs the release-before-measure
                // deferral; a boot/OFF start has no prior Duo owner and stays synchronous.
                val wasDuo = duoRuntime?.duo != null || host?.duo != null || ModeKeyController.current() == Mode.DUO
                // Mutual exclusivity (rule 7, A6): no Duo host, monitor, hook or listener survives.
                stopDuoRuntime()
                installHooksOnce()
                // The post-enter body is one function so the synchronous and deferred starts cannot
                // drift: proof refusal, commit, applySettings/refreshTints, registrations and report.
                fun finishIosStart() {
                    if (ModeKeyController.current() != Mode.IOS) {
                        // R31d fix 1 review: install before the key starts the runtime so the very
                        // first v3 attach is already covered by the birth signal.
                        installV3BirthWatcher()
                        val proof = ModeKeyController.enter(Mode.IOS)
                        if (!proof.built) {
                            // Honest refusal: no block exists, so nothing may claim IOS. Only the
                            // live owner is stopped and reported as such.
                            v3 = null
                            IosV3Status.active = false
                            logOnce.once("settings-ios-v3-refused") {
                                L.w("settings apply: iOS v3 refused - stock bar kept")
                            }
                            commitFeatures(stage, snapshot, override, next.stopped(), snap.revision)
                            reportIosCapability(ctx, iosSettings.revision)
                            reporter.report(ctx, stage, iosSettings, features.owner)
                            return
                        }
                        // The key's legacy stop mutated `features`; re-commit the same answer so
                        // the diagnostics line names the owner that is actually attached.
                        commitFeatures(stage, snapshot, override, next, snap.revision)
                    }
                    // applySettings re-runs the attach pass itself; a second attach here is a duplicate.
                    v3?.applySettings(iosSettings)
                    v3?.refreshTints()
                    applyDuoRegistrations()
                    settingsRereadAttempt = 0
                    reportIosCapability(ctx, iosSettings.revision)
                    reporter.report(ctx, stage, iosSettings, features.owner)
                    if (v3 != null) scheduleV3Healthy(ctx)
                }
                if (wasDuo && ModeKeyController.current() != Mode.IOS) {
                    // R34/B4: stopDuoRuntime() above restored the stock row. Let the next pre-draw
                    // (after that row is measured) start v3, so its first attachPass sees the restored
                    // stock home row instead of measuring while Duo's hides are still applied.
                    // R36b-P1: only the late first transition after an unreachable boot reaches this;
                    // a post-freeze mode change never does.
                    scheduleDeferredIosStart { L.guard("DuoHook deferred iOS start") { finishIosStart() } }
                } else {
                    finishIosStart()
                }
                return@guard
            }

            if (v3Wanted) {
                // The guard refused this process. Keep the stock bar (owner NONE) and report; never
                // start V2 and never start Duo for a refused iOS request.
                logOnce.once("settings-ios-v3-guard") {
                    val line = runCatching { v3CrashGuard(ctx).statusLine() }.getOrNull()
                        ?: "v3 guard: tripped reason=unknown"
                    L.w("settings apply: iOS v3 disabled by guard - stock bar kept ($line)")
                }
                if (ModeKeyController.current() == Mode.IOS) leaveV3()
                // A live Duo owner from the previous apply must stop before the stopped() commit,
                // otherwise the bar keeps drawing Duo while the reported owner becomes NONE. The key
                // already holds DUO here, so leaveV3() alone would skip the Duo teardown.
                val refused = next.stopped()
                stopDuoRuntime(refused)
                v3 = null
                IosV3Status.active = false
                commitFeatures(stage, snapshot, override, refused, snap.revision)
                reportIosCapability(ctx, iosSettings.revision)
                reporter.report(ctx, stage, iosSettings, features.owner)
                return@guard
            }

            // R36b-P1: this is the frozen Duo/off path, not a live iOS-off switch. The frozen owner
            // cannot leave iOS here, so no v3 teardown is performed.
            // C11: decide the action before touching the live iOS attachment. An unreachable provider
            // reads as DEFAULT (owner NONE), and the old order tore iOS down for that - exactly the
            // "unreachable looks like off" regression.
            val action = settingsApplyAction(
                stage,
                override != null,
                snap.unreachable,
                snap.source == SettingsSource.BRIDGE,
                // BUG D: only a real Duo element counts. A live iOS host made this true, so switching
                // iOS off for Duo read as REFRESH and the never-recreated Duo host stayed absent.
                duoRuntime?.duo != null || host?.duo != null,
                iosLive,
                snap.authoritative
            )
            if (next.owner == BarOwner.NONE && action == SettingsApplyAction.KEEP_UNREACHABLE) {
                // A non-authoritative snapshot must never be applied as an off; keep the current
                // settings until a read succeeds. Do not consume a pending rotation apply either -
                // the next successful read still has to draw it.
                if (applySavedSize) orientationPending.set(true)
                scheduleSettingsReread()
                reporter.report(ctx, stage, null, features.owner)
                return@guard
            }
            if (action == SettingsApplyAction.WAIT_UNREACHABLE) {
                // Gated boot with no owner and an unreachable provider: never commit DEFAULT (that would
                // look like a real off). Keep the current state and re-read on the capped slow schedule.
                scheduleGateRetry(ctx)
                reporter.report(ctx, stage, null, features.owner)
                return@guard
            }
            // R36b-P1: no live iOS teardown here. The frozen owner is DUO or NONE on this path, and a
            // frozen-off process never started iOS; the mode change itself waits for a restart.
            // BUG-4: the renderer the live element was created with, before either commit below moves
            // the cached feature set to the newly read stage.
            val liveRenderer = features.renderer
            commitFeatures(stage, snapshot, override, next, snap.revision)
            if (!next.duoRuntime) {
                if (!snap.authoritative) {
                    // C11: a LAST_GOOD/NONE/REJECTED snapshot is not an off answer. Never tear the
                    // live element down for it.
                    if (applySavedSize) orientationPending.set(true)
                    scheduleSettingsReread()
                    reporter.report(ctx, stage, snapshot, features.owner)
                    return@guard
                }
                settingsRereadAttempt = 0
                logOnce.once("settings-off-teardown") {
                    L.i("settings apply: stage OFF from the settings source - tearing down (stock icons restored)")
                }
                stopDuoRuntime()
                applyDuoRegistrations()
                reporter.report(ctx, stage, snapshot, features.owner)
                return@guard
            }
            settingsRereadAttempt = 0
            // Reuse the same session; refreshSettings must not perform another provider read.
            val settings = host?.refreshSettings(applySavedSize, snap) ?: snapshot
            // Trust the frozen owner when the refreshed settings differ from the snapshot above (a
            // live settings write can land between the session and the refresh); only the non-mode
            // features follow the refreshed settings.
            val frozen = modeFreeze.current()
            val refreshed = if (frozen != null) {
                featureSetForFrozen(settings, override, iosReady(settings), frozen)
            } else {
                // Provisional only: no authoritative read has frozen the process yet.
                featureSetFor(settings, override, iosReady(settings), false)
            }
            commitFeatures(stage, settings, override, refreshed, snap.revision)
            if (!refreshed.duoRuntime) {
                if (!snap.authoritative) {
                    if (applySavedSize) orientationPending.set(true)
                    scheduleSettingsReread()
                    reporter.report(ctx, stage, settings, features.owner)
                    return@guard
                }
                stopDuoRuntime()
                applyDuoRegistrations()
                reporter.report(ctx, stage, settings, features.owner)
                return@guard
            }
            // BUG D: a REFRESH with no Duo runtime at all must build one instead of poking a null monitor.
            if (duoRuntime == null) {
                if (iosLive) {
                    logOnce.once("mode-ios-duo-reattach") {
                        L.i("mode ios -> duo: attaching the Duo runtime")
                    }
                }
                lastDuoSettings = settings
                enable(ctx, attempt = 0)
                reporter.report(ctx, stage, settings, features.owner)
                return@guard
            }
            // BUG-4: a live stage change (2 -> 1 or 1 -> 2) resolves a different renderer. Rebuild the
            // element with the same safe teardown + fresh attach path; the fresh attach reads the
            // current stage, so it creates the right renderer without a System UI restart. Stage 0
            // already returned above on its existing teardown path.
            val duoHost = host
            if (refreshed.owner == BarOwner.DUO && duoHost != null &&
                LiveApply.needsRendererRebuild(liveRenderer, refreshed.renderer, duoHost.duo != null)
            ) {
                val root = liveStatusBarRoot()
                if (root == null) {
                    L.w("renderer change with no attached status-bar window - will retry")
                    // commitFeatures already moved the cached renderer to the new stage, so the retry
                    // would return early on the live element; keep the plan for attach() to consume.
                    duoHost.requestRebuild(LiveRebuild.ENGINE)
                    scheduleAttach(attempt = 0)
                    reporter.report(ctx, stage, settings, features.owner)
                    return@guard
                }
                L.i("renderer change: stage=$stage ${liveRenderer.tag} -> ${refreshed.renderer.tag}")
                if (!duoHost.rebuildForLiveSettings(root, LiveRebuild.ENGINE, snap)) {
                    L.w("renderer rebuild failed - retrying the attach (no restart)")
                    scheduleAttach(attempt = 0)
                    reporter.report(ctx, stage, settings, features.owner)
                    return@guard
                }
                // The rebuild dropped every extra bar with the old element; rebuild them exactly as the
                // existing settings-rebuild branch does.
                lastDuoExtraAttachAt = 0L
                shadeRoot?.let { attachExtraBars(it) }
                host?.setMainBarVisible(!shadedOrQsExpanded)
                if (qsExpanded || notificationExpanded) {
                    host?.setPanelOwner(if (qsExpanded) "qs header" else "shade header")
                }
            }
            when (action) {
                // R36b-P1: TEARDOWN deliberately does nothing here. A frozen DUO process with a
                // requested off would otherwise stop the runtime the freeze must keep; a frozen NONE
                // process has nothing to stop. The off path above already restored the stock bar when
                // appropriate. The branch stays only so this enum dispatch is exhaustive.
                SettingsApplyAction.TEARDOWN -> Unit
                // Switched on live: install the shared boot hook set first, then attach. enable()
                // installs them behind its one-shot guard and schedules the attach itself.
                SettingsApplyAction.ENABLE -> enable(ctx, attempt = 0)
                SettingsApplyAction.REFRESH -> {
                    // A design/engine/live-size change is applied in-process: the host replaces its
                    // element (fresh view, fresh art) instead of restarting System UI. Do this before
                    // the monitor refresh so the new element receives the current state.
                    val liveHost = host
                    if (liveHost != null && liveHost.hasPendingRebuild()) {
                        val root = liveStatusBarRoot()
                        if (root == null) {
                            // Never tear the working element down for a rebuild that has no window to
                            // draw into. The pending flag stays set; the next apply/attach retries.
                            L.w("live settings change with no attached status-bar window - will retry")
                            scheduleAttach(attempt = 0)
                            reporter.report(ctx, stage, settings, features.owner)
                            return@guard
                        }
                        if (!liveHost.rebuildForLiveSettings(root, snapshot = snap)) {
                            L.w("live settings rebuild failed - retrying the attach (no restart)")
                            scheduleAttach(attempt = 0)
                            reporter.report(ctx, stage, settings, features.owner)
                            return@guard
                        }
                        // The rebuild dropped every extra bar with the old element; rebuild them from
                        // the current windows exactly as the attach path does.
                        lastDuoExtraAttachAt = 0L
                        shadeRoot?.let { attachExtraBars(it) }
                        host?.setMainBarVisible(!shadedOrQsExpanded)
                        if (qsExpanded || notificationExpanded) {
                            host?.setPanelOwner(if (qsExpanded) "qs header" else "shade header")
                        }
                    }
                    val duoSettings = settings ?: lastDuoSettings ?: ModuleSettings.DEFAULT
                    lastDuoSettings = duoSettings
                    duoRuntime?.onSettingsChanged(duoSettings)
                    duoRuntime?.requestAttach()
                    applyDuoRegistrations()
                }
                SettingsApplyAction.KEEP_UNREACHABLE -> Unit
                // Defense in depth: the no-owner case returns above, but if this action ever reaches the
                // final diff it must still re-read instead of committing an off.
                SettingsApplyAction.WAIT_UNREACHABLE -> scheduleGateRetry(ctx)
            }
            reporter.report(ctx, stage, settings, features.owner)
        }
    }

    /**
     * Schedules the slow re-read used when the boot gate found an unreachable provider and no owner.
     *
     * An unreachable provider is not an authoritative off: the module must not latch off just because
     * the first reads failed. The wait is capped ([GateRetry.capMs]) and never posts twice at once. The
     * retry enters [enable] with the fast boot budget exhausted, so it skips the fast loop and the
     * heartbeat but still installs the hooks and attaches when the provider recovers - no System UI
     * restart.
     */
    private fun scheduleGateRetry(ctx: Context) {
        if (gateRetry != null) return
        val delay = GateRetry.delayFor(gateRetryAttempt)
        gateRetryAttempt++
        logOnce.once("settings-gate-retry") {
            L.w("settings provider unreachable - not off; re-reading in $delay ms (no System UI restart)")
        }
        val runnable = Runnable {
            gateRetry = null
            L.guard("DuoHook gate retry") { enable(ctx, attempt = StageRetry.retryCount) }
        }
        gateRetry = runnable
        handler.postDelayed(runnable, delay)
    }

    /** Drops a queued gate re-read and resets its backoff (a real answer arrived or the runtime stopped). */
    private fun cancelGateRetry() {
        gateRetry?.let { handler.removeCallbacks(it) }
        gateRetry = null
        gateRetryAttempt = 0
    }

    /**
     * R34/B4: cancels a pending live Duo->iOS start. A newer settings apply calls this first so the
     * newer read owns the decision, and the deferred runnable re-checks its identity before running.
     */
    private fun cancelDeferredIosStart() {
        deferredIosStart?.let { handler.removeCallbacks(it) }
        deferredIosStart = null
        val root = deferredIosRoot
        val listener = deferredIosPreDraw
        if (root != null && listener != null) {
            runCatching { root.viewTreeObserver.removeOnPreDrawListener(listener) }
        }
        deferredIosRoot = null
        deferredIosPreDraw = null
    }

    /**
     * R34/B4: runs [onReady] on the home bar's next pre-draw, or after a bounded fallback if no
     * pre-draw arrives (the bar is not attached yet). [stopDuoRuntime] has already restored the stock
     * icons, so the v3 attach pass measures a real row instead of the hidden 97x17 one.
     *
     * R36b-P1: this is only the late FIRST transition after an unreachable boot (the owner was never
     * frozen before this read). After the freeze, the owner cannot change live, so this never runs.
     */
    private fun scheduleDeferredIosStart(onReady: () -> Unit) {
        cancelDeferredIosStart()
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (deferredIosStart !== runnable) return@Runnable
            val root = deferredIosRoot
            val listener = deferredIosPreDraw
            if (root != null && listener != null) {
                runCatching { root.viewTreeObserver.removeOnPreDrawListener(listener) }
            }
            deferredIosStart = null
            deferredIosRoot = null
            deferredIosPreDraw = null
            onReady()
        }
        deferredIosStart = runnable
        // Bounded fallback: a bar that never draws must still start iOS; it is no worse than the old
        // synchronous start and only this live-switch path pays the delay.
        handler.postDelayed(runnable, DEFERRED_IOS_START_MS)
        val root = liveStatusBarRoot() ?: statusBarRoot ?: return
        val observer = root.viewTreeObserver
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (deferredIosStart !== runnable) return true
                runCatching { observer.removeOnPreDrawListener(this) }
                handler.removeCallbacks(runnable)
                deferredIosStart = null
                deferredIosRoot = null
                deferredIosPreDraw = null
                onReady()
                return true
            }
        }
        deferredIosRoot = root
        deferredIosPreDraw = listener
        observer.addOnPreDrawListener(listener)
    }

    /**
     * Re-reads the settings after an unreachable provider looked like "off" (C-07 / I-2).
     *
     * The element is deliberately kept: an unreachable provider is not a user decision, and tearing the
     * live element down would blank a working bar. The budget is bounded but never ends in a teardown -
     * once exhausted, the loop waits for the next real settings change (or the next boot read).
     */
    private fun scheduleSettingsReread() {
        if (settingsRereadAttempt >= StageRetry.retryCount) {
            logOnce.once("settings-reread-exhausted") {
                L.w(
                    "settings provider still unreachable after ${StageRetry.budgetMs} ms - " +
                        "keeping the element, waiting for the next settings change"
                )
            }
            return
        }
        val delay = StageRetry.delayFor(settingsRereadAttempt) ?: return
        settingsRereadAttempt++
        logOnce.once("settings-reread-keep") {
            L.w("stage reads OFF but the settings provider is unreachable - keeping the element and re-reading in $delay ms")
        }
        handler.removeCallbacks(settingsApply)
        handler.postDelayed(settingsApply, delay)
    }

    /**
     * Writes the app-visible "the module loaded" stamp as early as a context is available.
     *
     * The app's restart handshake waits for this stamp to change; writing it at the top of install/start
     * means a fresh SystemUI is detectable while the heavy install is still running, which is exactly the
     * window in which the old app-side timeout expired and root killed the new process.
     */
    private fun noteLoadStamp(ctx: Context) {
        L.guard("DuoHook load stamp") {
            DuoGuard(ctx).noteLoaded()
            logOnce.once("load-stamp") { L.i("module load stamp written (install/start)") }
        }
    }

    /**
     * Process-wide "the module is alive" beat, started once in [start] and independent of the owner and
     * stage. The old beat lived in [DuoStateMonitor], which only starts when Duo attaches: an iOS or
     * stage-0 module never refreshed it, so after 90 s the app called a loaded module NEVER_LOADED (the
     * owner field report). One owner, one cadence, guarded so a failed write never reaches System UI.
     */
    private fun startHeartbeat(ctx: Context) {
        val beat = object : Runnable {
            override fun run() {
                L.guard("DuoHook heartbeat loop") { DuoGuard(ctx).noteHeartbeat() }
                handler.postDelayed(this, HEARTBEAT_MS)
            }
        }
        L.guard("DuoHook heartbeat") { DuoGuard(ctx).noteHeartbeat() }
        handler.postDelayed(beat, HEARTBEAT_MS)
    }

    fun install() {
        L.guard("DuoHook install") {
            // MainHook owns the per-process install claim. This is only a same-instance guard, so a
            // direct call cannot run the install body twice; it deliberately does not touch
            // ProcessState.installed (a second class-loader load is MainHook's duplicate skip).
            if (!installEntered.compareAndSet(false, true)) {
                L.i("install already ran on this host - skipping duplicate call")
                return@guard
            }
            // R36b-P2b master key: Mode.DUO owns a real host-based runtime, built only on enter(DUO).
            // The factory is inert at install; iOS keeps its own factory below unchanged.
            ModeKeyController.register(Mode.DUO, ModeFactory { reg ->
                val ctx = app ?: throw IllegalStateException("duo:no_context")
                val runtime = DuoRuntime(
                    context = ctx,
                    classLoader = lp.classLoader,
                    registry = reg,
                    roots = DuoRoots(
                        home = { statusBarRoot },
                        keyguard = { keyguardRoot },
                        shade = { shadeRoot },
                        bar = { statusBarRoot }
                    ),
                    settingsProvider = { lastDuoSettings ?: ModuleSettings.DEFAULT },
                    featuresProvider = { features },
                    // R36b-P2b home + P2c keyguard + P2d shade/QS: the same host route on every
                    // surface; showInShade/showInQs select the shade-window rows at discovery time.
                    surfaces = setOf(
                        IosV3Surface.HOME,
                        IosV3Surface.KEYGUARD,
                        IosV3Surface.SHADE,
                        IosV3Surface.QS
                    )
                )
                duoRuntime = runtime
                runtime
            })
            // R33: the production iOS factory is registered, inert at install. It constructs the v3
            // runtime only when the key actually enters IOS (iOS mode is always the v3 engine).
            ModeKeyController.register(Mode.IOS, ModeFactory { reg ->
                val ctx = app ?: throw IllegalStateException("v3:no_context")
                val runtime = IosV3Runtime(
                    context = ctx,
                    registry = reg,
                    classLoader = lp.classLoader,
                    systemUiPackage = rom.systemUiPackage,
                    family = { rom.id },
                    rootFor = { s -> v3Root(s) },
                    settings = { v3Settings },
                    // The proof line keeps its `beta=` field for the owner-verified dump shape. v3 is
                    // the only engine, so it is always on.
                    beta = { true },
                    clockId = runCatching {
                        RomResources.id(ctx, rom, rom.clockId)
                    }.getOrDefault(0),
                    // R31b fix 4: a caught attach-pass throw is counted by the same process guard.
                    onPathFailure = { reason -> v3CrashGuard(ctx).notePathFailure(reason) }
                )
                v3 = runtime
                runtime
            })
            Breadcrumb.step("install:begin")
            // Earliest point the app can see: before any hook, Rive or ROM work below.
            val loadContext = AppContextResolver.resolveAppContext()
            if (loadContext != null) {
                Breadcrumb.bind(loadContext)
                Breadcrumb.step("install:context")
                noteLoadStamp(loadContext)
            }
            L.i("=== Duo Status Bar ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) ===")
            // R33: the V2 resource engine, battery owner, placement binder, order/refresh owners and
            // their diagnostics sources are gone. v3 installs what it needs when the key enters IOS.
            Breadcrumb.step("install:ios-engine-skip")
            // R17D: the host classloader is the only place the Oplus SystemUI classes are visible before
            // a context exists. Resolving the marker here makes a realme/OPPO ColorOS SystemUI select
            // the marker adapter before the rest of install uses the family. The same record is handed
            // to [RomResolver] so every later context read (hook start, icon host, Diag, iOS report)
            // merges it instead of contradicting it. OxygenOS ignores markers (its adapter stays
            // byte-identical), and the existing no-context UNKNOWN fallback above still covers a loader
            // that resolves nothing.
            val installMarkers = RomMarkers.of(
                oplusMarker = OplusMarker.detectInClassLoader(lp.classLoader)
            )
            RomResolver.noteInstallMarkers(installMarkers)
            rom = RomDetection.forThisRom(
                Build.MANUFACTURER.orEmpty(),
                Build.BRAND.orEmpty(),
                Build.PRODUCT.orEmpty(),
                Build.DISPLAY.orEmpty(),
                Build.VERSION.SDK_INT,
                installMarkers
            )
            Breadcrumb.step("install:family")
            // The window hook goes in *now*, not from Application.onCreate. On HyperOS 16 and One UI the
            // Application is created before LSPosed injects the module, so an Application.onCreate hook
            // fires too late (or never) and the status-bar window - already added - was never seen. The
            // users' logs show exactly that: "MainHook loaded" then silence, and the element never drew.
            // Watching addView from the first instant of the process catches the window on every ROM.
            Breadcrumb.step("install:window")
            hookWindowManagerAddView()
            L.i("install step: window-hook")
            Breadcrumb.step("install:app")
            hookApplication()
            L.i("install step: app-hook")
            // If the Application already exists (injected late), start now; otherwise Application.onCreate
            // calls [start] the moment it fires, and [bootstrap] retries in case neither is ready yet.
            Breadcrumb.step("install:adopt")
            adoptExistingWindows()
            L.i("install step: adopt-existing")
            Breadcrumb.step("install:start")
            startWithCurrentApplication()
            L.i("install step: start-existing")
            Breadcrumb.step("install:bootstrap")
            bootstrap()
            L.i("install step: bootstrap")
            Breadcrumb.step("install:done")
            // R33: iOS is deliverable on every known family through v3; keep the shared availability
            // seam supported so the owner decision can never fall back to Duo for an iOS request.
            IosAvailability.supported = true
            AppContextResolver.resolveAppContext()?.let { reportIosCapability(it) }
            Breadcrumb.step("ios:capability")
            L.i("install step: done")
        }
    }

    /** The single host for this process, created on first use. */
    private fun ensureHost(ctx: Context): DuoIconHost {
        host?.let { return it }
        return DuoIconHost(ctx, surfaces).also { host = it }
    }

    /**
     * Caches [next] and writes the deterministic boot line once per settings revision.
     *
     * The line is the single source of truth in a dump for "what did the module actually keep
     * registered": owner, renderer, stage, override, revision, active Duo features and shared hooks.
     */
    private fun commitFeatures(
        stage: Int,
        settings: ModuleSettings?,
        override: Int?,
        next: FeatureSet,
        /** The session revision, so a null-settings (NONE/REJECTED) snapshot still reports rev 0. */
        revision: Long? = null
    ) {
        // Capture the previous owner before assigning, so exactly one mode line describes the switch.
        val previous = features
        features = next
        if (previous.owner != next.owner) {
            val teardown = ownerActions(previous, next)
                .map { it.name }
                .sorted()
                .joinToString(",")
                .ifEmpty { "none" }
            L.i("mode ${previous.owner.tag} -> ${next.owner.tag} (teardown: $teardown)")
        }
        // R6/D13/D14: the app's owner/support verdict follows every committed feature set. The
        // reporter de-duplicates (ignoring `at`), so a repeated apply writes nothing.
        val effectiveRevision = revision ?: settings?.revision
        app?.let { reportIosCapability(it, effectiveRevision) }
        val loggedRevision = effectiveRevision ?: -1L
        if (loggedRevision == loggedFeatureRevision && next.owner == loggedFeatureOwner) return
        loggedFeatureRevision = loggedRevision
        loggedFeatureOwner = next.owner
        L.i(featureLogLine(next, stage, loggedRevision, override))
    }

    /**
     * R36b-P1: folds [snap] into the per-process mode freeze and returns the feature set the runtime
     * may commit.
     *
     * The derived owner comes from the live settings; only the first authoritative read freezes it.
     * After that, the frozen owner decides which runtime is described ([featureSetForFrozen]) while
     * the live settings still drive its non-mode features. A live request for another owner is only
     * remembered in [modePending] (and logged once per new revision); it never changes ownership.
     */
    private fun frozenFeatures(snap: SettingsSnapshot, settings: ModuleSettings?): FeatureSet {
        val override = snap.override
        val iosDrawingReady = iosReady(settings ?: ModuleSettings.DEFAULT)
        // Kill switch (settings/DuoPrefs.kt:27-29): `duo_statusbar_stage 0` must switch the module off
        // immediately, regardless of what the app says. The app mode freeze does not apply to it.
        if (snap.source == SettingsSource.ADB_OVERRIDE && snap.override == DuoGuard.OFF) {
            modeFreeze.force(BarOwner.NONE)
            modePending = null
            return featureSetForFrozen(settings, override, iosDrawingReady, BarOwner.NONE)
        }
        val derived = featureSetFor(settings, override, iosDrawingReady, false)
        val decision = modeFreeze.decide(derived.owner, snap.authoritative, snap.revision)
        modePending = decision.pending
        val frozen = decision.frozen
        if (decision.logPending && frozen != null) {
            L.i(
                "mode change pending restart: frozen=${ModeFreeze.modeName(frozen)} " +
                    "requested=${ModeFreeze.modeName(decision.requested)} rev=${snap.revision}"
            )
        }
        return if (frozen != null) {
            featureSetForFrozen(settings, override, iosDrawingReady, frozen)
        } else {
            derived
        }
    }

    /**
     * Stops everything Duo-only. Called on every owner change away from Duo (iOS, NONE, unreachable
     * disable): monitor, dynamic registrations (event hooks, touch, layout listener) and the host
     * itself, in that order, so no callback can reach a torn-down host.
     *
     * [next] is the set the runtime is left in, assigned before the registration diff. A teardown passes
     * [FeatureSet.stopped] instead of the Duo set that triggered it, so the diff removes the Duo hooks
     * rather than keeping them installed with no host (B).
     *
     * The shared panel-expansion registration is not Duo work: when [next] is already iOS the diff
     * keeps it installed, and a transition to NONE removes it. The shared shade layout listener is kept
     * for either owner and removed only when nothing remains (D).
     */
    private fun stopDuoRuntime(next: FeatureSet = features) {
        features = next
        // R36b-P2b: the key owns the runtime. Entering OFF runs its one stop (which releases every
        // label); a runtime without the key is stopped directly. The legacy host/monitor lines below
        // stay until P2e, when the old fields are deleted.
        if (ModeKeyController.current() == Mode.DUO) {
            ModeKeyController.enter(Mode.OFF)
        } else {
            duoRuntime?.stop()
        }
        duoRuntime = null
        // R34 fix C: a queued birth attach belongs to the runtime being stopped; never let it run.
        handler.removeCallbacks(birthAttachRunnable)
        // A pending unreachable-provider re-read belongs to the runtime being stopped; a later owner or a
        // real off answer must not be overwritten by it.
        cancelGateRetry()
        monitor?.stop()
        monitor = null
        applyDuoRegistrations()
        host?.teardown()
        host = null
        shadeHeaderTrigger?.detach()
        shadeHeaderTrigger = null
        // No attach callback may still describe the runtime that is being torn down.
        attachPending = false
        // `panelHookInstalled` is owned by hookShadeExpansion and its unhook, not by this teardown:
        // the shared panel hook survives a Duo -> iOS switch, so clearing it here would make the Duo
        // coverage branch skip setPanelOwner(null) after iOS -> Duo. The unhook clears it for NONE.
        lastPanelOwner = null
        qsExpanded = false
        notificationExpanded = false
        shadedOrQsExpanded = false
        if (!keepShadeLayoutListener(next)) detachShadeLayoutListener()
    }

    /**
     * Installs or removes exactly the dynamic registrations the cached features ask for. The shared
     * panel-expansion hook is part of this set, so it is installed while either Duo or iOS owns the bar
     * and removed for NONE.
     */
    private fun applyDuoRegistrations() {
        val diff = registrations.apply(duoRegistrationsFor(features))
        if (diff.isEmpty) return
        val added = diff.added.map { it.tag }.sorted().joinToString(",")
        val removed = diff.removed.map { it.tag }.sorted().joinToString(",")
        val active = registrations.installed().map { it.tag }.sorted().joinToString(",")
        L.i("duo registrations added=[$added] removed=[$removed] active=[$active]")
    }

    /** Opens exactly one Duo registration; the returned lambda removes everything it installed. */
    private fun installDuoRegistration(key: DuoRegistration): (() -> Unit)? = when (key) {
        DuoRegistration.FLASHLIGHT -> hookFlashlight()
        DuoRegistration.SCREENSHOT -> hookScreenshot()
        DuoRegistration.UNLOCK -> hookKeyguardUnlock()
        DuoRegistration.PANEL_EXPANSION -> hookShadeExpansion()
        DuoRegistration.STATUS_TOUCH -> statusBarRoot?.let { hookStatusBarTouch(it) }
        DuoRegistration.STATUS_LAYOUT -> hookStatusLayout()
    }

    /** Runs an installer, logging and returning null when the ROM lacks that class/method. */
    private fun installGuarded(where: String, block: () -> (() -> Unit)?): (() -> Unit)? = try {
        block()
    } catch (t: Throwable) {
        L.w("$where: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    // ----------------------------------------------------------------------------- iOS readiness

    /**
     * R33: "iOS is available now" for the owner decision. The v3 engine is the only iOS route, so an
     * explicit iOS request is enough; the runtime itself refuses an unknown/blank family.
     */
    private fun iosReady(settings: ModuleSettings?): Boolean = settings?.iosMode == true

    /**
     * Writes the live capability report with the real feature owner and route.
     *
     * [revision] defaults to the last successful settings read, matching the boot-line revision when
     * the caller does not already have the snapshot.
     */
    private fun reportIosCapability(
        ctx: Context,
        revision: Long? = null,
        featureSet: FeatureSet = features
    ) {
        val rev = revision ?: DuoSettingsClient.lastRead()?.revision ?: -1L
        IosCapabilityReporter.report(ctx, featureSet, rom.id, rev)
    }

    /**
     * R29: the window root the v3 engine attaches into for [surface]. Every lookup is guarded and
     * returns null on failure; the engine then refuses that surface and keeps the stock bar.
     *
     * R31f: this returns window/subtree roots, never a vendor header row. HOME is the status-bar
     * window, KEYGUARD is the generic keyguard header above the stored strip, and SHADE/QS are the
     * same shade window. The runtime discovers the battery rows inside that window and learns their
     * roles from panel behaviour.
     */
    private fun v3Root(surface: IosV3Surface): ViewGroup? = try {
        val keyguardStrip = if (surface == IosV3Surface.KEYGUARD) {
            keyguardRoot ?: shadeRoot?.let { resolveKeyguardRoot(it) }
        } else {
            null
        }
        val keyguardHeader = keyguardStrip?.let {
            IosV3HeaderLocator.keyguardHeader(it, shadeRoot)
        }
        val view = when (surface) {
            IosV3Surface.HOME -> liveStatusBarRoot() ?: statusBarRoot
            IosV3Surface.KEYGUARD -> keyguardHeader
            IosV3Surface.SHADE, IosV3Surface.QS -> shadeRoot
        }
        view as? ViewGroup
    } catch (_: Throwable) {
        null
    }

    /**
     * R31b fix 4: the one crash guard for this process. A settings tick that reaches the v3 branch
     * calls this many times, but [IosV3CrashGuard.begin]'s started latch makes the decision once for a
     * beta value (and re-evaluates only when the beta flips), so the process cannot be counted twice.
     */
    private fun v3CrashGuard(context: Context): IosV3CrashGuard =
        v3CrashGuardInstance ?: synchronized(this) {
            v3CrashGuardInstance
                ?: IosV3CrashGuard(context).also { v3CrashGuardInstance = it }
        }

    /** The guard decision, fail-open if the guard itself ever throws (it is built not to). */
    private fun beginV3Guard(ctx: Context, beta: Boolean): Decision = runCatching {
        v3CrashGuard(ctx).begin(BuildConfig.VERSION_CODE, beta)
    }.getOrDefault(Decision.Enabled)

    /**
     * R31b fix 4: one health note per process, posted after the v3 runtime has actually started and
     * attached. Surviving [IosV3CrashGuard.HEALTHY_MS] clears the attempt counter; the guard never
     * clears a tripped guard here.
     */
    private fun scheduleV3Healthy(ctx: Context) {
        if (!v3HealthyScheduled.compareAndSet(false, true)) return
        handler.postDelayed({
            L.guard("v3 guard healthy") { v3CrashGuard(ctx).noteHealthy() }
        }, IosV3CrashGuard.HEALTHY_MS)
    }

    /**
     * R29: one v3 re-attach/refresh after an existing root callback. Gated on [IosV3Status.active] and
     * guarded against re-entry: reading the HOME root can adopt the bar, whose callback calls this again.
     * No polling and no new timer.
     */
    private fun v3Attach() {
        if (!IosV3Status.active || v3AttachRunning) return
        v3AttachRunning = true
        try {
            v3?.attachPass()
        } catch (_: Throwable) {
            // R31b fix 4: a caught throw in the v3 attach path is counted by the crash guard. A
            // single failure is tolerated; once the guard says stop, drop the runtime so the next
            // settings apply re-evaluates the guard and keeps the stock bar instead of repeating the
            // crash.
            val ctx = app
            if (ctx != null) {
                val stillAllowed = runCatching {
                    v3CrashGuard(ctx).notePathFailure("attach_throw")
                }.getOrDefault(true)
                if (!stillAllowed) {
                    runCatching { v3?.stop() }
                    v3 = null
                    IosV3Status.active = false
                    logOnce.once("v3-guard-attach-stop") {
                        L.w("v3 guard: attach failure stopped the v3 runtime - stock bar kept next apply")
                    }
                }
            }
        } finally {
            v3AttachRunning = false
        }
    }

    /**
     * R29: stops the v3 runtime and restores the legacy Duo ownership wrapper before the existing
     * Duo/OFF branch runs. R36b-P1: only the v3 guard refusal (boot or live) calls it now; a frozen
     * owner is never left by a settings change, so this is a failure path, not a mode switch.
     */
    private fun leaveV3() {
        ModeKeyController.enter(Mode.OFF)
        // R34 fix C: drop any queued birth attach before the runtime/owner is torn down.
        handler.removeCallbacks(birthAttachRunnable)
        IosV3Status.reset()
        v3 = null
        // R36b-P2b: no legacy Duo wrapper to restore; the next Duo enable enters the DUO factory.
        duoRuntime = null
    }

    /** Installs the boot hook set once per process. Shared by the Duo and iOS enable paths. */
    private fun installHooksOnce() {
        if (!hooksInstalled.compareAndSet(false, true)) return
        hookShadeHeader()
        // OnePlus keeps the visible QS cluster outside the generic ShadeHeaderController surface.
        // These vendor hooks hand that cluster over directly; hookShadeHeader above stays the
        // fallback for every other ROM and for a build where the vendor classes change.
        OnePlusShadeHooks(lp, { host }).install()
        // Flashlight/screenshot/unlock/panel-expansion are Duo-only and installed by the feature diff
        // (A6), never here: an iOS boot must not register them at all.
        hookStatusIconContainer()
        hookBarAppearance()
        // L2: a per-surface tint commits through a coalesced settle pass, which only logs. The redraw
        // is registered here once, not cleared on a Duo teardown: install runs once per process, so a
        // later iOS -> Duo switch still has the listener and redraws on the next real transition.
        BarTint.setSettledListener {
            if (features.duoRuntime) duoRuntime?.onBarAppearanceChanged()
            if (IosV3Status.active) v3?.refreshTints()
        }
        // The settings receiver is already registered in start(), before this gate, so a restart
        // request still arrives when the module reads as off. Orientation is installed here, once
        // we know a rotation might need to attach the other set.
        hookOrientation()
    }

    /**
     * R31d fix 1 review: the shade header is born after process start, so one generic attach signal
     * retries the v3 pass after the row lays out. It is installed only on the v3 beta path, right
     * before the IOS key starts the runtime (the runtime's `start()` runs the first attach). Beta-off
     * and Duo-only processes never see this hook. The install is idempotent, so a later v3 re-entry
     * reuses the one hook; the callback is a no-op while the runtime is stopped.
     *
     * R31f: the watcher is a surface-agnostic birth signal; the role of the row it belongs to is learned
     * later from panel behaviour. The attach itself is the one full idempotent pass, which keeps one
     * block per row.
     */
    private fun installV3BirthWatcher() {
        L.guard("DuoHook v3 birth watcher") {
            IosV3BirthWatcher.install(lp.classLoader) {
                L.i("v3 birth")
                // R34 A3 fix 1: a real birth invalidates a row list cached before the new row existed.
                IosV3Status.noteRowBirth()
                v3Attach()
            }
        }
    }

    /**
     * Bootstraps from the Application that is already alive, if there is one.
     *
     * This is the other half of the early-attach fix: when the module is injected after the Application
     * was created, `Application.onCreate` never runs again, so the heartbeat, the settings receiver and
     * the extra hooks would never be installed. `AndroidAppHelper.currentApplication()` is the Xposed
     * API for exactly this case; it is null when a normal onCreate is still coming.
     */
    private fun startWithCurrentApplication() {
        L.guard("DuoHook bootstrap") {
            val ctx = AppContextResolver.resolveAppContext()
            if (ctx != null) {
                L.i("Application already created at injection - starting now")
                start(ctx)
            }
        }
    }

    /**
     * The Application may only be created a moment after the module loads, so a failed resolve is retried
     * briefly instead of giving up - the alternative is the "MainHook loaded" then silence that made the
     * app report the module as never injected.
     */
    private fun bootstrap(attempt: Int = 0) {
        if (ProcessState.started.get()) return
        val ctx = AppContextResolver.resolveAppContext() ?: statusBarRoot?.context
        if (ctx != null) {
            start(ctx)
            return
        }
        if (attempt >= MAX_BOOTSTRAP_ATTEMPTS) {
            L.w("no Application context after $MAX_BOOTSTRAP_ATTEMPTS attempts - waiting for the status-bar window")
            return
        }
        handler.postDelayed({
            L.guard("DuoHook bootstrap retry") { bootstrap(attempt + 1) }
        }, BOOTSTRAP_RETRY_MS)
    }

    /**
     * Adopts a window that was added before the module was injected.
     *
     * When injection is late, `WindowManagerImpl.addView` already fired and the addView hook will never see
     * the window, so it is read back from `WindowManagerGlobal.mViews` - the process's own list of added
     * windows - by its layout-params type. Both windows matter: the status bar draws the element, and the
     * shade/keyguard window carries the lock-screen bar and the shade header (FR-03b).
     */
    private fun adoptExistingWindows() {
        if (statusBarRoot == null) {
            L.guard("DuoHook existing window") {
                val found = AppContextResolver.findExistingWindow(AppContextResolver.TYPE_STATUS_BAR)
                    ?: return@guard
                statusBarRoot = found
                adoptHomeRoot(found)
                L.i("existing status bar window found: ${found.javaClass.name}")
                scheduleAttach(attempt = 0)
                // Now that a SystemUI-owned context exists, the bootstrap can succeed even when the
                // ActivityThread lookups did not.
                bootstrap()
            }
        }
        L.guard("DuoHook existing shade window") {
            val found = AppContextResolver.findExistingWindow(AppContextResolver.TYPE_NOTIFICATION_SHADE)
            if (found != null) adoptShadeWindow(found)
        }
    }

    /**
     * The status-bar window that is actually on screen right now.
     *
     * [statusBarRoot] is captured once and never cleared, so after the ROM recreates the status-bar
     * window it can name a detached tree: a live rebuild would then inject into a window nobody sees.
     * Keep the cached root only while it is attached; otherwise adopt a live `TYPE_STATUS_BAR` window
     * if one exists.
     */
    private fun liveStatusBarRoot(): View? {
        val cached = statusBarRoot
        if (cached != null && cached.isAttachedToWindow) {
            adoptHomeRoot(cached)
            return cached
        }
        val found = AppContextResolver.findExistingWindow(AppContextResolver.TYPE_STATUS_BAR)
        if (found != null && found.isAttachedToWindow) {
            adoptHomeRoot(found)
            if (found !== cached) {
                statusBarRoot = found
                L.i("existing status bar window adopted: ${found.javaClass.name}")
            }
            return found
        }
        return null
    }

    /**
     * R4/A1: records the home window identity and a re-adoption returns true.
     *
     * A re-adoption is a rotation, a recreated status bar or a second display window: the element and
     * every extra bar belong to the old tree, and the hide/re-assert budget must start fresh (D9).
     */
    private fun adoptHomeRoot(view: View): Boolean {
        val adoption = surfaces.adopt(
            StatusSurface.HOME,
            view.rootView,
            view.isAttachedToWindow
        )
        if (adoption.action == SurfaceRegistry.Action.CHANGED ||
            adoption.action == SurfaceRegistry.Action.RENEWED
        ) {
            // A liveness transition (not attached yet) is a boot detail; only a real root change is
            // worth a line, so a healthy steady OxygenOS session gains no new log.
            if (adoption.action == SurfaceRegistry.Action.CHANGED) {
                L.i(
                    "status-bar surface root changed " +
                        "(generation ${adoption.generation})"
                )
            }
            host?.resetThrash()
            if (features.duoRuntime) duoRuntime?.requestAttach()
            v3Attach()
            return true
        }
        return false
    }

    /**
     * Captures the shade/keyguard window.
     *
     * Its layout listener is the trigger for [attachExtraBars]. When this window is captured after the
     * main bar attached, that listener was installed before the window was known and would never run:
     * attach the extra bars and add the listener now instead of waiting for a restart.
     *
     * R4/A2: a **later** shade window replaces the first one. The old code returned whenever
     * `shadeRoot != null`, so a rotation/re-inflate left the listener and every extra element on the
     * dead tree. A replacement now re-resolves the keyguard strip, invalidates the header/trigger from
     * the old tree, and re-arms the hide budget.
     */
    private fun adoptShadeWindow(view: View) {
        val previous = shadeRoot
        if (previous === view) {
            // Same window: only the keyguard strip can have been re-inflated under it.
            refreshKeyguardRoot(view)
            v3Attach()
            return
        }
        shadeRoot = view
        L.i(
            "keyguard/shade window ${if (previous == null) "found" else "replaced"}: " +
                "${view.javaClass.name} (FR-03b)"
        )
        if (previous != null) {
            shadeHeaderTrigger?.detach()
            shadeHeaderTrigger = null
            shadeHeader = null
            // The new window must get its extras now, not after the old window's throttle expires.
            lastDuoExtraAttachAt = 0L
            host?.resetThrash()
        }
        // Resolve the keyguard strip now and ask for a reload after the field is set: the roots
        // provider is a lambda read at post time, so this pass sees it.
        refreshKeyguardRoot(view)
        if (features.duoRuntime) duoRuntime?.requestAttach()
        v3Attach()
        if (monitor != null) {
            attachExtraBars(view)
        }
        // The listener gates on duo/ios itself, so an iOS-only process still gets the pass. The Duo
        // attach above stays gated on a live monitor, exactly as before.
        addShadeLayoutListener(view)
    }

    /**
     * The keyguard bar's icon strip inside [shade]. The adapter's `keyguardContainerId` is the measured
     * id (`system_icons` / `system_icons_container`); when it does not resolve, the bar is located
     * structurally from the window. Never a guessed id or class; a failure leaves it null.
     */
    private fun resolveKeyguardRoot(shade: View): View? = try {
        val id = RomResources.id(shade.context, rom, rom.keyguardContainerId)
        val found = if (id != 0) shade.findViewById<View>(id) else null
        // C6: a GONE strip is a dead leftover (Android 17 AOSP keeps a GONE `system_icons`, and the
        // measured keyguard bar pairs it with a 0x0 stub), so attaching there hides icons with nothing
        // drawn. Skip it and fall back to the structural bar, which gets the same GONE check.
        found?.takeIf { it.visibility != View.GONE }
            ?: ContainerFinder(shade.context, rom, LogOnce()).findBar(shade)
                ?.takeIf { it.visibility != View.GONE }
    } catch (t: Throwable) {
        L.w("keyguard root: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    /**
     * R4/A2: re-resolves the keyguard strip instead of freezing the first one for the process.
     *
     * The strip is inflated into the shade window, so it can appear after the window was adopted and can
     * be re-inflated while the window stays the same. The cached root is kept only while it is attached
     * to this window; otherwise the adapter's own id/structural rule resolves the current strip, the
     * registry records the re-adoption and the hide budget is re-armed. Visibility is deliberately not
     * part of the test: the keyguard bar is legitimately GONE while the phone is unlocked, and
     * re-resolving that would walk the tree on every layout pass.
     */
    private fun refreshKeyguardRoot(shade: View) {
        val current = keyguardRoot
        val currentLive = current != null &&
            current.isAttachedToWindow &&
            current.rootView === shade.rootView
        if (current != null && currentLive) {
            surfaces.adopt(StatusSurface.KEYGUARD, current, true)
            // R27-A1: the keyguard bar owns its own tint fact, seeded from its own icons.
            BarTint.registerSurface(current)
            BarTint.seedSurface(current)
            return
        }
        val next = resolveKeyguardRoot(shade)
        if (next == null) {
            if (current != null) {
                keyguardRoot = null
                surfaces.release(StatusSurface.KEYGUARD)
            }
            return
        }
        val adoption = surfaces.adopt(StatusSurface.KEYGUARD, next, next.isAttachedToWindow)
        // R27-A1: a new keyguard root gets its own surface fact, seeded from its own stock icons.
        BarTint.registerSurface(next)
        BarTint.seedSurface(next)
        val changed = next !== current
        keyguardRoot = next
        if (changed || adoption.action != SurfaceRegistry.Action.SAME) {
            host?.resetThrash()
        }
        v3Attach()
    }

    /** R27: the keyguard root the hook resolved, for the diagnostics dump. */
    internal fun keyguardRootForDiagnostics(): View? = keyguardRoot

    /** R27: the hook-owned surface registry snapshot, for the diagnostics dump. */
    internal fun surfaceSnapshotForDiagnostics(): List<SurfaceSnapshot> = surfaces.snapshot()

    /**
     * Everything that needs a live context. Runs once per process, from whichever of
     * [startWithCurrentApplication] or `Application.onCreate` happens first.
     */
    private fun start(ctx: Context) {
        if (!ProcessState.started.compareAndSet(false, true)) return
        Breadcrumb.bind(ctx)
        Breadcrumb.step("start")
        // First statement, before RomDetection: the new process must be detectable immediately.
        noteLoadStamp(ctx)
        startHeartbeat(ctx)
        app = ctx
        // R36 P0: one probe switch read per process start (default off, no behaviour change).
        DuoProbe.apply(ctx, lp.classLoader)
        // Now that a context exists the SystemUI package can be inspected. Only a successful read that
        // proves a non-MIUI SystemUI may switch a Xiaomi-brand device to AOSP; an unreadable one keeps
        // the old HyperOS/brand behaviour (see [RomMarkers]). One resolver so this cannot drift from the
        // icon host and the diagnostic dump (R15).
        // R17D: the install-time marker came from the host SystemUI classloader, the same loader that
        // owns the Oplus classes. A context read that cannot repeat the marker (e.g. package resources
        // not visible) must not downgrade the family the one-shot iOS hooks were installed for; the
        // resolver merges that install record, so every context caller sees the same family.
        rom = RomResolver.resolve(ctx)
        if (!CapabilityTable.isFastPath(rom.id)) L.guard("capability shadow") { CapabilityLog.record(ctx, rom) }
        // R6/D13/D14: the family is known now, so the iOS owner decision can stop trusting a saved ON.
        // A new process has not attempted a route yet, so it starts from "not failed".
        IosAvailability.routeFailed = false
        IosAvailability.supported = true
        L.guard("DuoHook start") {
            // Report even when the module is gated off: the app must still learn the family and the
            // support verdict, otherwise an iOS request on an unsupported UI looks like DISABLED.
            reportIosCapability(ctx)
            Breadcrumb.step("ios:capability")
            // The settings/restart receiver goes in *before* the gate. It is the app's only way to reach a
            // module that read itself as "off": "Restart System UI" and a live enable both arrive here.
            // Registering it after the gate (as before) left the button dead on every ROM where the stage
            // resolved to 0 - exactly the ColorOS/realme report, where the provider was briefly unreachable
            // at boot and the module then never listened again. The receiver changes nothing while the
            // module is off; it only reacts to our own custom actions.
            hookSettingsChanges(ctx)
            enable(ctx, attempt = 0)
        }
    }

    /**
     * Resolves the stage and, when the module is on, hooks and attaches. The stage is read - and, when the
     * provider could not be reached, re-read - because "unreadable" is not "the user turned it off": on
     * ColorOS/realme the first read at boot can fail while the app process is still coming up, and
     * treating that as "off" is what made the element silently never appear (stage 0, no report).
     */
    private fun enable(ctx: Context, attempt: Int) {
        L.guard("DuoHook enable #$attempt") {
            // R34 fix 4: a boot/retry pass owns the decision; never let a queued live-switch start
            // fire after it and duplicate the iOS runtime.
            cancelDeferredIosStart()
            val guard = DuoGuard(ctx)
            // One session per boot/retry: stage, settings, override and authority from one read.
            val snap = guard.session(IosAvailability.effective())
            val stage = snap.stage
            val override = snap.override
            val settings = snap.settings
            // A rejected schema is not an authoritative off: treat it like an unreachable answer so the
            // boot gate waits/re-reads instead of latching the module off.
            val gateUnreachable = snap.unreachable ||
                snap.source == SettingsSource.REJECTED
            // R36b-P1: freeze the owner on the first authoritative read; later boot retries and the
            // post-attach re-read keep it. A boot re-read cannot change the frozen owner.
            val next = frozenFeatures(snap, settings)
            commitFeatures(stage, settings, override, next, snap.revision)
            if (attempt == 0) {
                // Heartbeat before the gate: it is how the app tells "LSPosed never injected the module"
                // apart from "the module ran but is switched off". Two signals: a Settings.Global stamp,
                // and a provider report. The provider needs no permission, so the About screen cannot show
                // a false "never" on a ROM that denies SystemUI WRITE_SECURE_SETTINGS.
                L.guard("DuoHook heartbeat") {
                    guard.noteLoaded()
                    // E: the app-visible line carries the same owner/renderer/stage/override/rev/
                    // active/shared fields as the L boot line, not a reduced fragment.
                    DuoSettingsClient.report(ctx, hookStatusPrefix(features.owner.tag) +
                        "loaded · " +
                        featureStatus(features, stage, snap.revision, override))
                    DuoSettingsClient.reportFallback(ctx, "")
                }
            }
            if (!features.duoRuntime && !features.iosRuntime) {
                // Retry only while the provider itself was unreachable; a real "off" answer is final.
                // An unreachable read looks like "off", so it must not be treated as the other
                // orientation being off too — that would skip the hooks and never retry.
                if (snap.unreachable && attempt < StageRetry.retryCount) {
                    val delay = StageRetry.delayFor(attempt)
                    if (delay != null) {
                        L.w("settings provider unreachable (attempt ${attempt + 1}/${StageRetry.retryCount}) - retrying")
                        handler.postDelayed({
                            L.guard("DuoHook enable retry") { enable(ctx, attempt + 1) }
                        }, delay)
                        return@guard
                    }
                }
                // Off in *both* orientations leaves the process untouched, the same as a single off switch.
                // Off in only this orientation still installs the hooks: rotating has to be able to attach
                // the other set without a System UI restart. An unreachable provider is not an off answer,
                // so the gate waits and re-reads instead of latching the module off.
                // The one intentional targeted read: this column is not in the session's orientation row.
                val otherOrientationEnabled = DuoSettingsClient.otherOrientationEnabled(ctx)
                when (bootGate(
                    features.duoRuntime,
                    features.iosRuntime,
                    otherOrientationEnabled,
                    gateUnreachable,
                    override != null,
                    snap.source == SettingsSource.BRIDGE
                )) {
                    BootGate.PROCEED -> cancelGateRetry()
                    BootGate.WAIT_REREAD -> {
                        scheduleGateRetry(ctx)
                        return@guard
                    }
                    BootGate.LATCHED_OFF -> {
                        cancelGateRetry()
                        L.i(
                            "gated off by an authoritative settings answer - shared hooks stay installed; " +
                                "enable in the app (live, no System UI restart)"
                        )
                        return@guard
                    }
                }
            }
            // A slow retry that finally activated has a real answer now: drop any stale queued re-read
            // and reset the backoff so a later outage waits 30 s again, not the exhausted cap.
            cancelGateRetry()
            L.i("application ready: ${ctx.packageName} (stage $stage)")
            if (features.iosRuntime) L.i("ios mode on - Duo element suppressed")
            // Shared boot hooks are installed for both owners; the Duo/iOS-only work is branched.
            installHooksOnce()
            if (features.iosRuntime) {
                // R33: iOS mode always means the v3 engine from boot. There is no beta opt-in and no
                // V2 fallback; a tripped crash guard keeps the stock bar instead of starting Duo.
                val iosSettings = settings ?: ModuleSettings.DEFAULT
                v3Settings = iosSettings
                val guardDecision = beginV3Guard(ctx, true)
                val v3Allowed = guardDecision == Decision.Enabled
                IosV3Status.beta = v3Allowed
                if (v3Allowed) {
                    if (ModeKeyController.current() != Mode.IOS) {
                        // R31d fix 1 review: the boot path starts the runtime below; install before
                        // that so the first attach already has the birth signal.
                        installV3BirthWatcher()
                        // R34/B2: 102 synchronous start (R32b deferral is a separate follow-up).
                        val proof = ModeKeyController.enter(Mode.IOS)
                        if (!proof.built) {
                            // Honest refusal: no live owner may claim IOS while no block exists.
                            v3 = null
                            IosV3Status.active = false
                            logOnce.once("boot-ios-v3-refused") {
                                L.w("boot: iOS v3 refused - stock bar kept")
                            }
                            val refused = next.stopped()
                            commitFeatures(stage, settings, override, refused, snap.revision)
                            reportIosCapability(ctx, iosSettings.revision)
                            reporter.report(ctx, stage, iosSettings, features.owner)
                            return@guard
                        }
                    }
                    // The key's legacy stop mutated `features`; re-commit the same frozen answer.
                    commitFeatures(stage, settings, override, next, snap.revision)
                    // applySettings re-runs the attach pass itself; a second attach here is a duplicate.
                    v3?.applySettings(iosSettings)
                    v3?.refreshTints()
                    applyDuoRegistrations()
                    reportIosCapability(ctx, iosSettings.revision)
                    if (v3 != null) scheduleV3Healthy(ctx)
                    return@guard
                }
                // Guard refused. Keep the stock bar (owner NONE), never start V2 and never start Duo
                // for a refused iOS request.
                logOnce.once("boot-ios-v3-guard") {
                    val line = runCatching { v3CrashGuard(ctx).statusLine() }.getOrNull()
                        ?: "v3 guard: tripped reason=unknown"
                    L.w("boot: iOS v3 disabled by guard - stock bar kept ($line)")
                }
                if (ModeKeyController.current() == Mode.IOS) leaveV3()
                // Same as the live guard refusal: stop a live Duo owner before the stopped() commit
                // so a boot retry cannot leave Duo drawing while the reported owner is NONE.
                val refused = next.stopped()
                stopDuoRuntime(refused)
                v3 = null
                IosV3Status.active = false
                commitFeatures(stage, settings, override, refused, snap.revision)
                reportIosCapability(ctx, iosSettings.revision)
                reporter.report(ctx, stage, iosSettings, features.owner)
                return@guard
            }
            // R36b-P2b: entering Mode.DUO (inside scheduleAttach) builds the runtime. An off
            // orientation keeps no runtime; the next enable for the on orientation attaches it.
            // The window may already have been captured by the early addView hook; attach now.
            if (!features.duoRuntime) {
                L.i("this orientation is off - waiting to apply the other orientation")
            } else {
                statusBarRoot?.let { scheduleAttach(attempt = 0) }
            }
            applyDuoRegistrations()
        }
    }

    private fun hookApplication() {
        L.guard("DuoHook hook Application") {
            val callback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    L.guard("DuoHook Application.onCreate") {
                        start(param.thisObject as Application)
                    }
                }
            }
            // The base class covers every ROM whose Application calls super.onCreate(). The concrete
            // SystemUI Applications are hooked too, for GSI/Vector ROMs (issue #9, PR #8) where the
            // framework can bypass the base `android.app.Application.onCreate` lifecycle. Each name is
            // optional - a ROM that does not have it is simply skipped - and `start` runs once regardless
            // of how many fire (it is guarded by a process-wide flag).
            for (name in listOf(
                "android.app.Application",
                "com.android.systemui.SystemUIApplication",
                "com.android.systemui.MiuiSystemUIApplication"
            )) {
                try {
                    XposedHelpers.findAndHookMethod(name, lp.classLoader, "onCreate", callback)
                    L.i("Application.onCreate hook installed on $name")
                } catch (_: Throwable) {
                    // Not present on this ROM.
                }
            }
        }
    }

    /**
     * The app's half of the channel. When the settings screen writes something it broadcasts, and this
     * re-reads and applies it live: size and offset change without re-injecting anything, switching off puts
     * the stock icons back exactly as they were, and switching on re-attaches.
     */
    private fun hookSettingsChanges(ctx: Context) {
        L.guard("DuoHook settings receiver") {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, intent: Intent?) {
                    // The size only takes effect on a fresh start, so the app asks for one here. This
                    // module is the only side that can do it: it lives inside System UI, and killing its
                    // own process makes Android bring System UI straight back.
                    if (intent?.action == DuoPrefs.ACTION_RESTART_SYSTEMUI) {
                        val reason = intent.getStringExtra(DuoPrefs.EXTRA_RESTART_REASON) ?: "unknown"
                        val now = System.currentTimeMillis()
                        val last = lastRestartRequestAt
                        if (RestartPolicy.shouldDebounce(now, last)) {
                            // A second broadcast inside the window is the same request: killing twice in
                            // quick succession is what let a replacement SystemUI be hit mid-install.
                            L.w("restart ignored (debounced, ${now - last} ms since last request)")
                            return
                        }
                        lastRestartRequestAt = now
                        L.i("restart requested by the app (reason=$reason) - restarting System UI")
                        handler.postDelayed({
                            try {
                                android.os.Process.killProcess(android.os.Process.myPid())
                            } catch (t: Throwable) {
                                L.w("restart failed: ${t.javaClass.simpleName}: ${t.message}")
                            }
                        }, RESTART_DELAY_MS)
                        return
                    }
                    if (intent?.action == DuoPrefs.ACTION_DIAGNOSTICS_REQUEST) {
                        // The app is building a bug report: capture the bar now (the shade may be open),
                        // so the dump reflects the reported state instead of the boot-time one.
                        val ctxNow = app
                        if (ctxNow != null) {
                            // The report needs both halves fresh: the status names the live
                            // process/owner/stage, then report() writes the dump the app waits for.
                            // One session supplies both, so the status and the dump cannot disagree.
                            val snap = DuoGuard(ctxNow).session(IosAvailability.effective())
                            reporter.report(
                                ctxNow,
                                snap.stage,
                                snap.settings,
                                features.owner
                            )
                            L.i("diagnostic dump refreshed on app request")
                        }
                        return
                    }
                    if (intent?.action == SettingsBridge.ACTION_SETTINGS_PUSH) {
                        // On a ROM whose provider is unreachable at boot the module read stage 0 and
                        // gated itself off. The app's bridge push is the first readable settings
                        // source; coalesce it into the same apply so enable() runs and schedules the
                        // attach, instead of only a status snapshot taking the new stage.
                        handler.removeCallbacks(settingsApply)
                        handler.postDelayed(settingsApply, SETTINGS_DEBOUNCE_MS)
                        return
                    }
                    // Coalesce a burst of changes (a slider drag broadcasts on every tick) into one
                    // apply. Each apply does synchronous provider reads on System UI's main thread, so
                    // without this a drag could block it and get System UI restarted by the watchdog.
                    handler.removeCallbacks(settingsApply)
                    handler.postDelayed(settingsApply, SETTINGS_DEBOUNCE_MS)
                }
            }
            ctx.registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(DuoSettingsClient.ACTION_SETTINGS_CHANGED)
                    addAction(SettingsBridge.ACTION_SETTINGS_PUSH)
                    addAction(DuoPrefs.ACTION_RESTART_SYSTEMUI)
                    addAction(DuoPrefs.ACTION_DIAGNOSTICS_REQUEST)
                },
                // All three actions restart System UI or read its tree, so they are exported only to
                // senders holding our signature permission - the app holds it, nothing else can.
                SettingsBridge.PERMISSION,
                null,
                Context.RECEIVER_EXPORTED
            )
            L.i("listening for app settings changes")
        }
    }

    /**
     * Rotation swaps which stored set is drawn.
     *
     * The status-bar window on this ROM does not get a configuration callback whose orientation
     * actually changes, so watching only that left the previous set on screen until some other
     * settings write happened to re-read. The display's rotation is what the phone really did.
     */
    private fun hookOrientation() {
        val ctx = app ?: return
        appliedOrientation = orientationFrom(ctx)
        L.guard("DuoHook orientation") {
            ctx.registerComponentCallbacks(object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    noteCurrentOrientation(ctx)
                }

                override fun onLowMemory() {}
            })
            val displays = ctx.getSystemService(DisplayManager::class.java)
            displays?.registerDisplayListener(object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}

                override fun onDisplayRemoved(displayId: Int) {}

                override fun onDisplayChanged(displayId: Int) {
                    noteCurrentOrientation(ctx)
                }
            }, handler)
            L.i("orientation listener installed")
        }
    }

    /**
     * The orientation to draw. Resources and the display can update a moment apart; a display that
     * has already left the set we are drawing wins, otherwise the configuration does, which is the
     * same value a later settings read uses.
     */
    private fun noteCurrentOrientation(ctx: Context) {
        val configured = ctx.resources.configuration.orientation
        val fromDisplay = orientationFromRotation(displayRotation(ctx))
        if (fromDisplay != Configuration.ORIENTATION_UNDEFINED && fromDisplay != appliedOrientation) {
            noteOrientation(fromDisplay)
            return
        }
        noteOrientation(configured)
    }

    /** What is on screen right now, for the initial value so the first layout does not re-apply. */
    private fun orientationFrom(ctx: Context): Int {
        val fromDisplay = orientationFromRotation(displayRotation(ctx))
        if (fromDisplay != Configuration.ORIENTATION_UNDEFINED) return fromDisplay
        return ctx.resources.configuration.orientation
    }

    private fun displayRotation(ctx: Context): Int? = try {
        ctx.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?.rotation
    } catch (_: Throwable) {
        null
    }

    private fun orientationFromRotation(rotation: Int?): Int = when (rotation) {
        Surface.ROTATION_90, Surface.ROTATION_270 -> Configuration.ORIENTATION_LANDSCAPE
        Surface.ROTATION_0, Surface.ROTATION_180 -> Configuration.ORIENTATION_PORTRAIT
        else -> Configuration.ORIENTATION_UNDEFINED
    }

    /** Applies [next] when it is a real orientation and not the one already drawn. */
    private fun noteOrientation(next: Int) {
        if (next != Configuration.ORIENTATION_PORTRAIT && next != Configuration.ORIENTATION_LANDSCAPE) return
        if (next == appliedOrientation) return
        appliedOrientation = next
        DuoSettingsClient.useOrientation(next)
        orientationPending.set(true)
        // A configuration change is a new attach cycle: re-arm the suppress/restore budget (D9).
        host?.resetThrash()
        L.i(
            "orientation is now " +
                "${if (next == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"}" +
                " - applying that set"
        )
        handler.removeCallbacks(settingsApply)
        handler.post(settingsApply)
    }

    private fun hookWindowManagerAddView() {
        val callback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                L.guard("DuoHook addView") {
                    val view = param.args.getOrNull(0) as? View ?: return
                    val layoutParams = view.layoutParams ?: return
                    when (XposedHelpers.getIntField(layoutParams, "type")) {
                        AppContextResolver.TYPE_STATUS_BAR -> {
                            // A recreated window replaces a detached one; only an attached root that
                            // is still the live bar is left alone.
                            val existing = statusBarRoot
                            if (existing != null && existing.isAttachedToWindow) return
                            statusBarRoot = view
                            adoptHomeRoot(view)
                            L.i("status bar window found: ${view.javaClass.name}")
                            scheduleAttach(attempt = 0)
                        }
                        AppContextResolver.TYPE_NOTIFICATION_SHADE -> adoptShadeWindow(view)
                    }
                }
            }
        }
        L.guard("DuoHook hook addView") {
            XposedHelpers.findAndHookMethod(
                "android.view.WindowManagerImpl", lp.classLoader, "addView",
                View::class.java, ViewGroup.LayoutParams::class.java, callback
            )
        }
    }

    /** The bar inflates its children over a few seconds; retry until the icon strip exists. */
    private fun scheduleAttach(attempt: Int) {
        if (attempt > MAX_ATTEMPTS) {
            attachPending = false
            L.i("giving up after $MAX_ATTEMPTS attempts - status bar left untouched")
            // A ROM the module could not attach on must still leave evidence: send the same diagnostic
            // dump as a successful attach, so a report names the ids/probes that were tried. Without
            // this, the Samsung One UI user's report was just "loaded · stage=2" with nothing to act on.
            val ctx = app ?: statusBarRoot?.context
            if (ctx != null) {
                L.guard("DuoHook attach failed report") {
                    DuoSettingsClient.report(ctx, hookStatusPrefix(features.owner.tag) +
                        "attach failed after $MAX_ATTEMPTS attempts - see the diagnostic dump")
                    // No provider read on the failure path: the applied stage is already cached.
                    reporter.reportDiagnostics(ctx, host?.appliedStage ?: DuoGuard.OFF, null, host?.duo)
                }
            }
            return
        }
        // A callback is queued: until it attaches, a status sample is "pending", not "off".
        attachPending = true
        handler.postDelayed({
            L.guard("DuoHook attach #$attempt") {
                try {
                    val root = liveStatusBarRoot()
                    if (root == null) {
                        // The window can be recreated between scheduling and this callback. That is not
                        // a reason to end the retry silently: spend the same bounded budget. Log once,
                        // so a slow boot does not flood the report.
                        logOnce.once("attach-pending-window") {
                            L.w("attach #$attempt: status-bar window not attached yet - retrying")
                        }
                        scheduleAttach(attempt + 1)
                        return@guard
                    }
                    // Prefer the Application, but fall back to the bar window's own context: on a ROM
                    // where the module is injected late the Application may never have been captured.
                    val ctx = app ?: root.context
                    if (features.iosRuntime) {
                        // v3 has no separate host to attach; the runtime installs what it needs.
                        // This is the attach pass that seeds each surface instead.
                        attachPending = false
                        v3Attach()
                        return@guard
                    }
                    // A6: nothing attaches while no owner is named (off, kill switch, unreachable).
                    if (!features.duoRuntime) {
                        attachPending = false
                        return@guard
                    }
                    // One session supplies both the attach gate and the post-attach features. R36b-P2b:
                    // the key builds the host runtime; the provider snapshot is pinned as the settings
                    // source before enter(DUO) so the factory's first start reads it.
                    val snap = DuoGuard(ctx).session(IosAvailability.effective())
                    lastDuoSettings = snap.settings ?: lastDuoSettings ?: ModuleSettings.DEFAULT
                    val proof = if (ModeKeyController.current() == Mode.DUO) {
                        null
                    } else {
                        ModeKeyController.enter(Mode.DUO)
                    }
                    if (proof != null && !proof.built) {
                        // Honest refusal: the factory/start failed, so keep the stock bar and retry
                        // inside the existing bounded attach budget.
                        duoRuntime = null
                        scheduleAttach(attempt + 1)
                        return@guard
                    }
                    val runtime = duoRuntime
                    if (runtime == null) {
                        attachPending = false
                        return@guard
                    }
                    attachPending = false
                    // R36b-P1: a boot re-read must not change the owner frozen at the first
                    // authoritative read, so the commit goes through the same freeze helper.
                    val next = frozenFeatures(snap, snap.settings)
                    commitFeatures(snap.stage, snap.settings, snap.override, next, snap.revision)
                    runtime.onSettingsChanged(lastDuoSettings!!)
                    runtime.requestAttach()
                    // Installs the Duo-only layout listener and touch hook through the same diff.
                    applyDuoRegistrations()
                    L.i("Duo attached on attempt $attempt")
                    reporter.report(ctx, snap.stage, null, features.owner)
                } catch (t: Throwable) {
                    // A crashing step must not leave the status claiming `attached=pending` forever:
                    // clear it, then let L.guard log the failure as before.
                    attachPending = false
                    throw t
                }
            }
        }, if (attempt == 0) FIRST_DELAY_MS else RETRY_MS)
    }

    /**
     * FR-05/18: drives the element's own tap gestures from the status bar's touch stream.
     *
     * The status bar consumes touches before they reach the injected element view, so its OnTouch
     * listener never fired and the element's configured actions did nothing - only Auto Expand's edge
     * zones reacted. This hooks `dispatchTouchEvent` on the bar (the same layer Auto Expand uses) and
     * lets [DuoIconHost.handleElementTouch] claim only the touches that land on the element. Auto
     * Expand's zones yield to those touches, so one tap means one action.
     *
     * The runtime class is checked for a *declared* override: hooking an inherited
     * `ViewGroup.dispatchTouchEvent` would intercept every touch in the process.
     */
    private fun hookStatusBarTouch(root: View): (() -> Unit)? = installGuarded("DuoHook status bar touch") {
        // `dispatchTouchEvent` is inherited from ViewGroup, so this hooks the base method and the
        // identity guard below keeps it to the status-bar window only (hooking without the guard
        // would run for every touch in the process).
        val method = try {
            XposedHelpers.findMethodExact(
                root.javaClass, "dispatchTouchEvent", android.view.MotionEvent::class.java
            )
        } catch (t: Throwable) {
            L.w("no dispatchTouchEvent on ${root.javaClass.simpleName}: ${t.message}")
            return@installGuarded null
        }
        val unhook = XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (param.thisObject !== root) return
                // A6: a touch hook that outlives its owner must be inert before teardown completes.
                if (!features.duoRuntime) return
                try {
                    val event = param.args.getOrNull(0) as? android.view.MotionEvent ?: return
                    duoRuntime?.handleTouch(event, statusBarRoot)
                } catch (t: Throwable) {
                    L.w("element touch: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        })
        L.i("status bar touch hook installed (${root.javaClass.simpleName}) - FR-05/18")
        return@installGuarded { unhook.unhook() }
    }

    /**
     * Installs the main-bar layout listener as a removable Duo-only registration.
     *
     * The listener is what re-applies hiding after a layout pass; it has no business running while
     * iOS owns the bar. [attachLayoutListener] owns the actual listener identity, so removing the
     * exact instance it returned cannot strip a newer one.
     */
    private fun hookStatusLayout(): (() -> Unit)? {
        val root = statusBarRoot ?: return null
        attachLayoutListener(root)
        val listener = layoutListener ?: return null
        return {
            if (layoutListener === listener) {
                runCatching { root.removeOnLayoutChangeListener(listener) }
                layoutListenerRoot = null
                layoutListener = null
            }
        }
    }

    private fun attachLayoutListener(root: View) {
        L.guard("DuoHook layout listener") {
            if (layoutListenerRoot === root && layoutListener != null) return@guard
            layoutListenerRoot?.let { old ->
                layoutListener?.let { listener ->
                    runCatching { old.removeOnLayoutChangeListener(listener) }
                }
            }
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                L.guard("DuoHook onLayout") {
                    // Hide pass only. Do NOT re-read system state here: the status bar re-lays out on
                    // every clock tick, and refreshing Wi-Fi/cell/etc plus re-rendering Rive on each one
                    // kept SystemUI awake at ~1 Hz — the battery drain. State is already broadcast-driven.
                    // Orientation is an int compare and only posts work when it actually changed.
                    // The display listener covers a rotation that has not reached this configuration yet.
                    app?.let { noteOrientation(it.resources.configuration.orientation) }
                    // R3 A6: the full walk only when the hide state may have been undone.
                    host?.reapplyHidingIfNeeded()
                }
            }
            layoutListenerRoot = root
            layoutListener = listener
            root.addOnLayoutChangeListener(listener)
            // The keyguard's bar is inflated into the shade window when the lock screen appears, and the
            // shade window is the one that changes then - so its layout pass is the trigger for the
            // second hiding pass (FR-03b).
            shadeRoot?.let { addShadeLayoutListener(it) }
        }
    }

    /**
     * SystemUI's own panel state. This is the missing piece: the container attach order is not the
     * same as QS-vs-shade vs collapsed, so deriving visibility from which slot attached last left
     * both copies visible during the transition (and hid the shade copy). The ROM already reports:
     *
     *  - NotificationShadeWindowControllerImpl.onShadeOrQsExpanded(Boolean): true at the start of
     *    any QS/shade expansion, false when both are closed.
     *  - ShadeExpansionStateManager.onPanelExpansionChanged(... PanelType): QS_PANEL and
     *    NOTIFICATION_PANEL separately.
     *
     * Both hooks are after-only and never modify an argument or return value.
     */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else handler.post { block() }
    }

    private fun hookShadeExpansion(): (() -> Unit)? {
        val handles = ArrayList<XC_MethodHook.Unhook>()
        L.guard("DuoHook shade expansion") {
            val coverageCallback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val expanded = param.args.getOrNull(0) as? Boolean ?: return
                    onMain {
                        // R3 A4/A1/A6: the panel hook is shared. The aggregate boolean is tracked for
                        // both owners; only a real edge does work, so a per-frame drag stays cheap.
                        val changed = shadedOrQsExpanded != expanded
                        shadedOrQsExpanded = expanded
                        // R29: the SHADE surface can attach only while its battery host is visible.
                        // On AOSP 17 neither the per-panel hook (PanelType is absent) nor the shade
                        // window's layout listener fires on an expansion, so nothing re-ran the v3
                        // pass when the shade opened and the surface stayed refused. Re-run it once
                        // after the panel settles; the pass is idempotent (an attached surface keeps
                        // its one block, so creations stays 1).
                        if (changed && features.iosRuntime) {
                            // R31f: learn the shade/QS row roles from the same panel edge (one call
                            // per real change, never per frame), then run the idempotent attach.
                            v3?.onPanelState(qsExpanded, notificationExpanded)
                            // R31: the per-frame panel hook is absent here (AOSP 17 has no
                            // PanelType), so record the edge synchronously, before the settle
                            // delay, to capture the state at the transition. On ROMs with the
                            // panel hook the per-frame trace already records and this is skipped.
                            if (!panelHookInstalled) v3?.tracePullEdge(expanded)
                            handler.postDelayed({ v3Attach() }, SHADE_SETTLE_MS)
                        }
                        // R36 P0: pull boundaries for the probe (and, at value 3, the hand-off
                        // experiment) without touching the existing calls when it is off. This runs
                        // for both modes so isolation is measured whichever one owns the bar. Only
                        // the coverage path feeds the probe when the per-panel hook is absent; when
                        // both fire, one physical pull must not be ended here and restarted there.
                        if (!panelHookInstalled) {
                            DuoProbe.onPanel(if (expanded) "panel" else null, if (expanded) 1f else 0f)
                        }
                        // A6: the Duo part of this shared registration must not touch the torn-down
                        // Duo host while iOS (or nothing) owns the bar.
                        if (!features.duoRuntime) return@onMain
                        try {
                            if (changed) {
                                // D1-A: one volatile flag; only the home host stops drawing.
                                duoRuntime?.onPanelOpen(expanded)
                                L.i("shade/QS covered -> $expanded")
                            }
                        } catch (t: Throwable) {
                            L.w("shade/QS coverage: ${t.javaClass.simpleName}: ${t.message}")
                        }
                    }
                }
            }
            try {
                val cls = XposedHelpers.findClass(
                    "com.android.systemui.shade.NotificationShadeWindowControllerImpl",
                    lp.classLoader
                )
                val cover = ShadeCoverLookup.find(cls)
                if (cover == null) {
                    logCoverFallback("method absent")
                } else {
                    try {
                        handles += XposedBridge.hookMethod(cover, coverageCallback)
                        DuoLog.event(
                            ui = rom.id, surface = "shade", stage = "hook",
                            clazz = "NotificationShadeWindowControllerImpl",
                            hook = "onShadeOrQsExpanded", result = "ok"
                        )
                        L.i("shade/QS coverage hook installed")
                    } catch (t: Throwable) {
                        DuoLog.event(
                            ui = rom.id, surface = "shade", stage = "hook",
                            clazz = "NotificationShadeWindowControllerImpl",
                            hook = "onShadeOrQsExpanded", result = "fail",
                            reason = DuoLog.HOOK_INSTALL_FAILED,
                            detail = "${t.javaClass.simpleName}: ${t.message}"
                        )
                        logOnce.once("shade-cover-error") {
                            L.w("shade/QS coverage hook error (onShadeOrQsExpanded): ${t.javaClass.simpleName}: ${t.message}")
                        }
                    }
                }
            } catch (t: Throwable) {
                logCoverFallback("${t.javaClass.simpleName}: ${t.message}")
            }

            var phase = "manager"
            try {
                val cls = XposedHelpers.findClass(
                    "com.android.systemui.shade.ShadeExpansionStateManager",
                    lp.classLoader
                )
                phase = "panelType"
                val panelType = XposedHelpers.findClass(
                    "com.android.systemui.shade.PanelType", lp.classLoader
                )
                phase = "method"
                handles += XposedHelpers.findAndHookMethod(
                    cls, "onPanelExpansionChanged",
                    Float::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType, String::class.java, panelType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val expanded = param.args.getOrNull(1) as? Boolean ?: return
                            val type = param.args.getOrNull(4)?.toString().orEmpty()
                            val fraction = param.args.getOrNull(0) as? Float ?: 0f
                            onMain {
                                val panelOwner = ShadeExpansionClassifier.ownerOf(type)
                                // Developer pull trace: record one line per callback from the real v3
                                // engine state. NONE has no surface, and the runtime checks the switch
                                // before any work, so this stays a volatile read when the trace is off.
                                when (panelOwner) {
                                    ShadeOwner.QS -> v3?.tracePull("qs", fraction)
                                    ShadeOwner.NOTIFICATION -> v3?.tracePull("shade", fraction)
                                    ShadeOwner.NONE -> { }
                                }
                                val wasPanelExpanded = when (panelOwner) {
                                    ShadeOwner.QS -> qsExpanded
                                    ShadeOwner.NOTIFICATION -> notificationExpanded
                                    ShadeOwner.NONE -> null
                                }
                                val wasCovered = shadedOrQsExpanded
                                // Track the panel/aggregate booleans for both owners; the iOS branch
                                // below consumes only the edge, the Duo body consumes the owner.
                                when (panelOwner) {
                                    ShadeOwner.QS -> qsExpanded = expanded
                                    ShadeOwner.NOTIFICATION -> notificationExpanded = expanded
                                    ShadeOwner.NONE -> { }
                                }
                                // Aggregate (when present): a false event means both parts
                                // are actually collapsed; true is covered above.
                                if (type.contains("SHADE_PANEL") && !expanded) {
                                    qsExpanded = false
                                    notificationExpanded = false
                                }
                                val covered = qsExpanded || notificationExpanded
                                shadedOrQsExpanded = covered
                                val changed = (wasPanelExpanded != null &&
                                    wasPanelExpanded != expanded) || wasCovered != covered
                                // R31d fix 1: the shade header can already exist but not be shown at
                                // its birth, and QS may be the surface that held the aggregate true.
                                // Each real panel edge retries the v3 attach once after it settles
                                // (v3Attach is a no-op while stopped and its running guard coalesces).
                                // On a ROM where the coverage hook above also fires, this is a second
                                // idempotent settle pass (one block per row), not a per-frame call.
                                if (changed && features.iosRuntime) {
                                    // R31f: one role-learning call per real panel edge; the row roles
                                    // decide which settings the block uses without reattaching it.
                                    v3?.onPanelState(qsExpanded, notificationExpanded)
                                    handler.postDelayed({ v3Attach() }, SHADE_SETTLE_MS)
                                }
                                // R36 P0: pull boundaries from the computed owner/fraction. This runs
                                // for both modes so isolation is measured whichever one owns the bar.
                                val owner = when {
                                    // In full shade QS_PANEL can stay expanded; the
                                    // notification surface is the visible one then.
                                    notificationExpanded -> "shade header"
                                    qsExpanded -> "qs header"
                                    else -> null
                                }
                                DuoProbe.onPanel(owner, fraction)
                                // A6: this callback is shared; the Duo part runs only while Duo owns
                                // the bar and never touches a torn-down host.
                                if (!features.duoRuntime) return@onMain
                                try {
                                    if (covered != wasCovered) {
                                        // D1-A: one volatile flag; only the home host stops drawing.
                                        // P2d: the panel callback is O(1) for Duo; discovery and host
                                        // registration only ever run through attach passes.
                                        duoRuntime?.onPanelOpen(covered)
                                        // Legacy extra-bar attach stays reachable until P2e. The runtime
                                        // owns every surface and `host` is null, so skip the whole
                                        // per-expansion attach/hide path instead of calling a no-op.
                                        val legacyHost = host
                                        if (covered && legacyHost != null) {
                                            shadeRoot?.let { root ->
                                                attachExtraBars(root)
                                                shadeHeader?.let { header ->
                                                    legacyHost.rearmShadeAttach(header, root)
                                                }
                                            }
                                        }
                                        // R27-A1: a panel edge can change the shade/QS icon tint. Re-read
                                        // every registered surface and redraw, once per edge.
                                        BarTint.reseedRegisteredSurfaces()
                                        duoRuntime?.onBarAppearanceChanged()
                                    }
                                    val ownerKey = when (owner) {
                                        "shade header" -> "notification"
                                        "qs header" -> "qs"
                                        else -> "collapsed"
                                    }
                                    if (ownerKey != lastPanelOwner) {
                                        lastPanelOwner = ownerKey
                                        DuoLog.event(
                                            ui = rom.id, surface = "shade", stage = "owner",
                                            hook = "onPanelExpansionChanged", result = "ok",
                                            detail = ownerKey
                                        )
                                    }
                                } catch (t: Throwable) {
                                    L.w("panel expansion: ${t.javaClass.simpleName}: ${t.message}")
                                }
                            }
                        }
                    }
                )
                panelHookInstalled = true
                DuoLog.event(
                    ui = rom.id, surface = "shade", stage = "hook",
                    clazz = "ShadeExpansionStateManager",
                    hook = "onPanelExpansionChanged", result = "ok"
                )
                L.i("shade panel expansion hook installed")
            } catch (t: Throwable) {
                DuoLog.event(
                    ui = rom.id, surface = "shade", stage = "hook",
                    clazz = "ShadeExpansionStateManager",
                    hook = "onPanelExpansionChanged", result = "fallback",
                    reason = DuoLog.PANEL_HOOK_ABSENT,
                    detail = "${t.javaClass.simpleName}: ${t.message}"
                )
                L.w("shade panel expansion hook unavailable: ${t.javaClass.simpleName}: ${t.message}")
                L.w("shade panel expansion lookup failed at phase=$phase sdk=${Build.VERSION.SDK_INT} panelFallback=attach-order - panel owner falls back to attach order: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        if (handles.isEmpty()) return null
        return {
            for (unhook in handles) {
                try {
                    unhook.unhook()
                } catch (_: Throwable) {
                }
            }
            panelHookInstalled = false
            lastPanelOwner = null
            qsExpanded = false
            notificationExpanded = false
            shadedOrQsExpanded = false
        }
    }

    /**
     * The shade/QS coverage hook is optional: without it the panel owner uses the attach-order fallback.
     * Log once and record a per-piece fallback event, never the required-hook failure wording.
     */
    private fun logCoverFallback(detail: String) {
        DuoLog.event(
            ui = rom.id, surface = "shade", stage = "hook",
            clazz = "NotificationShadeWindowControllerImpl",
            hook = "onShadeOrQsExpanded", result = "fallback",
            reason = DuoLog.HOOK_ABSENT,
            detail = detail
        )
        logOnce.once("shade-cover-fallback") {
            L.i("shade/QS coverage hook unavailable ($detail) - panel owner uses attach order")
        }
    }

    /**
     * Removes the one shared shade layout listener and its pending settle when no owner remains (D).
     * Idempotent; the next attach/layout installs it again.
     */
    private fun detachShadeLayoutListener() {
        shadeLayoutWindow?.let { window ->
            shadeLayoutListener?.let { listener ->
                runCatching { window.removeOnLayoutChangeListener(listener) }
            }
        }
        shadeLayoutWindow = null
        shadeLayoutListener = null
        shadeSettle?.let { handler.removeCallbacks(it) }
        shadeSettle = null
        shadeSettleHeaderAttempted = false
    }

    /**
     * The shade window's layout pass: re-runs the hide pass and attaches the lock-screen/QS bars. The
     * ROM re-shows its icons once more after the drag settles, so one debounced pass follows; it is
     * stored so a burst of layout passes replaces it instead of stacking a second settle burst.
     */
    private fun addShadeLayoutListener(shade: View) {
        if (shadeLayoutWindow === shade && shadeLayoutListener != null) return
        // A new window replaces the old listener, so exactly one is ever installed.
        detachShadeLayoutListener()
        shadeLayoutWindow = shade
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            L.guard("DuoHook onShadeLayout") {
                // A6: this listener is shared (both modes need it), but each mode's work is separate.
                val duo = features.duoRuntime
                val ios = features.iosRuntime
                if (!duo && !ios) return@guard
                // R34/A: this listener runs on every layout pass. Only the cheap, change-gated hide
                // check and the owner re-show stay here; resolving the keyguard strip and attaching
                // the extra bars is debounced into the settle below (one per layout burst / real
                // transition). No full-window walk, re-seed or re-assert runs per pass.
                if (duo) {
                    // R3 A1/A6: every Duo call below is gated on a live host. While iOS owns the bar
                    // the settings apply drops the Duo host, so a torn-down instance is never touched.
                    // The full walk only runs when the hide state may have been undone.
                    host?.reapplyHidingIfNeeded()
                    // Exactly one copy may be visible at any stage. The owner is updated by the last
                    // successful QS/shade attach; showing it here also hides the other copy on every
                    // layout, so entering/exiting QS cannot leave both on screen.
                    host?.showSurfaceOwner()
                }
                if (shadeSettle == null) shadeSettleHeaderAttempted = false
                shadeSettle?.let { handler.removeCallbacks(it) }
                val settle = Runnable {
                    shadeSettle = null
                    L.guard("DuoHook shade settle") {
                        // The keyguard strip can be inflated after the shade window was adopted, and
                        // it can be re-inflated while the window stays the same. Re-resolve it once
                        // per settle, not on every layout pass (A2).
                        refreshKeyguardRoot(shade)
                        attachExtraBars(shade)
                        if (!shadeSettleHeaderAttempted) {
                            shadeSettleHeaderAttempted = true
                            if (duo) shadeHeader?.let { host?.attachShadeHeader(it, shadeRoot) }
                        }
                        if (duo) {
                            // The settle is the one full hide pass after the transition; the per-layout
                            // callback above is only a cheap re-show check.
                            host?.reapplyHiding()
                            host?.showSurfaceOwner()
                            // Snapshot the header's layout while the shade is open. The app-only dump
                            // happens after the shade closed, by which point these bounds are gone
                            // (Issue #1: the element jumps when Quick Settings expands).
                            if (host != null) {
                                shadeHeader?.let {
                                    reporter.captureExtras(Diag.treeText("shade header (as last laid out)", it))
                                }
                            }
                            // R36b-P2c: the settle follows a real layout burst, so it is the right
                            // moment for one coalesced Duo host-birth pass. iOS keeps its v3Attach.
                            duoRuntime?.requestAttach()
                        }
                        v3Attach()
                    }
                }
                shadeSettle = settle
                handler.postDelayed(settle, SHADE_SETTLE_MS)
            }
        }
        shadeLayoutListener = listener
        shade.addOnLayoutChangeListener(listener)
    }

    /**
     * FR-03b: the two extra bars that carry their own icon strip, both inside the shade window. The ids
     * are read out of the device's SystemUI (`reverse/SystemUI-device.apk`): the lock screen's
     * `KeyguardStatusBarView` uses `system_icons`, and the pulled-down shade's header
     * (`combined_qs_header`) uses `shade_header_system_icons`. Both draw their own stock icons, which is
     * why the lock screen and the shade looked untouched until they were handled.
     */
    private fun attachExtraBars(shade: View) {
        if (!features.duoRuntime) return
        // R3 A6: the shade fires a layout pass per frame. The Duo extra bars had no throttle, so every
        // pass re-resolved strips and re-ran `attachExtra`/`attachShadeHeader`. One attempt per 500 ms
        // is enough for a transition; the settle below still completes the pass.
        val now = SystemClock.uptimeMillis()
        if (now - lastDuoExtraAttachAt < DUO_EXTRA_ATTACH_MIN_MS) return
        lastDuoExtraAttachAt = now
        val host = host
        if (host == null) {
            ShadeProbe.logOnce("shadeProbe:attachExtraBars:noHost", "attachExtraBars host=null (main bar not ready)")
            return
        }
        ShadeProbe.logOnce(
            "shadeProbe:attachExtraBars:window",
            "attachExtraBars window=${ShadeProbe.describe(shade)} attached=${shade.isAttachedToWindow}"
        )
        // R34/A: a re-seed + full redraw after every attach is the measured hot path. Only a newly
        // created/adopted surface needs its tint seeded; a real panel edge reseeds separately.
        val surfacesBefore = host.extraSlotKey()
        host.attachExtra("keyguard bar", shade, rom.keyguardContainerId)
        // The shade header is not in this window; it arrives through hookShadeHeader. It is built early,
        // often before the main bar has attached, so this is also where a failed attempt is retried.
        val header = shadeHeader
        ShadeProbe.logOnce(
            "shadeProbe:attachExtraBars:header:${header != null}",
            "attachExtraBars header=${if (header == null) "absent" else ShadeProbe.describe(header)}"
        )
        if (header == null) {
            // The vendor header controller may not have run yet (live enable-from-off); the visible QS
            // cluster is still resolvable from the shade window, so never stop at "no header".
            val result = host.attachShadeWindow(shade)
            ShadeProbe.logOnce("shadeProbe:attachShadeWindow:$result", "attachShadeWindow result=$result")
            // R27-A1: only a just-attached extra surface can carry a different tint from home.
            if (host.extraSlotKey() != surfacesBefore) {
                host.reseedSurfaceTints()
                duoRuntime?.onBarAppearanceChanged()
            }
            return
        }
        val result = host.attachShadeHeader(header, shade)
        ShadeProbe.logOnce("shadeProbe:attachShadeHeader:$result", "attachShadeHeader result=$result")
        // R10: vivo keeps a GONE/INVISIBLE `combined_qs_header` in the tree, so a present header is not
        // proof of a usable one. Only a dead header falls back to the window; a usable header that is
        // simply not laid out yet keeps the existing bounded retry (no second attach path).
        if (!result &&
            ShadeRoute.shouldTryWindow(
                header.isAttachedToWindow, header.visibility, header.isShown
            )
        ) {
            val windowResult = host.attachShadeWindow(shade)
            ShadeProbe.logOnce(
                "shadeProbe:attachShadeWindow:fallback:$windowResult",
                "attachShadeWindow fallback (dead header) result=$windowResult"
            )
        }
        // R27-A1: after the keyguard/shade attaches, re-read their own surface tints only when an
        // attach actually created/adopted a surface (or on the panel edge in onPanelExpansionChanged).
        if (host.extraSlotKey() != surfacesBefore) {
            host.reseedSurfaceTints()
            duoRuntime?.onBarAppearanceChanged()
        }
    }

    /**
     * FR-03b: hides icon views as the ROM adds them.
     *
     * A hiding pass on a layout change is not enough on the shade header - the ROM repopulates its
     * `StatusIconContainer` afterwards, so the icons came back after every pass. `StatusIconContainer`
     * is the one container all three bars use for their icons, so hooking the method that adds an
     * icon catches every icon in every bar at the moment it arrives.
     *
     * R8: `XposedBridge.hookAllMethods` is declared-only and the vendor containers declare
     * `onViewAdded`/`onViewRemoved`, not `addView`. The targets come from
     * [IconContainerHooks.declaredTargets] and the reported count is the real unhook count, so a
     * container that declares neither keeps the layout pass as its documented fallback.
     */
    private fun hookStatusIconContainer() {
        L.guard("DuoHook icon container") {
            val callback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    L.guard("DuoHook icon added") {
                        // R8: only an add is an arrival; `onViewRemoved` must not masquerade as one.
                        val added = param.method.name == "onViewAdded"
                        if (!added) return@guard
                        val child = param.args.firstOrNull() as? View ?: return@guard
                        // R34 A3 fix 1: a nested battery row can be born under an unchanged direct
                        // child. Bump the row generation and coalesce one pass rather than attaching
                        // synchronously for every icon in a burst.
                        if (features.iosRuntime && IosV3Status.active) {
                            handler.removeCallbacks(birthAttachRunnable)
                            handler.post(birthAttachRunnable)
                        }
                        // A6: feed only the owner that is live. The other mode's fields are null while
                        // it is off, but the explicit gate keeps a slow async callback from reaching a
                        // host created for the other mode during a live switch.
                        if (features.duoRuntime) {
                            host?.onStatusIconAdded(child)
                            // R36b-P2c: an icon arrival is also a Duo host-birth signal. requestAttach
                            // is coalesced and O(1), so an icon burst still costs one queued pass.
                            duoRuntime?.requestAttach()
                        }
                    }
                }
            }
            var classes = 0
            var methods = 0
            for (name in IconContainerHooks.CLASS_NAMES) {
                try {
                    val cls = XposedHelpers.findClass(name, lp.classLoader)
                    classes++
                    val targets = IconContainerHooks.declaredTargets(cls)
                    if (targets.isEmpty()) {
                        logOnce.once("iconContainer:noTargets:$name") {
                            L.w("$name: no declared onViewAdded/onViewRemoved")
                        }
                        continue
                    }
                    for (method in targets) {
                        methods += XposedBridge.hookAllMethods(cls, method, callback).size
                    }
                } catch (_: Throwable) {
                }
            }
            L.i("status icon container hooks installed: classes=$classes methods=$methods")
            if (methods == 0) {
                logOnce.once("iconContainer:noMethods") {
                    L.w("status icon container hooks: no declared onViewAdded/onViewRemoved - layout pass remains the fallback")
                }
            }
        }
    }

    /**
     * Captures the colour SystemUI tints its own icons, so the Duo element can match the bar (black on a
     * light bar, white on a dark one) - the "chameleon" behaviour across apps.
     *
     * Both entry points are best-effort: `onDarkChanged(ArrayList, float, int)` is the AOSP one and
     * `setIconColor(int, boolean)` the spellings OEM builds added around it. When neither exists the
     * element falls back to the system day/night setting (see [BarTint]).
     */
    private fun hookBarAppearance() {
        L.guard("DuoHook bar appearance") {
            val cls = XposedHelpers.findClass(
                "com.android.systemui.statusbar.StatusBarIconView", lp.classLoader
            )
            val callback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        // `onDarkChanged` carries a float `darkIntensity` and an int `tint`; some OEM
                        // builds pass the intensity as an int too. [BarTint.pickTint] keeps only the
                        // int(s) that can be a resolved colour, so an intensity is never read as one.
                        // R27: the source is the hooked method's own name, observed per callback.
                        val observation =
                            BarTint.observationOf(param.args, param.method.name)
                        val color = observation.rawColor
                        // The shared work (remember the bar colour) always runs; only the owning
                        // mode's redraw is branched. The StatusBarIconView is the per-surface owner:
                        // report 20261130-122727 measured three independent bars in one process, so a
                        // single global capture let the last callback win for all of them.
                        if (color != 0 &&
                            BarTint.update(color, param.thisObject, observation = observation)
                        ) {
                            if (features.duoRuntime) duoRuntime?.onBarAppearanceChanged()
                        }
                    } catch (t: Throwable) {
                        L.w("bar tint: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            }
            XposedBridge.hookAllMethods(cls, "onDarkChanged", callback)
            XposedBridge.hookAllMethods(cls, "setIconColor", callback)
            L.i("bar appearance hook installed (StatusBarIconView) - FR-15b")
        }
    }

    private fun hookFlashlight(): (() -> Unit)? = installGuarded("DuoHook flashlight") {
        val cls = XposedHelpers.findClass(
            "com.android.systemui.statusbar.policy.FlashlightControllerImpl",
            lp.classLoader
        )
        val unhook = XposedHelpers.findAndHookMethod(
            cls, "dispatchListeners",
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!features.duoRuntime) return
                    // dispatchListeners(int what, boolean value): type 1 is onFlashlightChanged;
                    // 2 is availability, 6 is night-light, and 0 is an error. Treating every
                    // callback as the torch state made availability updates light the icon while
                    // the torch was off.
                    val what = param.args.getOrNull(0) as? Int ?: return
                    val state = flashlightStateFromDispatch(
                        what,
                        param.args.getOrNull(1) as? Boolean ?: false
                    ) ?: return
                    onMain { duoRuntime?.onFlashlightChanged(state) }
                }
            }
        )
        L.i("flashlight event hook installed")
        return@installGuarded { unhook.unhook() }
    }

    private fun hookScreenshot(): (() -> Unit)? = installGuarded("DuoHook screenshot") {
        // AOSP/OnePlus route every screenshot request (hardware key, QS tile, assistant, long screenshot)
        // through TakeScreenshotExecutorImpl.executeScreenshotsAsync. Hooking the async executor catches
        // the request before the capture; it is the same surface on the measured OxygenOS SystemUI.
        val cls = XposedHelpers.findClass(
            "com.android.systemui.screenshot.TakeScreenshotExecutorImpl",
            lp.classLoader
        )
        val hooks = XposedBridge.hookAllMethods(cls, "executeScreenshotsAsync", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!features.duoRuntime) return
                duoRuntime?.onScreenshot()
            }
        })
        if (hooks.isEmpty()) return@installGuarded null
        L.i("screenshot event hook installed")
        return@installGuarded {
            for (unhook in hooks) {
                try {
                    unhook.unhook()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun hookKeyguardUnlock(): (() -> Unit)? = installGuarded("DuoHook keyguard unlock") {
        // ACTION_USER_PRESENT is not delivered to this receiver on OxygenOS, so hook the measured
        // keyguard manager instead. notifyKeyguardAuthenticated(true) is the successful PIN/biometric
        // path; onKeyguardFadedAway is the completion fallback.
        val cls = XposedHelpers.findClass(
            "com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager",
            lp.classLoader
        )
        val handles = ArrayList<XC_MethodHook.Unhook>()
        try {
            handles += XposedHelpers.findAndHookMethod(
                cls,
                "notifyKeyguardAuthenticated",
                java.lang.Boolean.TYPE,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!features.duoRuntime) return
                        if (param.args.firstOrNull() == true) {
                            L.i("keyguard authenticated -> unlock event")
                            duoRuntime?.onUnlock()
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            L.w("keyguard authenticated hook unavailable: ${t.javaClass.simpleName}: ${t.message}")
        }
        try {
            handles += XposedHelpers.findAndHookMethod(
                cls, "onKeyguardFadedAway", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!features.duoRuntime) return
                        L.i("keyguard faded away -> unlock fallback")
                        duoRuntime?.onUnlock()
                    }
                }
            )
        } catch (t: Throwable) {
            L.w("keyguard faded-away hook unavailable: ${t.javaClass.simpleName}: ${t.message}")
        }
        if (handles.isEmpty()) return@installGuarded null
        L.i("keyguard unlock hook installed")
        return@installGuarded {
            for (unhook in handles) {
                try {
                    unhook.unhook()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Arms the header-ready trigger for [view], replacing any trigger from an earlier capture.
     *
     * The header is typically built while the shade is collapsed, so a plain `post` ran against a
     * 0x0/GONE view. The trigger calls the same attach exactly once when the header is laid out; the
     * host's bounded retry and the panel-expansion re-arm remain the fallbacks.
     */
    private fun armShadeHeaderTrigger(view: View) {
        shadeHeaderTrigger?.detach()
        val trigger = ShadeHeaderTrigger(view) { header ->
            host?.attachShadeHeader(header, shadeRoot)
        }
        shadeHeaderTrigger = trigger
        trigger.arm()
    }

    /**
     * FR-03b: the pulled-down shade's header.
     *
     * Decompiled from the device's SystemUI rather than guessed:
     * `com.android.systemui.qs.dagger.OplusQSModuleEx.providesShadeHeaderView` takes the shade window,
     * finds the `qs_header_stub` ViewStub inside it, sets it to `R.layout.combined_qs_header` and
     * inflates it - returning the header view. So the header *is* in the shade window's tree, but only
     * after the stub inflates, which is why searching for it at boot found nothing. This takes the
     * returned view, which is the only moment it is handed over directly.
     */
    private fun hookShadeHeader() {
        // The controller that owns the header is the reliable hand-over: it is handed the header view
        // directly, whatever inflated it.
        L.guard("DuoHook shade header controller") {
            val cls = try {
                XposedHelpers.findClass(
                    "com.android.systemui.shade.ShadeHeaderController", lp.classLoader
                )
            } catch (t: Throwable) {
                ShadeProbe.log("ShadeHeaderController not found: ${t.javaClass.simpleName}: ${t.message}")
                throw t
            }
            ShadeProbe.log("ShadeHeaderController found: ${cls.name}")
            try {
                XposedBridge.hookAllConstructors(cls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        L.guard("DuoHook shade header ctor") {
                            val view = param.args.firstOrNull() as? View
                            if (view == null) {
                                ShadeProbe.log("ShadeHeaderController ctor fired without a View arg " +
                                    "(args=${param.args?.size ?: 0})")
                                return@guard
                            }
                            ShadeProbe.log("ShadeHeaderController ctor fired header=${ShadeProbe.describe(view)}")
                            ShadeProbe.tree("header (ctor)", view)
                            L.i("shade header view: ${view.javaClass.name}")
                            shadeHeader = view
                            if (features.duoRuntime) {
                                armShadeHeaderTrigger(view)
                                // R36b-P2c: the header owns the keyguard/shade rows, so a new header
                                // is a host-birth trigger. Coalesced, O(1).
                                duoRuntime?.requestAttach()
                            }
                            v3Attach()
                        }
                    }
                })
                ShadeProbe.log("ShadeHeaderController constructor hook installed")
            } catch (t: Throwable) {
                ShadeProbe.log("ShadeHeaderController constructor hook failed: ${t.javaClass.simpleName}: ${t.message}")
                throw t
            }
        }
        L.guard("DuoHook shade header") {
            try {
                XposedHelpers.findAndHookMethod(
                    "android.view.ViewStub", lp.classLoader, "inflate",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            L.guard("DuoHook stub inflate") {
                                val view = param.result as? View ?: return@guard
                                ShadeProbe.logOnce(
                                    "shadeProbe:inflate:${ShadeProbe.key(view)}",
                                    "ViewStub.inflate fired root=${ShadeProbe.describe(view)}"
                                )
                                val ctx = app ?: return@guard
                                val id = RomResources.id(ctx, rom, "shade_header_system_icons")
                                if (id == 0 || view.findViewById<View>(id) == null) return@guard
                                ShadeProbe.log("shade header inflated from a stub: ${ShadeProbe.describe(view)}")
                                ShadeProbe.tree("header (stub)", view)
                                L.i("shade header inflated from a stub: ${view.javaClass.name}")
                                shadeHeader = view
                                if (features.duoRuntime) {
                                    armShadeHeaderTrigger(view)
                                    // R36b-P2c: same host-birth trigger for a stub-inflated header.
                                    duoRuntime?.requestAttach()
                                }
                                v3Attach()
                            }
                        }
                    }
                )
                ShadeProbe.log("ViewStub.inflate hook installed")
            } catch (t: Throwable) {
                ShadeProbe.log("ViewStub.inflate hook failed: ${t.javaClass.simpleName}: ${t.message}")
                throw t
            }
        }
    }

    private companion object {
        const val FIRST_DELAY_MS = 2_500L

        /** How long a late injection waits for the Application before it relies on the bar's context. */
        const val BOOTSTRAP_RETRY_MS = 500L
        const val MAX_BOOTSTRAP_ATTEMPTS = 20

        /** After a shade drag settles, the ROM re-shows its icon views once more. */
        const val SHADE_SETTLE_MS = 400L

        /** R34/B4: bounded fallback for a live Duo->iOS start when no pre-draw arrives. */
        const val DEFERRED_IOS_START_MS = 400L

        /** Give the restart broadcast a moment to finish before the process goes. */
        const val RESTART_DELAY_MS = 300L

        /** The process-wide alive beat (20 s cadence); the app treats 90 s without a write as gone. */
        const val HEARTBEAT_MS = 20_000L

        /** How long a burst of settings changes is allowed to settle before one apply runs. */
        const val SETTINGS_DEBOUNCE_MS = 250L
        const val RETRY_MS = 2_000L
        const val MAX_ATTEMPTS = 6

        /** R3 A6: the plain-Duo extra bars use the same cadence. */
        const val DUO_EXTRA_ATTACH_MIN_MS = 500L
    }
}

/**
 * FIX 1 / C11: a settings apply that only failed because the provider was unreachable must not restore
 * the stock iOS icons. The snapshot then still says [BarOwner.NONE] (the default), so the owner alone
 * cannot tell "unreachable" apart from "the user switched iOS off"; the decision action can.
 *
 * Pure, so the order in `settingsApply` is pinned without an Android/SystemUI seam.
 */
internal fun keepIosOnUnreachable(owner: BarOwner, action: SettingsApplyAction): Boolean =
    owner == BarOwner.NONE && action == SettingsApplyAction.KEEP_UNREACHABLE
