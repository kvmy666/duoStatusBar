package io.github.kvmy666.duostatusbar.hook

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.diag.HostDrawProbe
import io.github.kvmy666.duostatusbar.hook.diag.HostFacts
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import io.github.kvmy666.duostatusbar.hook.locate.HostChoice
import io.github.kvmy666.duostatusbar.hook.locate.HostLocator
import io.github.kvmy666.duostatusbar.hook.locate.HostSize
import io.github.kvmy666.duostatusbar.hook.locate.HostSurface
import io.github.kvmy666.duostatusbar.hook.locate.toHostSurface
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRegistry
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.HostPlacement
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BirthWatcher
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import io.github.kvmy666.duostatusbar.hook.v3.IosV3NodeNames
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import java.util.IdentityHashMap

/**
 * The roots the Duo runtime discovers rows in. [bar] is the status-bar window root: the size owner is
 * capped by its height and the locked seat is computed inside it. It defaults to the home root.
 */
internal data class DuoRoots(
    val home: () -> View?,
    val keyguard: () -> View? = { null },
    val shade: () -> View? = { null },
    val bar: () -> View? = { home() }
)

/**
 * The R1 Canvas Duo runtime on the iOS v3 host model (R36b-P2b: HOME, P2c: + KEYGUARD, P2d: + SHADE/QS).
 *
 * It adopts each stock battery row as a host, registers it in its own [HostGateRegistry], hides the
 * row's Wi-Fi/cell slots through the container's own ignore list and paints [DuoCanvasRing] into the
 * host canvas. The stock battery is never hidden: it *is* the host. The shade window can hold two real
 * `quick_qs_status_icons` rows (plus a third that can be 0x0); discovery refuses a 0x0 row and adopts
 * each real row once, so two hosts, never one shared host.
 *
 * One [DuoState] per runtime holds the shared visual; every row's [DuoHostRenderer] reads it, so the
 * rows cannot drift (F8/T2). The existing [DuoStateMonitor] stays the platform/event source and feeds
 * that state through [DuoState.adopt]. There is no Rive in this phase.
 *
 * D1-A: one volatile `panelOpen` flag; only the home host stops drawing while the panel is not fully
 * closed. The keyguard, shade and QS hosts draw at rest and while the panel moves; the vendor keeps
 * their alpha. [DuoClipLedger] extends the ancestors' clip bounds (design §12 D2) and forces the
 * overlapping-rendering alpha clip off on the host ancestors while the ink overflows (F2).
 */
internal class DuoRuntime(
    private val context: Context,
    private val classLoader: ClassLoader,
    private val registry: ActiveRegistry,
    private val roots: DuoRoots,
    private val settingsProvider: () -> ModuleSettings,
    private val featuresProvider: () -> FeatureSet,
    private val surfaces: Set<IosV3Surface> = setOf(IosV3Surface.HOME),
    private val onPathFailure: (String) -> Unit = {},
    private val installHooks: Boolean = true,
    private val startMonitor: Boolean = true,
    private val monitorFactory: (Context, DuoStateHost) -> DuoMonitorControl =
        { c, h -> DuoStateMonitor(c, h) },
    /**
     * R36b-F6: the keyguard lock state the keyguard row reads on transitions. `null` (unknown or an
     * unreadable provider) must draw, never blank the lock ring; tests supply a fixture.
     */
    private val keyguardShowingProvider: () -> Boolean? = {
        runCatching {
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)
                ?.isKeyguardLocked
        }.getOrNull()
    },
    /** The unlock-grace clock; a test seam. Production uses the monotonic uptime clock. */
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    /**
     * The Animated renderer factory. A test seam only: production builds the offscreen Rive sink with
     * the DuoSeat px size. The default keeps every existing caller (and test) source-compatible.
     */
    private val riveFactory: (Context, String, Int, Int, (Int, Bitmap) -> Unit, (String) -> Unit) -> DuoRiveSink =
        { c, style, w, h, frame, dead -> DuoRiveOffscreen(c, style, w, h, frame, dead) },
) : ModeRuntime, DuoStateHost {

    override val mode: Mode = Mode.DUO

    private companion object {
        /** Root-walk cap; a real status-bar tree is far shorter. */
        const val MAX_ROOT_WALK = 512

        /**
         * How long the keyguard row stays stopped after an unlock event even if the provider still
         * reports "locked". The provider flips late (measured ~0.28 s after the event) while the
         * going-away transition runs, so without this grace the row drew through the transition.
         */
        const val KEYGUARD_UNLOCK_GRACE_MS = 700L

        /** The fixed discovery order: home, keyguard, then the shade window (shade before qs). */
        val SURFACE_ORDER = listOf(
            IosV3Surface.HOME,
            IosV3Surface.KEYGUARD,
            IosV3Surface.SHADE,
            IosV3Surface.QS
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private val density: Float get() = context.resources.displayMetrics.density

    internal val gate = HostGateRegistry()
    private val ignored = DuoIgnoredSlots()
    private val clips = DuoClipLedger()

    private val rows = ArrayList<DuoRow>()
    private val adopted: MutableMap<View, DuoRow> = IdentityHashMap()

    /**
     * R41 merge: surfaces detached after a vendor fight. A fought surface is re-adopted only by a new
     * runtime (a mode restart or a new process), never by a later discovery pass in this runtime.
     */
    private val suppressedSurfaces = HashSet<String>()

    /** R41 merge: the fight fact per detached surface, kept after the row/hold is gone. */
    private data class FightFact(val reasserts: Int, val slots: List<String>)

    private val vendorFights = LinkedHashMap<String, FightFact>()

    /**
     * R41 merge: this runtime's own shade/QS share measurement. Kept locally so a runtime that owns
     * neither surface cannot overwrite the process-wide marker or trust another runtime's decision.
     */
    private var shadeQsShared: Boolean = false

    /** True once this runtime published a share decision, so only its owner may clear the marker. */
    private var ownsShadeQsDecision: Boolean = false

    /** Last `state|reason|hostToken` written per surface name, so `duo host:` logs only transitions. */
    private val hostStates = HashMap<String, String>()

    /** The last `duo host:` line per surface name, read by [diagnosticRows] without another walk. */
    private val hostLineBySurface = LinkedHashMap<String, String>()

    /** R37 B2: the last `duo hide proof` line per surface, read by [diagnosticRows]. */
    private val hideProofBySurface = LinkedHashMap<String, String>()

    /** R37 B2: at most one pending post-layout probe per surface, so a reapply never stacks posts. */
    private val hideProofPending = HashMap<String, Runnable>()

    /** The last `duo size:` line, so it is written once per real geometry change. */
    private var lastSizeLine = ""

    private var settings: ModuleSettings =
        runCatching { settingsProvider() }.getOrNull() ?: ModuleSettings.DEFAULT

    /** The one shared visual state; every row's renderer subscribes to exactly this instance. */
    private val state = DuoState(context)

    /** The size owner: the home battery's width at its first adoption, before any hide runs. */
    private var sizeBasePx = 0

    /** The exact stock battery instance whose ink pinned [sizeBasePx]; never re-based while owned. */
    private var sizeOwnerHost: View? = null

    /** The config (orientation|density|fontScale) the base was captured under; a change re-pins it. */
    private var sizeCapturedConfigKey: String = ""

    /** The density the stock base was measured at; a density change scales the cached px base once. */
    private var sizeCapturedDensityDpi: Int = 0

    /** Test seam: override the config key/density without installing a real config listener. */
    private var configKeyOverrideForTest: String? = null
    private var densityOverrideForTest: Int? = null

    /**
     * True only once [sizeBasePx] came from a home row. A provisional base from another surface never
     * spends the owner: the first home row recomputes once.
     */
    private var sizeOwnerIsHome = false
    private var sidePx = 0
    private var heightPx = 0

    /** The cap the size owner was computed with (`0` = unknown), recomputed from a real layout change. */
    private var sizeCapPx = 0

    /** The ink that set the base, reported additively by the `duo size:` line. */
    private var sizeInkWidthPx = 0
    private var sizeInkHeightPx = 0

    /** Where the cap came from: `root`, `row` or `none` (the locator's [HostChoice.capRow]). */
    private var sizeCapSource = "none"

    /** Test seam: how many real layout-driven size recomputes ran. */
    private var sizeRecomputes = 0

    /** One listener instance added to each adopted row and the status-bar root, removed on stop/stale. */
    private val layoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (right - left == oldRight - oldLeft && bottom - top == oldBottom - oldTop) {
            return@OnLayoutChangeListener
        }
        postSizeRecheck()
    }
    private val watchedViews: MutableMap<View, Boolean> = IdentityHashMap()
    private var watchedRoot: View? = null
    private var sizeRecheckQueued = false

    private val sizeRecheckRunnable = Runnable {
        sizeRecheckQueued = false
        if (started) recheckSizeFromLayout()
    }

    @Volatile
    private var painter = DuoCanvasRing(settings.designStyle == DuoPrefs.DESIGN_OLD)
    private var painterClassic = settings.designStyle == DuoPrefs.DESIGN_OLD

    @Volatile
    private var baseVisual: DuoVisual = defaultVisual()
    @Volatile
    private var visual: DuoVisual = baseVisual

    @Volatile
    private var burnInShift = 0f
    private var burnInHourOverride: Long? = null
    @Volatile
    private var tickScheduled = false
    @Volatile
    private var attachQueued = false
    @Volatile
    private var started = false

    /**
     * The one offscreen Rive sink for this runtime (design §2: one renderer per process, every host
     * draws its frame). Null while Animated is not active; every host falls back to Canvas then.
     */
    @Volatile
    private var riveSink: DuoRiveSink? = null

    /** Bumped on every sink create/release so a late frame or death from an old sink is ignored. */
    @Volatile
    private var riveGeneration = 0
    @Volatile
    private var riveStyle: String? = null
    @Volatile
    private var riveW = 0
    @Volatile
    private var riveH = 0

    /** The renderer actually drawing, reported by the status line. */
    @Volatile
    private var rendererName = "Canvas"

    /** Why Canvas is drawing when the engine asked for Rive (or the engine itself is Canvas). */
    @Volatile
    private var rendererReason = "engine_canvas"

    /** The last renderer transition logged, so the fallback line is written once per change. */
    private var loggedRenderer: String? = null

    /** Test seams: the panel callback must not run an attach pass or register a host. */
    @Volatile
    private var attachPasses = 0
    @Volatile
    private var adoptCalls = 0

    /** The last `duo attach:` state, so the truthful adoption line is written once per transition. */
    private var lastAttachSignature = ""

    /**
     * D1-A: the panel is moving or open. False means fully closed (the home host draws). One owner,
     * one volatile flag; every other row keeps drawing normally.
     */
    @Volatile
    private var panelOpen = false

    /**
     * When the last unlock event arrived, or 0. Kept non-zero only during the provider-lag grace so
     * the keyguard row stops through the transition (the provider flips late). O(1), UI-thread only.
     */
    private var keyguardUnlockAt = 0L

    private var monitor: DuoMonitorControl? = null

    private var removal: (() -> Unit)? = null
    private var clipHookRemoval: (() -> Unit)? = null
    private val ringGestures = ElementGestures(context) { handleDownloadRingTap() }
    private val indicatorGestures = ElementGestures(context)
    private var downloadTapActive = false
    private var onDownloadRingTap: (() -> Unit)? = null
    private var touchRow: DuoRow? = null
    private var touchPart: DuoPart? = null

    private val tickRunnable = Runnable {
        tickScheduled = false
        if (!started || !anyHostShown()) return@Runnable
        val stepped = painter.step(baseVisual, DuoPart.ALL, SystemClock.uptimeMillis())
        visual = stepped
        state.adopt(stepped)
        invalidateAll()
        reportHostDraws()
        if (painter.isAnimating()) scheduleTick()
    }

    private val lockRunnable = Runnable { computeLock() }

    private val attachRunnable = Runnable {
        attachQueued = false
        if (started) attachNow()
    }

    // ------------------------------------------------------------------------------- lifecycle

    @Synchronized
    override fun start() {
        if (started) return
        if (installHooks) {
            HostGateRuntime.install(classLoader)
            clipHookRemoval = clips.install(classLoader)
        } else {
            HostGateRuntime.markInstalledForTest()
            gate.markInstalledForTest()
            clips.markHookActiveForTest()
        }
        // F2 (P2d, owner-approved option 1): while a registered host's ink overflows an ancestor,
        // force that ancestor's overlapping rendering off and restore its effective value on leave.
        clips.enableOverlap()
        try {
            HostGateRuntime.activate(gate)
            // HEAD's watcher is gated on IosV3Status.active, so it is inert in Duo mode; the start
            // attach below and the DuoHook row triggers cover HOME. It is still installed so a later
            // phase can reuse the one process hook without touching iOS.
            if (installHooks) IosV3BirthWatcher.install(classLoader) { requestAttach() }
            removal = registry.register("duo-runtime")
            settings = currentSettings()
            painterClassic = settings.designStyle == DuoPrefs.DESIGN_OLD
            painter = DuoCanvasRing(painterClassic)
            started = true
        } catch (t: Throwable) {
            removal?.invoke()
            removal = null
            clipHookRemoval?.invoke()
            clipHookRemoval = null
            gate.clear()
            if (!installHooks) HostGateRuntime.resetForTest() else HostGateRuntime.deactivate(gate)
            throw t
        }
        installGestures()
        attachNow()
    }

    @Synchronized
    override fun stop() {
        if (!started && removal == null && rows.isEmpty() && monitor == null) return
        started = false
        // The sink is this runtime's; release it before the rows/hosts disappear, without logging a
        // fallback (a teardown is not a failure).
        releaseRiveSink()
        panelOpen = false
        // Only the runtime that owns the decision may clear the process marker; a non-owner stop leaves
        // a genuinely shared QS row's decision for its owner.
        if (ownsShadeQsDecision) SurfaceFacts.noteDuoShadeQsShared(false)
        monitor?.stop()
        monitor = null

        val hostsAtStop = rows.size
        val gateBefore = gate.count()
        for (row in rows) {
            row.renderer.close()
            row.container?.let {
                DuoHideHold.release(it)
                ignored.release(it)
            }
            DuoProbe.unregisterRow(row.container ?: row.row)
            clips.release(row.host)
            gate.unregister(row.host)
        }
        // Safety net: a hide observer must never survive a stop, even if its row was not in `rows`.
        runCatching { DuoHideHold.releaseAll() }
        val gateAfterUnregister = gate.count()
        rows.clear()
        adopted.clear()
        // R41 merge: a stop+start of the same instance is a clean mode restart.
        shadeQsShared = false
        ownsShadeQsDecision = false
        suppressedSurfaces.clear()
        vendorFights.clear()
        clips.clear()
        clips.uninstall()
        clipHookRemoval = null

        state.stop()
        gate.clear()
        HostGateRuntime.deactivate(gate)
        if (!installHooks) HostGateRuntime.resetForTest()
        handler.removeCallbacks(attachRunnable)
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(lockRunnable)
        handler.removeCallbacks(sizeRecheckRunnable)
        unwatchAllLayouts()
        attachQueued = false
        tickScheduled = false
        sizeRecheckQueued = false
        touchRow = null
        touchPart = null
        removal?.invoke()
        removal = null
        val gateCount = gate.count()
        val gateEmpty = gate.isEmpty()
        val registryEmpty = registry.empty
        L.i(
            "duo teardown hosts=$hostsAtStop gateBefore=$gateBefore " +
                "gateAfterUnregister=$gateAfterUnregister gate=$gateCount " +
                "gateEmpty=$gateEmpty registryEmpty=$registryEmpty"
        )
    }

    /** One coalesced main-loop attach pass; never runs tree work inside layout/draw. */
    fun requestAttach() {
        if (!started) return
        synchronized(this) {
            if (attachQueued) return
            attachQueued = true
        }
        handler.post(attachRunnable)
    }

    // ------------------------------------------------------------------------------- attach

    private fun attachNow() {
        if (!started) return
        if (!gate.available()) return
        attachPasses++
        try {
            syncRootWatcher()
            val discovered = discoverRows()
            if (discovered.isEmpty() && rows.isEmpty()) return
            captureSizeOwner(discovered)
            var pendingHomeInk = false
            for (candidate in discovered) {
                // Watch every candidate row, even a pending 0x0 one, so the existing layout listener
                // (not a new one) brings the attach back once the row measures. Idempotent per view.
                watchLayout(candidate.node.row)
                val host = candidate.node.view
                if (adopted.containsKey(host) || gate.isHost(host)) continue
                if (rows.any { it.surface == candidate.surface }) continue
                if (!hasResolvedInk(candidate.choice)) {
                    if (candidate.surface == "home") pendingHomeInk = true
                    continue
                }
                adopt(candidate)
            }
            dropStale(discovered)
            pruneCandidateWatchers(discovered)
            logAttachTransition()
            if (rows.isNotEmpty()) {
                installGestures()
                handler.removeCallbacks(lockRunnable)
                handler.post(lockRunnable)
                StageTrace.clear("duo_attach")
            } else if (pendingHomeInk) {
                // Pending is not a failure: record the retry once, then let the row layout re-run us.
                val pending = discovered.firstOrNull {
                    it.surface == "home" && !hasResolvedInk(it.choice)
                }
                StageTrace.retry("duo_attach", "ink_zero", pending?.node?.view)
            }
            ensureMonitor()
            // Animated mode: start the one offscreen renderer once the size is captured and rows are
            // adopted. It is a no-op when the engine is Canvas or the process already latched a failure.
            syncRive()
        } catch (t: Throwable) {
            onPathFailure(t.javaClass.simpleName)
            StageTrace.stop("duo_attach", "attach_throw")
            L.stack("DuoRuntime.attachNow", t)
            L.w("duo attach: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private data class Candidate(
        val choice: HostChoice,
        val surface: String
    ) {
        val node: io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryNode get() = choice.node
    }

    private data class RolePick(val choice: HostChoice?, val unverified: Boolean)

    /**
     * One locator call per enabled surface, in a fixed order. The chosen rows accumulate so a later
     * surface (QS) never re-adopts the shade row; the keyguard root is always excluded from the other
     * surfaces so an AOD/keyguard duplicate never wins a header.
     */
    private fun discoverRows(): List<Candidate> {
        val out = ArrayList<Candidate>()
        val rootsSeen = HashMap<String, Boolean>()
        val chosenRows = IdentityHashMap<View, Boolean>()
        val wantedRole = singleRoleWanted()
        var shadeChoice: HostChoice? = null
        for (surface in SURFACE_ORDER) {
            if (surface !in surfaces) continue
            val name = surfaceName(surface)
            // R41 merge: a surface detached after a vendor fight is never re-adopted by this runtime.
            if (name in suppressedSurfaces) continue
            val root = rootForSurface(surface)
            rootsSeen[name] = root != null
            if (root == null) continue
            val excludeRoots = if (surface != IosV3Surface.KEYGUARD) {
                listOfNotNull(roots.keyguard())
            } else {
                emptyList()
            }
            val excludeRows: Set<View> = chosenRows.keys
            var choice: HostChoice?
            if (wantedRole != null && (surface == IosV3Surface.SHADE || surface == IosV3Surface.QS)) {
                val wantedSurface = if (wantedRole == DuoSurfaceRoles.SHADE) {
                    IosV3Surface.SHADE
                } else {
                    IosV3Surface.QS
                }
                val pick = pickRoleChoice(root, wantedRole, excludeRows, excludeRoots)
                choice = if (pick.unverified) {
                    // Legacy fallback: roles are unproven, so keep the locator's own candidates.
                    HostLocator.locate(surface.toHostSurface(), root, excludeRows, excludeRoots)
                } else {
                    if (surface != wantedSurface) continue
                    pick.choice
                }
            } else {
                choice = HostLocator.locate(surface.toHostSurface(), root, excludeRows, excludeRoots)
            }
            // One row serves both shade surfaces: reuse the shade choice instead of a second host.
            if (surface == IosV3Surface.QS && choice == null) choice = shadeChoice
            if (choice == null) continue
            if (surface == IosV3Surface.SHADE) shadeChoice = choice
            out += Candidate(choice, name)
            chosenRows[choice.row] = true
        }
        val filtered = filterSurfaces(out)
        // R41 merge: the shade and QS names can be the same physical row. Measure that on every pass so
        // the report never borrows a shade host for a separate QS row (or the reverse).
        val shade = filtered.firstOrNull { it.surface == "shade" }
        val qs = filtered.firstOrNull { it.surface == "qs" }
        val shared = shade != null && qs != null && shade.choice.row === qs.choice.row
        shadeQsShared = shared
        // Only a runtime that owns SHADE or QS may write the process-wide marker; one that owns neither
        // (e.g. HOME+KEYGUARD) must leave a genuinely shared QS row's decision untouched.
        if (surfaces.any { it == IosV3Surface.SHADE || it == IosV3Surface.QS }) {
            SurfaceFacts.noteDuoShadeQsShared(shared)
            ownsShadeQsDecision = true
        }
        logHostStates(rootsSeen, filtered)
        return filtered
    }

    private fun rootForSurface(surface: IosV3Surface): View? = when (surface) {
        IosV3Surface.HOME -> roots.home()
        IosV3Surface.KEYGUARD -> roots.keyguard()
        IosV3Surface.SHADE, IosV3Surface.QS -> roots.shade()
    }

    /** The one-switch case (`showInShade` xor `showInQs`) picks a role; both on keeps the locator order. */
    private fun singleRoleWanted(): String? {
        val shadeOn = settings.showInShade
        val qsOn = settings.showInQs
        return when {
            shadeOn && !qsOn -> DuoSurfaceRoles.SHADE
            qsOn && !shadeOn -> DuoSurfaceRoles.QS
            else -> null
        }
    }

    private fun pickRoleChoice(
        root: View,
        wanted: String,
        excludeRows: Set<View>,
        excludeRoots: List<View>
    ): RolePick {
        val ranked = HostLocator.ranked(root, excludeRows, excludeRoots)
        val roles = ranked.map { it to DuoSurfaceRoles.of(it.row) }
        if (roles.any { it.second == null }) {
            logOnce.once("duo-surfaces-unverified") { L.i("duo surfaces partial=unverified") }
            return RolePick(null, true)
        }
        return RolePick(roles.firstOrNull { it.second == wanted }?.first, false)
    }

    /**
     * Writes one `duo host:` line per enabled surface, on a real transition only. [rootsSeen] says
     * whether each named surface had a root; [filtered] is the candidate list that will be adopted, so
     * the host named is the one the caller will use. A rootless surface or a missing row is
     * `state=pending`, never `not_found`: adoption is still coming. A measured candidate with a 0x0/1x1
     * ink is `state=pending reason=ink_zero` (the first-attach case); only a resolved node is `found`.
     * The QS line borrows the shade host and names `reason=shared` when both names are one row.
     * Per-transition, never per frame.
     */
    private fun logHostStates(rootsSeen: Map<String, Boolean>, filtered: List<Candidate>) {
        val shadeRow = filtered.firstOrNull { it.surface == "shade" }?.choice?.row
        for (name in listOf("home", "keyguard", "shade")) {
            if (surfaces.none { surfaceName(it) == name }) continue
            logHostState(name, rootsSeen[name] == true, filtered.firstOrNull { it.surface == name }, false)
        }
        if (surfaces.any { it == IosV3Surface.QS }) {
            val qs = filtered.firstOrNull { it.surface == "qs" }
            val shared = qs != null && shadeRow != null && qs.choice.row === shadeRow
            logHostState("qs", rootsSeen["qs"] == true, qs, shared)
        }
    }

    private fun logHostState(
        name: String,
        rootPresent: Boolean,
        candidate: Candidate?,
        shared: Boolean
    ) {
        val host = candidate?.node?.view
        val row = candidate?.node?.row
        val state: String
        val reason: String
        when {
            !rootPresent -> {
                state = "pending"
                reason = "root_missing"
            }
            candidate == null -> {
                state = "pending"
                reason = "no_battery_row"
            }
            shared -> {
                state = "found"
                reason = "shared"
            }
            !hasResolvedInk(candidate.choice) -> {
                state = "pending"
                reason = "ink_zero"
            }
            else -> {
                state = "found"
                reason = "none"
            }
        }
        val line = HostFacts.hostLine(name, state, host, row, reason)
        val key = "$state|$reason|${HostFacts.viewToken(host)}"
        if (hostStates[name] != key) {
            hostStates[name] = key
            hostLineBySurface[name] = line
            L.i(line)
        }
    }

    /**
     * `showInShade`/`showInQs` only select the shade-window rows; HOME and KEYGUARD are not surfaces
     * the user can switch off. Both defaults keep every candidate. With exactly one switch on, a row is
     * filtered only when its own ancestry proves the role; an unproven row keeps the conservative
     * fallback and logs once.
     */
    private fun filterSurfaces(discovered: List<Candidate>): List<Candidate> {
        val shadeCandidates = discovered.filter {
            it.surface == DuoSurfaceRoles.SHADE || it.surface == DuoSurfaceRoles.QS
        }
        if (shadeCandidates.isEmpty()) return discovered
        val shadeOn = settings.showInShade
        val qsOn = settings.showInQs
        if (shadeOn && qsOn) return discovered
        if (!shadeOn && !qsOn) {
            return discovered.filterNot {
                it.surface == DuoSurfaceRoles.SHADE || it.surface == DuoSurfaceRoles.QS
            }
        }
        val wanted = if (qsOn) DuoSurfaceRoles.QS else DuoSurfaceRoles.SHADE
        val roles = IdentityHashMap<View, String?>()
        for (candidate in shadeCandidates) {
            roles[candidate.choice.row] = DuoSurfaceRoles.of(candidate.choice.row)
        }
        if (roles.values.any { it == null }) {
            logOnce.once("duo-surfaces-unverified") { L.i("duo surfaces partial=unverified") }
            return discovered
        }
        return discovered.filter {
            (it.surface != DuoSurfaceRoles.SHADE && it.surface != DuoSurfaceRoles.QS) ||
                roles[it.choice.row] == wanted
        }
    }

    private fun surfaceName(surface: IosV3Surface): String = when (surface) {
        IosV3Surface.HOME -> "home"
        IosV3Surface.KEYGUARD -> "keyguard"
        IosV3Surface.SHADE -> "shade"
        IosV3Surface.QS -> "qs"
    }

    /** The sane status-bar root cap, or `0` when the root is degenerate/unknown. */
    private fun saneBarCap(): Int =
        (roots.bar()?.height ?: 0).takeIf { it >= HostSize.MIN_HEIGHT_PX } ?: 0

    /** The active density, or the test override; a base is cached per density. */
    private fun currentDensityDpi(): Int =
        densityOverrideForTest ?: context.resources.configuration.densityDpi

    /** Orientation, density and font scale: the config a pinned slot base belongs to. */
    private fun configKey(): String {
        configKeyOverrideForTest?.let { return it }
        val configuration = context.resources.configuration
        return configuration.orientation.toString() + "|" +
            configuration.densityDpi + "|" + (configuration.fontScale * 100).toInt()
    }

    /**
     * Pins the size owner once per stock battery instance/config. The base is the stock battery's ink
     * at its first adoption, before any hide runs. A row width is never a base, and a gated host is
     * never re-measured: that was the release-pulling loop (our own resized box fed the next base).
     *
     * A home candidate wins over a provisional non-home base. A different stock instance may replace
     * the owner only when the current home host is absent from this pass (a duplicate cannot hijack the
     * base). A candidate that is already a gated host, or the same instance under the same config,
     * refreshes only the cap; base/ink are never touched. A 0x0/1x1 ink stays pending (no base, no
     * adopt).
     *
     * A config change on the same gated instance is handled before the gate check: the instance cannot
     * be re-measured (that box is our seat), so the cached stock measurement is scaled by density once
     * on a density change and reused unchanged on an orientation/font-scale-only change. A genuinely
     * new stock instance still re-pins from its own stock ink below.
     */
    private fun captureSizeOwner(discovered: List<Candidate>) {
        val home = discovered.firstOrNull {
            it.surface == "home" && hasResolvedInk(it.choice)
        }
        if (home == null) {
            if (sizeBasePx > 0) return
            val provisional = discovered.firstOrNull { hasResolvedInk(it.choice) } ?: return
            pinBase(provisional, homeOwner = false)
            return
        }
        val view = home.node.view
        val key = configKey()
        val configChanged = sizeCapturedConfigKey.isNotEmpty() && key != sizeCapturedConfigKey
        val sameInstance = view === sizeOwnerHost
        if (sameInstance && configChanged) {
            reapplyConfigChange(home)
            return
        }
        if (gate.isHost(view) || sameInstance) {
            refreshCapOnly(home)
            return
        }
        if (sizeBasePx > 0 && sizeOwnerIsHome && !sameInstance) {
            // A second stock instance may take over only when the current home host is gone.
            val currentHome = homeRow?.host
            val currentPresent = currentHome != null &&
                discovered.any { it.node.view === currentHome }
            if (currentPresent) {
                refreshCapOnly(home)
                return
            }
        }
        pinBase(home, homeOwner = true)
    }

    /** A measured ink; `0`/`1` on either axis is still pending, never a ghost base. */
    private fun hasResolvedInk(choice: HostChoice): Boolean =
        choice.ink.widthPx > 1 && choice.ink.heightPx > 1

    /** A sane cap and where it came from. Below [HostSize.MIN_HEIGHT_PX] a cap is never trusted. */
    private data class SaneCap(val px: Int, val source: String)

    /**
     * The cap a home candidate is pinned with. A sub-floor choice cap (a transient 15/16 px root)
     * defers to the candidate row, then to the status-bar root; it never reaches [HostSize].
     */
    private fun saneHomeCap(choice: HostChoice): SaneCap {
        if (choice.capPx >= HostSize.MIN_HEIGHT_PX) {
            return SaneCap(choice.capPx, capSourceOf(choice))
        }
        if (choice.rowHeightPx >= HostSize.MIN_HEIGHT_PX) {
            return SaneCap(choice.rowHeightPx, "row")
        }
        val root = saneBarCap()
        return SaneCap(root, if (root > 0) "root" else "none")
    }

    private fun pinBase(candidate: Candidate, homeOwner: Boolean) {
        val previous = sidePx
        sizeBasePx = candidate.choice.ink.widthPx
        if (homeOwner) {
            val cap = saneHomeCap(candidate.choice)
            sizeCapPx = cap.px
            sizeCapSource = cap.source
        } else {
            sizeCapPx = saneBarCap()
            sizeCapSource = if (sizeCapPx > 0) "root" else "none"
        }
        sizeInkWidthPx = candidate.choice.ink.widthPx
        sizeInkHeightPx = candidate.choice.ink.heightPx
        sizeOwnerHost = candidate.node.view
        sizeCapturedConfigKey = configKey()
        sizeCapturedDensityDpi = currentDensityDpi()
        sizeOwnerIsHome = homeOwner
        recomputeSize()
        if (sidePx != previous) resizeAdoptedRows()
    }

    /**
     * The same gated instance under a changed config. The stock view can no longer be measured (the
     * module owns its box), so a density change scales the cached base/ink once; orientation or font
     * scale alone keeps the base and lets the refreshed cap handle the row.
     */
    private fun reapplyConfigChange(candidate: Candidate) {
        val previous = sidePx
        val newKey = configKey()
        val newDensity = currentDensityDpi()
        val oldDensity = sizeCapturedDensityDpi
        if (sizeBasePx > 0 && newDensity > 0 && oldDensity > 0 && newDensity != oldDensity) {
            sizeBasePx = scaleByDensity(sizeBasePx, newDensity, oldDensity)
            sizeInkWidthPx = scaleByDensity(sizeInkWidthPx, newDensity, oldDensity)
            sizeInkHeightPx = scaleByDensity(sizeInkHeightPx, newDensity, oldDensity)
        }
        val cap = saneHomeCap(candidate.choice)
        sizeCapPx = cap.px
        sizeCapSource = cap.source
        sizeCapturedConfigKey = newKey
        sizeCapturedDensityDpi = newDensity
        if (sizeBasePx > 0) {
            recomputeSize()
            if (sidePx != previous) resizeAdoptedRows()
        }
    }

    /** Scale a cached px measurement by a density ratio, rounded and never below 1 px. */
    private fun scaleByDensity(value: Int, newDensity: Int, oldDensity: Int): Int {
        if (value <= 0 || newDensity <= 0 || oldDensity <= 0) return value.coerceAtLeast(0)
        return Math.round(value.toDouble() * newDensity / oldDensity).toInt().coerceAtLeast(1)
    }

    /** Refreshes only the cap of the already-pinned owner; never the base/ink/owner facts. */
    private fun refreshCapOnly(candidate: Candidate) {
        if (candidate.choice.capPx >= HostSize.MIN_HEIGHT_PX) {
            sizeCapPx = candidate.choice.capPx
            sizeCapSource = capSourceOf(candidate.choice)
        }
        if (sizeBasePx <= 0) return
        val previous = sidePx
        recomputeSize()
        if (sidePx != previous) resizeAdoptedRows()
    }

    private fun capSourceOf(choice: HostChoice): String = when {
        choice.capPx <= 0 -> "none"
        choice.capRow === choice.row -> "row"
        else -> "root"
    }

    /** Applies a size that arrived after hosts were adopted; one requestLayout per host. */
    private fun resizeAdoptedRows() {
        for (row in rows) {
            gate.update(row.host, sidePx, heightPx, "duo-${row.surface}")
            clips.update(row.host, sidePx.coerceAtLeast(1), heightPx.coerceAtLeast(1))
            row.host.requestLayout()
        }
        handler.removeCallbacks(lockRunnable)
        handler.post(lockRunnable)
    }

    private fun recomputeSize() {
        if (sizeBasePx <= 0) return
        sidePx = HostSize.sidePx(sizeBasePx, settings.sizePercent, settings.designStyle, sizeCapPx)
        heightPx = HostSize.heightPx(sidePx)
        if (sidePx <= 0) return
        val owner = if (sizeOwnerIsHome) "home" else "provisional"
        val line = HostFacts.sizeLine(
            sidePx,
            heightPx,
            sizeBasePx,
            sizeCapPx,
            sizeInkWidthPx,
            sizeInkHeightPx,
            sizeCapSource,
            owner
        )
        if (line != lastSizeLine) {
            lastSizeLine = line
            L.i(line)
        }
        StageTrace.clear("duo_size")
    }

    /**
     * One coalesced recompute from a real row/root layout change. It re-locates HOME only to refresh
     * the cap, then recomputes from the cached base: it never re-bases from the gated host (the old
     * release-pulling loop). It still retries adoption while the home host is missing.
     */
    private fun recheckSizeFromLayout() {
        if (!started) return
        val root = roots.home() ?: roots.bar()
        val home = root?.let { runCatching { HostLocator.locate(HostSurface.HOME, it) }.getOrNull() }
        // A sub-floor cap (a transient 15/16 px root) is not a measurement; keep the proven cap.
        if (home != null && home.capPx >= HostSize.MIN_HEIGHT_PX) {
            sizeCapPx = home.capPx
            sizeCapSource = capSourceOf(home)
        }
        if (sizeBasePx > 0) {
            val previous = sidePx
            recomputeSize()
            sizeRecomputes++
            if (sidePx != previous) resizeAdoptedRows()
        }
        if (homeRow == null) requestAttach()
    }

    private fun postSizeRecheck() {
        if (!started || sizeRecheckQueued) return
        sizeRecheckQueued = true
        handler.post(sizeRecheckRunnable)
    }

    private fun watchLayout(view: View) {
        if (watchedViews.put(view, true) != null) return
        view.addOnLayoutChangeListener(layoutListener)
    }

    private fun unwatchLayout(view: View) {
        if (watchedViews.remove(view) == null) return
        view.removeOnLayoutChangeListener(layoutListener)
    }

    /** Watches the status-bar root (the cap row) once; a replaced root swaps the listener. */
    private fun syncRootWatcher() {
        val root = roots.bar() ?: roots.home()
        if (root === watchedRoot) return
        watchedRoot?.let { unwatchLayout(it) }
        watchedRoot = root
        if (root != null) watchLayout(root)
    }

    private fun unwatchAllLayouts() {
        for (view in ArrayList(watchedViews.keys)) unwatchLayout(view)
        watchedRoot = null
    }

    /**
     * Drops candidate-row listeners that are neither adopted nor in the latest discovery. Bounded by
     * the number of watched views (adopted rows are released by [releaseRow]); the root watcher stays.
     */
    private fun pruneCandidateWatchers(discovered: List<Candidate>) {
        val liveCandidateRows = IdentityHashMap<View, Boolean>()
        for (candidate in discovered) liveCandidateRows[candidate.node.row] = true
        for (view in ArrayList(watchedViews.keys)) {
            if (view === watchedRoot) continue
            if (rows.any { it.row === view }) continue
            if (liveCandidateRows.containsKey(view)) continue
            unwatchLayout(view)
        }
    }

    /** One truthful adoption line per real transition, never per frame. */
    private fun logAttachTransition() {
        val names = rows.map { it.surface }.distinct().sorted()
        val signature = rows.size.toString() + "|" + names.joinToString(",")
        if (signature == lastAttachSignature) return
        lastAttachSignature = signature
        val surfaces = if (names.isEmpty()) "none" else names.joinToString(",")
        L.i("duo attach: pass=$attachPasses rows=${rows.size} surfaces=$surfaces")
    }

    private fun adopt(candidate: Candidate) {
        val node = candidate.node
        val host = node.view
        if (sidePx <= 0) {
            StageTrace.stop("duo_size", "no_side", host)
            return
        }
        val container = IosV3IgnoredSlots.findRowContainer(node.row)
        val renderer = DuoHostRenderer(
            initialRing = painter,
            state = state,
            initialTint = BarTint.fgColor(context, host),
            skipWhilePanelOpen = candidate.surface == "home",
            skipWhileKeyguardHidden = candidate.surface == "keyguard"
        )
        // The gate draws this: the offscreen frame when Animated has one, the Canvas painter otherwise.
        val hostRenderer = DuoRiveRing(renderer) { riveSink }
        val row = DuoRow(host, node.row, container, candidate.surface, renderer, hostRenderer)
        // R36b-F1: only the home window is short enough to clip the ring's bottom; the keyguard,
        // shade and QS roots are full-screen, so their historical seat must stay byte-identical.
        val placement = duoPlacement(clampToWindow = candidate.surface == "home")
        if (!gate.register(host, hostRenderer, sidePx, heightPx, "duo-${candidate.surface}", placement)) {
            StageTrace.stop("duo_host_gate", "register_refused", host)
            renderer.close()
            return
        }
        StageTrace.clear("duo_size")
        StageTrace.clear("duo_host_gate")
        adoptCalls++
        row.tint = renderer.tint
        rows += row
        adopted[host] = row
        watchLayout(node.row)
        applyHiding(row)
        clips.acquire(host, sidePx.coerceAtLeast(1), heightPx.coerceAtLeast(1)) { row.inkTranslation() }
        DuoProbe.clip(candidate.surface, host)
        DuoProbe.registerRow(candidate.surface, container ?: node.row, host)
        applyRowGeometry(row)
        refreshKeyguardHidden()
        host.invalidate()
        reportHostDraws()
        ensureMonitor()
        // A row adopted after the sink started must not wait for the next platform change to get a
        // frame: feed its tint immediately.
        riveSink?.onState(baseVisual, currentTints())
    }

    private fun dropStale(discovered: List<Candidate>) {
        val live = IdentityHashMap<View, Boolean>()
        for (candidate in discovered) live[candidate.node.view] = true
        val stale = rows.filter { !live.containsKey(it.host) }
        for (row in stale) releaseRow(row)
        if (rows.none { it === homeRow }) {
            touchRow = null
            touchPart = null
        }
    }

    /** Drops one adopted row/host exactly like [dropStale]; the stock views stay in the tree. */
    private fun releaseRow(row: DuoRow) {
        unwatchLayout(row.row)
        row.renderer.close()
        row.container?.let {
            DuoHideHold.release(it)
            ignored.release(it)
        }
        DuoProbe.unregisterRow(row.container ?: row.row)
        clips.release(row.host)
        gate.unregister(row.host)
        rows.remove(row)
        adopted.remove(row.host)
        if (row === touchRow) {
            touchRow = null
            touchPart = null
        }
    }

    private fun duoPlacement(clampToWindow: Boolean = true): HostPlacement =
        HostPlacement { host, _, top, right, bottom, width, height ->
            // R-SEAT: the row end is the anchor (the stock battery edge is only the fallback), nudged
            // by offsetX. [DuoSeat] is the single source of this box; the gate's registered
            // width/height are kept for the bar-height cap.
            val parentWidth = (host.parent as? View)?.width?.takeIf { it > 0 } ?: right
            val rowHeight = (bottom - top).takeIf { it > 0 } ?: height
            val seat = DuoSeat.hostBox(parentWidth, rowHeight, sizeBasePx, seatSettings(), density)
            val end = seat.right
            val centredTop = top + (rowHeight - height) / 2
            // R36b-F1: the row is centred on the vendor battery, not on the window. Keep the host's
            // bottom inside its topmost root when the row sits low in a short (home 141 px) window; a
            // failure to walk the tree silently keeps the old top, and a full-screen root never clamps.
            val clampedTop = if (clampToWindow) {
                runCatching { clampTopToRoot(host, centredTop, height) }.getOrDefault(centredTop)
            } else {
                centredTop
            }
            intArrayOf(end - width, clampedTop, end, clampedTop + height)
        }

    /** The [DuoSeat.clampTop] input, or [centredTop] when the root/parent offset is unknown. */
    private fun clampTopToRoot(host: View, centredTop: Int, height: Int): Int {
        val parent = host.parent as? View ?: return centredTop
        var root = parent
        var guard = 0
        while (true) {
            val next = root.parent as? View ?: break
            if (guard++ >= MAX_ROOT_WALK) return centredTop
            root = next
        }
        val parentY = yInRoot(root, parent) ?: return centredTop
        return DuoSeat.clampTop(centredTop, root.height, parentY, height)
    }

    /**
     * The y of [view] inside [root], by summing each child's `top` (minus the parent's scroll) up to
     * the root. Reads only already-laid-out values, so it works in the same frame as the host layout
     * and needs no window attach (unlike `getLocationInWindow`).
     */
    private fun yInRoot(root: View, view: View): Int? {
        var y = 0
        var current: View = view
        var guard = 0
        while (current !== root) {
            if (guard++ > MAX_ROOT_WALK) return null
            val parent = current.parent as? View ?: return null
            y += current.top - parent.scrollY
            current = parent
        }
        return y
    }

    private fun seatSettings(): DuoSeat.Settings = DuoSeat.Settings(
        sizePercent = settings.sizePercent,
        designStyle = settings.designStyle,
        offsetX = settings.offsetX,
        splitIndicators = settings.splitIndicators,
        indicatorsOffsetX = settings.indicatorsOffsetX,
        lockRing = settings.lockRing,
        burnInEnabled = settings.burnInEnabled
    )

    private fun ensureMonitor() {
        if (!startMonitor || monitor != null) return
        val home = homeRow ?: return
        val created = monitorFactory(context, this)
        monitor = created
        runCatching { created.start(featuresProvider()) }
            .onFailure { L.w("duo monitor: ${it.javaClass.simpleName}: ${it.message}") }
    }

    // ------------------------------------------------------------------------------- settings

    /** Applies a settings snapshot once: size, gestures, hiding, lock seat. No new host is created. */
    internal fun onSettingsChanged(next: ModuleSettings) {
        val previous = settings
        settings = next
        val classic = next.designStyle == DuoPrefs.DESIGN_OLD
        if (classic != painterClassic) {
            painterClassic = classic
            painter = DuoCanvasRing(classic)
            for (row in rows) row.renderer.setRing(painter)
        }
        if (sizeBasePx > 0) {
            recomputeSize()
            for (row in rows) {
                gate.update(row.host, sidePx, heightPx, "duo-${row.surface}")
                clips.update(row.host, sidePx.coerceAtLeast(1), heightPx.coerceAtLeast(1))
                row.host.requestLayout()
            }
        }
        installGestures()
        if (previous.hiddenStockIcons != next.hiddenStockIcons ||
            previous.hideOtherIcons != next.hideOtherIcons
        ) {
            for (row in rows) {
                row.container?.let { ignored.release(it) }
                applyHiding(row)
            }
        }
        handler.removeCallbacks(lockRunnable)
        handler.post(lockRunnable)
        for (row in rows) applyRowGeometry(row)
        refreshKeyguardHidden()
        invalidateAll()
        runCatching { monitor?.apply(featuresProvider()) }
        // Engine/split/size/design changed: start, keep, or release the offscreen renderer as needed.
        syncRive()
    }

    /**
     * D1-A: the panel moved. Only the home host draws nothing while the panel is not fully closed;
     * other rows keep drawing and the vendor keeps their alpha. The compare-and-set is O(1) and
     * repeated callbacks never invalidate.
     */
    fun onPanelOpen(open: Boolean) {
        if (panelOpen == open) return
        panelOpen = open
        DuoProbe.panelHome(open)
        for (row in rows) {
            if (!row.skipWhilePanelOpen) continue
            row.renderer.panelOpen = open
            row.host.invalidate()
        }
        refreshKeyguardHidden()
        // The home host stops drawing while the panel moves (D1-A), so its tint leaves the scene.
        riveSink?.onState(baseVisual, currentTints())
        if (!open) reportHostDraws()
    }

    /**
     * R36b-F6: stops the keyguard host painting while the keyguard is not showing. The draw counter
     * proved the invisible keyguard host was still repainted (`p151 keyguard draw=735`, ~14.6 fps), a
     * C8-style idle cost. The provider is evaluated only on a real transition (adopt/settings/render/
     * panel/unlock), never per frame and never in [DuoHostRenderer.draw]. `null` means unknown and
     * draws, so an unreadable lock state can never blank the ring.
     */
    private fun refreshKeyguardHidden() {
        val providerHidden = keyguardShowingProvider() == false
        // The provider confirms the unlock: the grace is over and the row stays hidden through the
        // provider's own answer (no timer needed).
        if (providerHidden) keyguardUnlockAt = 0L
        // While the provider still says "locked" right after an unlock, stop the row for the grace so
        // it cannot paint through the going-away transition. Fail-open after the grace: if the provider
        // never flips, the row draws again (the unknown/unreadable path must never blank the ring).
        val hidden = providerHidden ||
            (keyguardUnlockAt != 0L && clock() - keyguardUnlockAt < KEYGUARD_UNLOCK_GRACE_MS)
        for (row in rows) {
            if (row.surface == "keyguard") row.renderer.keyguardHidden = hidden
        }
    }

    // ------------------------------------------------------------------------------- rive

    /**
     * Reconciles the offscreen Rive sink with the current engine, split mode, size and design style.
     * Called after attach (size captured, rows adopted), on every settings change and on stop. It never
     * throws: a failed creation latches [DuoRiveState] and leaves every host on the Canvas painter.
     */
    private fun syncRive() {
        if (!started) return
        val wantRive = runCatching { featuresProvider().renderer == DuoRenderer.RIVE }
            .getOrDefault(false) && !settings.splitIndicators
        if (!wantRive) {
            if (riveSink != null) releaseRiveSink()
            noteRenderer("Canvas", if (settings.splitIndicators) "split_indicators" else "engine_canvas")
            return
        }
        if (DuoRiveState.failedThisProcess.get()) {
            if (riveSink != null) releaseRiveSink()
            noteRenderer("Canvas", DuoRiveState.reason.ifEmpty { "failed" })
            return
        }
        // The DuoSeat size is the one size owner; wait for attach to capture it rather than guessing.
        if (sidePx <= 0 || heightPx <= 0) return
        val style = settings.designStyle
        if (riveSink != null && riveStyle == style && riveW == sidePx && riveH == heightPx) {
            noteRenderer("Rive", "offscreen")
            return
        }
        releaseRiveSink()
        val generation = riveGeneration
        val sink = try {
            riveFactory(
                context,
                style,
                sidePx,
                heightPx,
                { tint, bmp -> publishRiveFrame(generation, tint, bmp) },
                { reason -> onRiveDead(generation, reason) }
            )
        } catch (t: Throwable) {
            latchRiveFailure(reasonToken(t))
            return
        }
        riveSink = sink
        riveStyle = style
        riveW = sidePx
        riveH = heightPx
        val reason = try {
            sink.init()
        } catch (t: Throwable) {
            reasonToken(t)
        }
        if (reason != null) {
            latchRiveFailure(reason)
            return
        }
        noteRenderer("Rive", "offscreen")
        // Feed the current state so the first host draw has a frame to show (a copy of the Canvas view
        // of the same visual, not a blank).
        sink.onState(baseVisual, currentTints())
        invalidateAll()
    }

    /** Drops the sink; its callbacks become stale by generation. Never throws. */
    private fun releaseRiveSink() {
        riveGeneration++
        val sink = riveSink
        riveSink = null
        riveStyle = null
        riveW = 0
        riveH = 0
        if (sink != null) {
            try {
                sink.release()
            } catch (t: Throwable) {
                L.w("duo rive release: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** A frame from the sink: repaint every host, but only if it belongs to the live sink generation. */
    private fun publishRiveFrame(generation: Int, tint: Int, bmp: Bitmap) {
        if (generation != riveGeneration) return
        handler.post {
            if (generation == riveGeneration && riveSink != null) invalidateAll()
        }
    }

    /** The sink died (no frame in time or a render exception): fall back to Canvas for the process. */
    private fun onRiveDead(generation: Int, reason: String) {
        if (generation != riveGeneration) return
        handler.post {
            if (generation != riveGeneration) return@post
            DuoRiveState.fail(reason)
            releaseRiveSink()
            noteRenderer("Canvas", reason)
            invalidateAll()
        }
    }

    private fun latchRiveFailure(reason: String) {
        DuoRiveState.fail(reason)
        releaseRiveSink()
        noteRenderer("Canvas", reason)
        invalidateAll()
    }

    /** Distinct non-zero row tints, else white: the tints the one offscreen scene must render for. */
    private fun currentTints(): Set<Int> {
        val out = LinkedHashSet<Int>()
        for (row in rows) {
            // D1-A: the home host is not drawing while the panel is not fully closed.
            if (row.skipWhilePanelOpen && panelOpen) continue
            val tint = row.renderer.tint
            if (tint != 0) out += tint
        }
        if (out.isEmpty()) out += BarTint.WHITE
        return out
    }

    /** Records the real renderer and writes the one-line transition once per change. */
    private fun noteRenderer(name: String, reason: String) {
        rendererName = name
        rendererReason = reason
        val key = "$name:$reason"
        if (loggedRenderer == key) return
        loggedRenderer = key
        if (name == "Rive") {
            L.i("duo renderer=rive reason=$reason")
        } else {
            L.i("duo renderer=canvas reason=$reason")
        }
    }

    private fun reasonToken(t: Throwable): String {
        val flat = (t.javaClass.simpleName + "_" + t.message.orEmpty())
            .replace(Regex("\\s+"), "_")
            .trim('_')
        return if (flat.isEmpty()) "init" else flat.take(39)
    }

    // ------------------------------------------------------------------------------- state/render

    override fun render(v: DuoVisual, fgFor: ((DuoElement) -> Int)?) {
        if (DuoProbe.enabled) {
            DuoProbe.visual(
                v.percentText.toIntOrNull() ?: 0,
                v.trimLeftEnd,
                v.trimRightEnd,
                v.leftArc,
                v.rightArc,
                rows.size
            )
        }
        baseVisual = v
        for (row in rows) {
            val tint = fgFor?.invoke(row.element) ?: BarTint.fgColor(context, row.host)
            updateTint(row, tint)
        }
        // Animated: forward the TARGET visual (not the stepped one) with the row tints just resolved.
        riveSink?.onState(v, currentTints())
        val stepped = painter.step(v, DuoPart.ALL, SystemClock.uptimeMillis())
        visual = stepped
        // One state instance, one visual, every row: the row renderers get this exact frame.
        state.adopt(stepped)
        refreshKeyguardHidden()
        invalidateAll()
        reportHostDraws()
        if (painter.isAnimating()) scheduleTick()
    }

    private fun updateTint(row: DuoRow, tint: Int) {
        if (row.tint == tint) return
        row.tint = tint
        row.renderer.onTint(tint)
        row.host.invalidate()
    }

    private fun scheduleTick() {
        if (tickScheduled) return
        // Screen off or a hidden row: stop the animation tick and let the next real state render
        // restart it. This is not a poll; a stopped tick stays stopped until that render.
        if (!anyHostShown()) return
        tickScheduled = true
        handler.postDelayed(tickRunnable, 16L)
    }

    /** True when at least one adopted host is visible; a hidden/off-screen row never keeps ticking. */
    private fun anyHostShown(): Boolean =
        rows.any { runCatching { it.host.isShown }.getOrDefault(false) }

    private fun invalidateAll() {
        for (row in rows) row.host.invalidate()
    }

    /**
     * P2e: reports what the gate actually drew, on a real state change (never per frame). Probe off is
     * one volatile read; the line itself is rate-limited to one per row per process/pull and cites
     * [HostGateRegistry.drawCalls]/[HostGateRegistry.lastDrawSize], never the stock battery's visibility.
     */
    private fun reportHostDraws() {
        if (!DuoProbe.enabled) return
        for (row in rows) {
            val host = row.host
            DuoProbe.batteryHost(row.surface, host, gate.drawCalls(host), gate.lastDrawSize(host))
        }
    }

    // Hot path: settingsProvider is a cached-field read in production, not a binder call.
    override fun eventEnabled(type: LiveEventType): Boolean {
        val bit = when (type) {
            LiveEventType.ALARM -> DuoPrefs.EVENT_ALARM
            LiveEventType.FLASHLIGHT -> DuoPrefs.EVENT_FLASHLIGHT
            LiveEventType.SCREENSHOT -> DuoPrefs.EVENT_SCREENSHOT
            LiveEventType.MIC -> DuoPrefs.EVENT_MIC
            LiveEventType.LOCATION -> DuoPrefs.EVENT_LOCATION
            LiveEventType.VOLUME -> DuoPrefs.EVENT_VOLUME
            LiveEventType.UNLOCK -> DuoPrefs.EVENT_UNLOCK
            LiveEventType.CALL -> DuoPrefs.EVENT_CALL
        }
        return DuoPrefs.eventEnabled(currentSettings().eventMask, bit)
    }

    override fun setElementsVisible(visible: Boolean) {
        // The vendor owns visibility: the host is the stock battery, not an injected view.
    }

    override fun refreshBurnIn() {
        burnInShift = burnInShiftPx(
            currentSettings().burnInEnabled,
            burnInHourOverride ?: (System.currentTimeMillis() / BURN_IN_HOUR_MS)
        )
        for (row in rows) applyRowGeometry(row)
        invalidateAll()
    }

    override fun shakeAll() {
        // No Rive in P2; vendor animation is not ours.
    }

    override fun setDownloadTap(active: Boolean, onTap: () -> Unit) {
        onDownloadRingTap = onTap
        if (downloadTapActive == active) return
        downloadTapActive = active
        installGestures()
    }

    override fun revealAll(ms: Int) {
        // No Rive in P2.
    }

    override fun resetThrash() {
        // The host path has no stock-hold backoff.
    }

    override fun reapplyHiding() {
        DuoProbe.noteEntry("duo", "reapplyHiding")
        for (row in rows) {
            row.container?.let { DuoHideHold.release(it) }
            applyHiding(row)
        }
    }

    // ------------------------------------------------------------------------------- live events

    fun onBarAppearanceChanged() {
        monitor?.onBarAppearanceChanged()
    }

    fun onFlashlightChanged(enabled: Boolean) {
        monitor?.onFlashlightChanged(enabled)
    }

    fun onUnlock() {
        // Start the grace before the monitor and the re-read: the monitor's internal render re-reads
        // the provider, which still reports "locked" during the going-away transition, so this is
        // what stops the keyguard row through it.
        keyguardUnlockAt = clock().coerceAtLeast(1L)
        monitor?.onUnlock()
        refreshKeyguardHidden()
    }

    fun onScreenshot(source: String = "TakeScreenshotExecutorImpl") {
        monitor?.onScreenshot(source)
    }

    override val duo: DuoElement? get() = homeRow?.element

    override fun tintProbeFor(element: DuoElement): View? {
        for (row in rows) if (row.element === element) return row.host
        return null
    }

    // ------------------------------------------------------------------------------- getters

    private fun currentSettings(): ModuleSettings =
        runCatching { settingsProvider() }.getOrNull() ?: settings

    override val burnInEnabled: Boolean get() = currentSettings().burnInEnabled
    override val downloadProgressEnabled: Boolean get() = currentSettings().downloadProgressEnabled
    override val arrivalEnabled: Boolean
        get() = currentSettings().animationsEnabled && currentSettings().arrivalEnabled
    override val revealMs: Int get() = currentSettings().revealMs
    override val departureEnabled: Boolean
        get() = currentSettings().animationsEnabled && currentSettings().departureEnabled
    override val middleSlot: String get() = currentSettings().middleSlot
    override val animationsEnabled: Boolean get() = currentSettings().animationsEnabled
    override val iconColor: String get() = currentSettings().iconColor
    override val simChoice: String get() = currentSettings().simChoice
    override val showChargingBolt: Boolean get() = currentSettings().showChargingBolt
    override val showPercent: Boolean get() = currentSettings().showPercent
    override val percentHeight: Int get() = currentSettings().percentHeight
    override val showAirplane: Boolean get() = currentSettings().showAirplane
    override val showDnd: Boolean get() = currentSettings().showDnd
    override val showWifiGlyph: Boolean get() = currentSettings().showWifiGlyph
    override val showCellDots: Boolean get() = currentSettings().showCellDots
    override val wifiDots: Boolean get() = currentSettings().wifiDots
    override val dndMode: String get() = currentSettings().dndMode
    override val chargingEnabled: Boolean
        get() = currentSettings().animationsEnabled && currentSettings().chargingEnabled

    // ------------------------------------------------------------------------------- touch

    /** Feeds a bar-root touch to the adopted row under it. Returns true when the gesture consumed it. */
    fun handleTouch(event: MotionEvent, barRoot: View?): Boolean {
        DuoProbe.noteEntry("duo", "handleTouch")
        if (rows.isEmpty()) return false
        val down = event.actionMasked == MotionEvent.ACTION_DOWN
        val row: DuoRow
        val part: DuoPart
        if (down) {
            val hit = rowAt(event, barRoot) ?: return false
            row = hit.first
            part = hit.second
            touchRow = row
            touchPart = part
        } else {
            row = touchRow ?: return false
            part = touchPart ?: return false
        }
        val gestures = if (part == DuoPart.INDICATORS) indicatorGestures else ringGestures
        val consumed = gestures.handle(event, listOf(row.host))
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            touchRow = null
            touchPart = null
        }
        return consumed
    }

    private fun rowAt(event: MotionEvent, barRoot: View?): Pair<DuoRow, DuoPart>? {
        for (row in rows) {
            val point = localPoint(event, row.host, barRoot)
            // The host is drawn at the lock seat plus the home burn-in shift; the hit test must
            // subtract the same shift or a tap on the drawn ring lands a pixel off.
            val burn = if (row === homeRow) burnInShift else 0f
            val x = point[0] - row.lockDx - burn
            val y = point[1] - row.lockDy
            if (x < 0f || x > row.host.width || y < 0f || y > row.host.height) continue
            val split = settings.splitIndicators
            val shift = if (split) DuoSeat.partShift(DuoPart.INDICATORS, seatSettings(), density) else 0f
            val part = DuoHitRegion.hit(x, y, row.host.width, row.host.height, split, shift)
                ?: continue
            return row to part
        }
        return null
    }

    private fun localPoint(event: MotionEvent, host: View, barRoot: View?): FloatArray {
        val location = IntArray(2)
        runCatching { host.getLocationOnScreen(location) }
        var x = event.rawX - location[0]
        var y = event.rawY - location[1]
        if (location[0] == 0 && location[1] == 0 && barRoot != null && barRoot !== host) {
            val barLocation = IntArray(2)
            runCatching { barRoot.getLocationOnScreen(barLocation) }
            val offset = IntArray(2)
            runCatching { host.getLocationInWindow(offset) }
            val barOffset = IntArray(2)
            runCatching { barRoot.getLocationInWindow(barOffset) }
            x = event.rawX - barLocation[0] - (offset[0] - barOffset[0])
            y = event.rawY - barLocation[1] - (offset[1] - barOffset[1])
        }
        return floatArrayOf(x, y)
    }

    private fun handleDownloadRingTap(): Boolean {
        if (!downloadTapActive) return false
        onDownloadRingTap?.invoke() ?: return false
        return true
    }

    private fun installGestures() {
        for (row in rows) {
            ringGestures.install(
                row.host,
                settings.tapAction,
                settings.doubleTapAction,
                settings.longPressAction,
                downloadTapActive
            )
            indicatorGestures.install(
                row.host,
                settings.indicatorsTapAction,
                settings.indicatorsDoubleTapAction,
                settings.indicatorsLongPressAction
            )
        }
    }

    // ------------------------------------------------------------------------------- hiding/clip

    /**
     * R-HIDE: hides Wi-Fi and cell plus the user's `slot:` keys through the row container's own ignore
     * list. The stock battery is the host and is never hidden; airplane is refused. `id:`/`class:`
     * keys have no generic container route and are logged once.
     */
    private fun applyHiding(row: DuoRow) {
        val container = row.container ?: run {
            row.hideSlots = emptyList()
            row.hideResult = null
            return
        }
        val wanted = LinkedHashSet<String>()
        wanted += "wifi"
        wanted += "mobile"
        val parsed = DuoHideSlots.parse(settings.hiddenStockIcons)
        if (parsed.unsupported) {
            logOnce.once("duo-hide-unsupported") {
                L.i("duo hide: id:/class: keys are unsupported by the icon container; skipped")
            }
        }
        wanted += parsed.slots
        if (settings.hideOtherIcons) wanted += DuoHideSlots.scan(container)
        // The container can belong to the host or an ancestor, so its subtree may include the host's
        // own battery slot. Never hide the host: drop every slot read from the host/ancestors (and
        // the battery names) before applying the ignore list.
        wanted.removeAll(hostAncestorSlots(row))
        wanted.remove("airplane")
        row.hideSlots = wanted.toList()
        // R37 B2: capture the width before the ignore list is applied, then prove after the next layout
        // that no requested stock leaf is still visible. The probe is read-only and bounded; it only
        // writes a line when a leak remains.
        val widthBefore = container.width
        row.hideResult = ignored.apply(container, row.hideSlots)
        // R41-C U8: keep the leaves this row hid hidden when the vendor flips one back. The owner holds
        // one weak listener per owned leaf and bounds a fight; the lambdas capture the container only
        // weakly so a dead row is never retained by the hold.
        val surface = row.surface
        val slots = row.hideSlots
        val containerRef = java.lang.ref.WeakReference(container)
        DuoHideHold.install(
            surface = surface,
            container = container,
            slots = slots,
            reapply = { containerRef.get()?.let { ignored.apply(it, slots) } },
            onVendorFight = {
                containerRef.get()?.let { live -> onHideVendorFight(surface, live) }
            }
        )
        scheduleHideProof(row, container, widthBefore)
    }

    /**
     * R41 merge: the vendor fought past the reassert budget. Restore the stock row whole, record the
     * guard's count (captured before the hold is released), detach the fought surface's element, and
     * suppress that surface for the rest of this runtime's life.
     *
     * The stock battery is never removed; [ignored.release] restores the row's own ignore list. A
     * shared shade/QS row detaches both names because it is one physical row; other surfaces are
     * untouched.
     */
    internal fun onHideVendorFight(surface: String, container: ViewGroup) {
        val reasserts = DuoHideHold.reassertsFor(container)
        val row = rows.firstOrNull { it.surface == surface }
        val slots = row?.hideSlots ?: vendorFights[surface]?.slots ?: emptyList()
        // Restore the stock row whole before any bookkeeping.
        ignored.release(container)
        val line = "duo hide proof: surface=$surface slots=${slots.joinToString(",")} " +
            "state=vendor_fight reasserts=$reasserts detached=true"
        recordHideProof(surface, line)
        logOnce.once("hideproof|$surface|vendor_fight") { L.i(line) }

        val shared = (surface == "shade" || surface == "qs") && shadeQsShared
        val targets = if (shared) setOf("shade", "qs") else setOf(surface)
        for (target in targets) {
            vendorFights[target] = FightFact(reasserts, slots)
            suppressedSurfaces += target
        }
        for (fought in rows.filter { it.surface in targets }) releaseRow(fought)
        if (rows.none { it === touchRow }) {
            touchRow = null
            touchPart = null
        }
    }

    /**
     * R37 B2: one coalesced post-layout hide proof per surface. A second apply removes the previous
     * post first, so the pending work is bounded and the probe never runs per frame.
     */
    private fun scheduleHideProof(row: DuoRow, container: ViewGroup, widthBefore: Int) {
        val surface = row.surface
        hideProofPending.remove(surface)?.let { old ->
            runCatching { container.removeCallbacks(old) }
        }
        val slots = row.hideSlots
        val probeRoot = row.row
        val runnable = Runnable {
            hideProofPending.remove(surface)
            if (!started) return@Runnable
            val line = runCatching {
                DuoHideProof.probeNow(
                    surface = surface,
                    slots = slots,
                    widthBefore = widthBefore,
                    widthAfter = container.width,
                    container = container,
                    root = probeRoot,
                    reasserts = DuoHideHold.reassertsFor(container)
                )
            }.getOrNull()
            recordHideProof(surface, line)
            if (line == null) return@Runnable
            logOnce.once("hideproof|$surface|$line") { L.i(line) }
        }
        hideProofPending[surface] = runnable
        runCatching { container.post(runnable) }
    }

    /**
     * R37 report correctness: stores the latest `duo hide proof` line for [surface], or clears it when a
     * later probe finds no leak. A resolved leak must not keep printing its old line forever. Pure map
     * update, so it is directly testable and never touches a view.
     */
    internal fun recordHideProof(surface: String, line: String?) {
        if (line == null) {
            hideProofBySurface.remove(surface)
        } else {
            hideProofBySurface[surface] = line
        }
    }

    /** Slots on the host and its ancestors up to its row; explicit battery names are always excluded. */
    private fun hostAncestorSlots(row: DuoRow): Set<String> {
        val out = HashSet<String>()
        var node: View? = row.host
        var guard = 0
        while (node != null && guard++ < 256) {
            IosV3IgnoredSlots.readSlot(node)?.let { out += it }
            if (node === row.row) break
            node = node.parent as? View
        }
        out += "battery"
        out += "batteryRemainingIcon"
        return out
    }

    private val logOnce = LogOnce()

    private fun computeLock() {
        val home = homeRow ?: return
        if (!settings.lockRing) {
            home.lockDx = 0f
            home.lockDy = 0f
            applyRowGeometry(home)
            return
        }
        val bar = roots.bar() ?: return
        if (bar.width <= 0) return
        val offset = offsetIn(bar, home.host) ?: return
        // The parent's padding is part of the bar coordinate the 140 formula subtracts; passing it in
        // the host coordinate keeps [DuoSeat.lockTranslation] padding-free and identical to 140.
        val lock = DuoSeat.lockTranslation(
            bar.width,
            bar.height,
            offset[0] + bar.paddingLeft,
            offset[1] + bar.paddingTop,
            sidePx,
            seatSettings(),
            density
        )
        home.lockDx = lock[0]
        home.lockDy = lock[1]
        applyRowGeometry(home)
    }

    private fun applyRowGeometry(row: DuoRow) {
        val burn = if (row === homeRow) burnInShift else 0f
        val split = settings.splitIndicators
        val shift = if (split) DuoSeat.partShift(DuoPart.INDICATORS, seatSettings(), density) else 0f
        row.renderer.configure(row.lockDx + burn, row.lockDy, split, shift)
        row.renderer.panelOpen = panelOpen
    }

    private fun offsetIn(ancestor: View, child: View): IntArray? {
        var x = 0
        var y = 0
        var current: View = child
        var guard = 0
        while (current !== ancestor) {
            if (guard++ > 512) return null
            val parent = current.parent as? View ?: return null
            x += current.left - parent.scrollX
            y += current.top - parent.scrollY
            current = parent
        }
        return intArrayOf(x, y)
    }

    // ------------------------------------------------------------------------------- rows/renderer

    /** Lock/monitor/burn-in belong to the home row only; another surface never stands in for it. */
    private val homeRow: DuoRow? get() = rows.firstOrNull { it.surface == "home" }

    private inner class DuoRow(
        val host: View,
        val row: ViewGroup,
        val container: ViewGroup?,
        val surface: String,
        val renderer: DuoHostRenderer,
        val hostRenderer: HostRenderer
    ) {
        val element = HomeElement(this)
        /** D1-A: only the home host is skipped while the panel moves. */
        val skipWhilePanelOpen = surface == "home"
        @Volatile var tint: Int = BarTint.WHITE
        @Volatile var lockDx: Float = 0f
        @Volatile var lockDy: Float = 0f

        /** The ring's drawing translation inside the host, for the D2 ink box (burn-in included). */
        fun inkTranslation(): FloatArray =
            floatArrayOf(lockDx + (if (this === homeRow) burnInShift else 0f), lockDy)

        var hideSlots: List<String> = emptyList()
        var hideResult: DuoIgnoredSlots.Result? = null
    }

    private inner class HomeElement(private val duoRow: DuoRow) : DuoElement {
        override val ui: View get() = duoRow.host
        override var part: DuoPart = DuoPart.ALL
        override val rendererName: String get() = this@DuoRuntime.rendererName
        override val rendererReason: String?
            get() = this@DuoRuntime.rendererReason.takeIf { this@DuoRuntime.rendererName == "Canvas" }
        override val isReady: Boolean = true
        override fun start(): Boolean = true
        override fun onReady(action: () -> Unit) = action()
        override fun onFailed(action: () -> Unit) {}
        override fun render(v: DuoVisual) {}
        override fun setRenderActive(active: Boolean) {}
        override fun reveal(ms: Int) {}
        override fun teardown() {}
    }

    private fun defaultVisual(): DuoVisual = DuoMapping.visual(
        level = 100,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 0,
        cellLevel = 0,
        airplane = false,
        fgColor = BarTint.WHITE,
        middleSlot = DuoPrefs.MIDDLE_SLOT_AUTO
    )

    // ------------------------------------------------------------------------------- test seams

    internal fun attachNowForTest(): Int {
        attachNow()
        computeLock()
        return rows.size
    }

    /**
     * Test seam: the production host placement, so a real-layout raster drives the exact arithmetic the
     * gate's `layout` rewrite uses (never a copy of it in the test).
     */
    internal fun duoPlacementForTest(): HostPlacement = duoPlacement()

    internal fun rowCountForTest(): Int = rows.size

    internal fun panelOpenForTest(): Boolean = panelOpen

    /** Number of attach passes (each is one discovery walk) since the runtime was built. */
    internal fun attachPassesForTest(): Int = attachPasses

    /** Number of successful host registrations since the runtime was built. */
    internal fun adoptCallsForTest(): Int = adoptCalls

    /** Test seam: zero the O(1) panel counters right before a panel-callback assertion. */
    internal fun resetPanelCountersForTest() {
        attachPasses = 0
        adoptCalls = 0
    }

    internal fun gateForTest(): HostGateRegistry = gate

    internal fun clipsForTest(): DuoClipLedger = clips

    internal fun hostsForTest(): List<View> = rows.map { it.host }

    internal fun renderersForTest(): List<DuoHostRenderer> = rows.map { it.renderer }

    internal fun stateForTest(): DuoState = state

    internal fun lockForTest(host: View): FloatArray? =
        rows.firstOrNull { it.host === host }?.let { floatArrayOf(it.lockDx, it.lockDy) }

    /** Test seam: the row surface and part a bar touch maps to, using the production hit maths. */
    internal fun hitForTest(event: MotionEvent, barRoot: View?): Pair<String, DuoPart>? =
        rowAt(event, barRoot)?.let { (row, part) -> row.surface to part }

    internal fun indicatorShiftForTest(): Float =
        if (settings.splitIndicators) {
            DuoSeat.partShift(DuoPart.INDICATORS, seatSettings(), density)
        } else {
            0f
        }

    internal fun sizeBaseForTest(): Int = sizeBasePx

    /** Test seam: pin the captured home slot base so a real-layout raster uses the p151 96 px owner. */
    internal fun setSizeBaseForTest(basePx: Int) {
        sizeBasePx = basePx
        sizeOwnerIsHome = true
    }

    internal fun sizeOwnerIsHomeForTest(): Boolean = sizeOwnerIsHome

    internal fun sizeCapForTest(): Int = sizeCapPx

    internal fun sizeOwnerViewForTest(): View? = sizeOwnerHost

    internal fun sizeConfigKeyForTest(): String =
        if (sizeCapturedConfigKey.isEmpty()) configKey() else sizeCapturedConfigKey

    /** Test seam: drive a config-key change without installing a real configuration listener. */
    internal fun configKeyOverrideForTest(key: String?) {
        this.configKeyOverrideForTest = key
    }

    /** Test seam: drive a density change alongside [configKeyOverrideForTest]. */
    internal fun densityOverrideForTest(dpi: Int?) {
        this.densityOverrideForTest = dpi
    }

    /** Test seam: run the production coalesced layout recheck (post, then the main looper runs it). */
    internal fun requestSizeRecheckForTest() {
        postSizeRecheck()
    }

    /** Number of real layout-driven size recomputes (coalesced: at most one per layout pass). */
    internal fun sizeRecomputesForTest(): Int = sizeRecomputes

    internal fun burnedInForTest(): Float = burnInShift

    internal fun setBurnInHourForTest(hour: Long) {
        burnInHourOverride = hour
    }

    internal fun rowTintForTest(host: View): Int? = rows.firstOrNull { it.host === host }?.tint

    internal fun hideSlotsForTest(host: View): List<String> =
        rows.firstOrNull { it.host === host }?.hideSlots ?: emptyList()

    internal fun hideResultForTest(host: View): DuoIgnoredSlots.Result? =
        rows.firstOrNull { it.host === host }?.hideResult

    /**
     * The gated `ios hide` dump's recorded facts: the ignored slots this runtime actually added, with
     * the C-lane hold's live reassert count and fight culprit. A surface detached after a vendor fight
     * is no longer a live row, so its fact is emitted from the runtime ledger with the count captured
     * before the hold was released.
     */
    internal fun hideFacts(): List<HideSlotFact> {
        val out = ArrayList<HideSlotFact>()
        for (row in rows) {
            val result = row.hideResult ?: continue
            val reasserts = row.container?.let { DuoHideHold.reassertsFor(it) } ?: 0
            val culprit = if (row.container?.let { DuoHideHold.vendorFightFor(it) } == true) {
                "vendor_fight"
            } else {
                "none"
            }
            for (slot in result.addedSlots) {
                out += HideSlotFact(
                    surface = row.surface,
                    slot = "slot:$slot",
                    mode = "gone",
                    applied = result.applied,
                    reasserts = reasserts,
                    culprit = culprit,
                    atMs = 0L
                )
            }
        }
        val now = SystemClock.uptimeMillis()
        for ((surface, fight) in vendorFights) {
            out += HideSlotFact(
                surface = surface,
                slot = "slot:vendor_fight",
                mode = "vendor_fight",
                applied = false,
                reasserts = fight.reasserts,
                culprit = "vendor_fight",
                atMs = now
            )
        }
        return out
    }

    internal fun diagnosticsLine(): String =
        "duo runtime rows=${rows.size} side=$sidePx height=$heightPx " +
            "gate=${gate.count()} gateEmpty=${gate.isEmpty()} registryEmpty=${registry.empty} " +
            "renderer=$rendererName reason=$rendererReason"

    /**
     * Report-only: the host/row facts this runtime last observed. Called from the diagnostics dump,
     * never from a frame. A live row's `duo host:` line names the currently adopted host; the stored
     * transition line is kept only for a surface with no live row (so `not_found` is not lost). The
     * row lines read the pinned seat, the gate's draw count and the measured draw age live.
     */
    internal fun diagnosticRows(): List<String> {
        return try {
            val out = ArrayList<String>()
            val snapshot = rows.toList()
            val liveSurfaces = snapshot.map { it.surface }.toSet()
            for (name in listOf("home", "keyguard", "shade", "qs")) {
                val row = snapshot.firstOrNull { it.surface == name }
                if (row != null) {
                    out += HostFacts.hostLine(name, "found", row.host, row.row, "none")
                }
            }
            val shade = snapshot.firstOrNull { it.surface == "shade" }
            val qsShared = "qs" !in liveSurfaces && shadeQsShared && shade != null
            if (qsShared) {
                out += HostFacts.hostLine("qs", "found", shade!!.host, shade.row, "shared")
            }
            for ((name, line) in hostLineBySurface) {
                if (name in liveSurfaces) continue
                if (name == "qs" && qsShared) continue
                out += line
            }
            // R37 B2: the latest leak proof per surface; absent while every requested leaf is hidden.
            out += hideProofBySurface.values
            for (row in snapshot) {
                val evidence = gate.drawEvidence(row.host)
                val lastDrawAgeMs = evidence?.lastDrawElapsedMs
                    ?.takeIf { it > 0L }
                    ?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
                out += HostFacts.rowLine(
                    row.surface,
                    row.host,
                    sidePx,
                    heightPx,
                    gate.drawCalls(row.host),
                    row.container,
                    lastDrawAgeMs
                )
            }
            if (snapshot.isEmpty()) out += "duo row: none"
            // R43 item 2: the per-host draw probe, appended once per dump; existing lines unchanged.
            out += HostDrawProbe.lines()
            out
        } catch (_: Throwable) {
            listOf("duo row: unavailable")
        }
    }

    /** The renderer actually drawing; `Rive` only when the offscreen sink initialized. */
    internal fun rendererNameForTest(): String = rendererName

    /** Why Canvas is drawing (or `offscreen` when Rive is drawing). */
    internal fun rendererReasonForTest(): String = rendererReason

    internal fun riveActiveForTest(): Boolean = riveSink != null

    internal fun currentTintsForTest(): Set<Int> = currentTints()
}

/**
 * The shade window can hold both the QS header row and the combined-shade header row. Their role is
 * proven only from the row's own ancestry using the same generic id/type names v3 already resolves;
 * an unproven row is never assigned a role. On the measured OOS 16 tree both real rows are
 * `quick_qs_status_icons` instances (QS); the combined-shade instance was 0x0 and is never adopted.
 */
internal object DuoSurfaceRoles {

    const val QS = "qs"
    const val SHADE = "shade"

    fun of(row: View): String? {
        var node: View? = row
        var depth = 0
        while (node != null && depth++ < 32) {
            val id = IosV3NodeNames.idName(node)
            val type = IosV3NodeNames.typeName(node)
            if (id.contains("quick_qs_status_icons", ignoreCase = true) ||
                type.contains("QuickStatusBarHeader", ignoreCase = true)
            ) {
                return QS
            }
            if (id.contains("shade_header_system_icons", ignoreCase = true) ||
                id.contains("split_shade_status_bar", ignoreCase = true) ||
                id.contains("hover_system_icons", ignoreCase = true) ||
                type.contains("ShadeHeader", ignoreCase = true)
            ) {
                return SHADE
            }
            node = node.parent as? View
        }
        return null
    }
}

/** Pure split/ring hit test in host-local coordinates, the same geometry 140's views used. */
internal object DuoHitRegion {

    fun ring(x: Float, y: Float, width: Int, height: Int): Boolean =
        ElementHitGeometry.ring(x, y, width, height)

    fun indicators(x: Float, y: Float, width: Int, height: Int, offsetPx: Float): Boolean =
        ElementHitGeometry.indicators(x - offsetPx, y, width, height)

    /** Split checks INDICATORS first, exactly like 140's overlapping views. */
    fun hit(
        x: Float,
        y: Float,
        width: Int,
        height: Int,
        split: Boolean,
        indicatorsOffsetPx: Float
    ): DuoPart? {
        if (split && indicators(x, y, width, height, indicatorsOffsetPx)) return DuoPart.INDICATORS
        if (ring(x, y, width, height)) return DuoPart.RING
        return null
    }
}
