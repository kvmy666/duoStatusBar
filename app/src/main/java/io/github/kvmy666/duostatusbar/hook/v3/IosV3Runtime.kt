package io.github.kvmy666.duostatusbar.hook.v3

import android.app.KeyguardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.LogOnce
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import io.github.kvmy666.duostatusbar.hook.v3.trace.PullTrace

/**
 * R29 production runtime for the iOS v3 engine.
 *
 * One [IosV3Engine] per surface (HOME, KEYGUARD, SHADE, QS) is created only when the master key enters
 * [Mode.IOS], so the beta-off V2 path never constructs an engine. The capability override is the
 * persisted beta opt-in: with the beta on, a known family is allowed even though the table is frozen
 * off; with it off, the engine is never reached.
 *
 * The runtime owns no listeners of its own; the engines own the state source/row watcher/hide action.
 * Every surface call is guarded, so a failing vendor tree leaves the stock bar instead of throwing into
 * System UI. There is no polling and no frame loop: [attachPass]/[refreshTints] run only from the hook's
 * existing adoption/settings/layout callbacks.
 */
internal class IosV3Runtime(
    private val context: Context,
    private val registry: ActiveRegistry,
    private val classLoader: ClassLoader,
    private val systemUiPackage: String,
    private val family: () -> String,
    private val rootFor: (IosV3Surface) -> ViewGroup?,
    private val settings: () -> ModuleSettings?,
    private val beta: () -> Boolean,
    private val clockId: Int,
    /** R31 fix 2: a cached root is reused while it is alive; tests can supply a fixture predicate. */
    private val rootAlive: (View) -> Boolean = { it.isAttachedToWindow },
    /**
     * R31 merge gate 1: test seam for the stock-ink pixel height a view dump cannot carry. Production
     * callers pass nothing, so the resolver still measures the live stock icons.
     */
    private val stockHeightProvider: () -> Int? = { null },
    /**
     * R31b fix 4: called with a stable reason when an attach pass throws. Inert by default so every
     * existing caller/test keeps its behaviour; DuoHook wires it to the cross-process crash guard.
     * The callback is invoked defensively, so a throwing consumer cannot take the runtime down.
     */
    private val onPathFailure: (String) -> Unit = {},
    /**
     * R31f: the keyguard state the role learner reads. Defaults to the platform lock state; tests can
     * supply a fixture so no Activity/KeyguardService is required.
     */
    private val keyguardLockedProvider: () -> Boolean = {
        runCatching {
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)
                ?.isKeyguardLocked == true
        }.getOrDefault(false)
    }
) : ModeRuntime {

    override val mode: Mode = Mode.IOS

    private var current: ModuleSettings =
        runCatching { settings() }.getOrNull() ?: ModuleSettings.DEFAULT

    private var engines: Map<IosV3Surface, IosV3Engine> = emptyMap()
    /**
     * R31c fix A test seam: how many placement/config applies the *settings diff* made per surface.
     * Attach passes are not counted, so a test can prove a HOME-only change touched HOME exactly once
     * and no other surface at all.
     */
    private val settingsApplies: MutableMap<IosV3Surface, Int> = HashMap()
    /** R30 fix 4.2: the battery node adopted per surface, re-used after our hide makes it 0x0/GONE. */
    private val anchors: MutableMap<IosV3Surface, View> = HashMap()
    /** R31 fix 4: the first resolved root per surface, reused until it detaches (no rebuild per pull). */
    private val cachedRoots: MutableMap<IosV3Surface, ViewGroup> = HashMap()
    /** R31f: the battery row each engine is actually attached to (identity, not a string chain). */
    private val surfaceRows: MutableMap<IosV3Surface, ViewGroup> = HashMap()
    /** R31f: the last role logged per row instance, and the evidence that produced it. */
    private val rowRoles: MutableMap<View, String> = java.util.IdentityHashMap()
    private val rowEvidence: MutableMap<View, String> = java.util.IdentityHashMap()
    /** R31f: rows already seen in the notification-shade (non-QS) state, for the shared-row proof. */
    private val seenShadeRows: MutableMap<View, Boolean> = java.util.IdentityHashMap()
    /** R31 fix 5: one measured stock-ink size shared by every surface (home always wins). */
    private var sizeOwner: IosV3Size? = null
    private var sharedLog: LogOnce = LogOnce()
    private var removal: (() -> Unit)? = null
    private var started: Boolean = false

    /**
     * R31 fix 1: a pass requested from a layout callback is coalesced into one queued attach pass.
     * The queued action re-reads [started], so a stop between the request and the main-loop turn
     * invalidates it.
     */
    @Volatile
    private var attachQueued: Boolean = false

    @Synchronized
    override fun start() {
        if (started) return
        // A fresh run must not inherit a previous runtime's merged read.
        IosV3SharedState.reset()
        val created = LinkedHashMap<IosV3Surface, IosV3Engine>(SURFACES.size)
        for (surface in SURFACES) {
            val engine = buildEngine(surface)
            created[surface] = engine
            val accepted = try {
                engine.start()
            } catch (_: Throwable) {
                false
            }
            if (!accepted) {
                for (built in created.values) runCatching { built.stop() }
                throw IllegalStateException("v3 ${surface.name.lowercase()} refused")
            }
        }
        engines = created
        removal = registry.register("ios-v3")
        started = true
        IosV3Status.active = true
        IosV3Status.beta = runCatching { beta() }.getOrDefault(false)
        val previous = current
        current = runCatching { settings() }.getOrNull() ?: current
        // Engines are built from the constructor read; apply only the delta to a fresh settings read.
        // The one attach is the explicit attachPass below, never the settings diff.
        applySettingsDiff(previous, current)
        attachPass()
        refreshTints()
    }

    @Synchronized
    override fun stop() {
        for (engine in engines.values) runCatching { engine.stop() }
        // A restart must not reuse the previous run's signal/Wi-Fi/battery read.
        IosV3SharedState.reset()
        // Publish the stopped state before dropping the engines so the last status is not a stale attach.
        publishSurfaces()
        engines = emptyMap()
        anchors.clear()
        cachedRoots.clear()
        surfaceRows.clear()
        rowRoles.clear()
        rowEvidence.clear()
        seenShadeRows.clear()
        settingsApplies.clear()
        sizeOwner = null
        sharedLog = LogOnce()
        removal?.invoke()
        removal = null
        started = false
        // R31 fix 1: never let a pass queued from a layout callback run on a stopped runtime.
        runCatching { IosV3LayoutPass.cancel("runtime_attach") }
        attachQueued = false
        IosV3Status.reset()
    }

    /**
     * Attaches one block per battery row. HOME and KEYGUARD each have one row. SHADE and QS share the
     * shade window; the runtime discovers the battery rows inside it, assigns the two engines to
     * distinct rows, and learns the shade/qs/keyguard roles from panel behaviour. Every row is attached
     * whether it is shown, INVISIBLE or at alpha 0.
     */
    @Synchronized
    fun attachPass() {
        if (!started) return
        // R31 fix 1: DuoHook.addShadeLayoutListener -> refreshKeyguardRoot -> v3Attach reaches this
        // from inside View.layout. Touching roots there is what the crash dump shows; defer the whole
        // pass one main-loop turn instead. The key coalesces a burst of layout callbacks into one pass.
        if (IosV3LayoutPass.inPass()) {
            attachQueued = true
            IosV3LayoutPass.run("attach_pass", "runtime_attach") {
                if (!attachQueued) return@run
                attachQueued = false
                if (started) attachPass()
            }
            return
        }
        attachQueued = false
        try {
            val roots = HashMap<IosV3Surface, ViewGroup>(SURFACES.size)
            for (surface in SURFACES) {
                val engine = engines[surface] ?: continue
                val root = resolveRoot(surface)
                if (root == null) {
                    // R31 review fix 6: the surface root disappeared while the engine is still
                    // attached. Release the stale block/listeners instead of leaving them on a
                    // detached tree. Safe/idempotent when nothing is attached.
                    runCatching { engine.releaseAttachment("root_gone") }
                    surfaceRows.remove(surface)
                    continue
                }
                roots[surface] = root
            }

            for (surface in listOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)) {
                val engine = engines[surface] ?: continue
                val root = roots[surface]
                if (root == null) {
                    if (surface == IosV3Surface.KEYGUARD) {
                        runCatching { engine.noteUnavailable("no_keyguard_row") }
                    }
                    continue
                }
                attachSurface(surface, engine, root, anchors[surface])
            }

            val shadeWindow = roots[IosV3Surface.SHADE] ?: roots[IosV3Surface.QS]
            if (shadeWindow == null) {
                for (surface in listOf(IosV3Surface.SHADE, IosV3Surface.QS)) {
                    val engine = engines[surface] ?: continue
                    if (!isAttached(engine)) {
                        runCatching { engine.noteUnavailable(unavailableReason(surface)) }
                    }
                }
            } else {
                attachShadeWindow(
                    shadeWindow,
                    shadePresent = roots[IosV3Surface.SHADE] != null,
                    qsPresent = roots[IosV3Surface.QS] != null
                )
            }
            logPendingRoles()
        } catch (_: Throwable) {
            runCatching { onPathFailure("attach_pass_throw") }
        } finally {
            publishSurfaces()
        }
    }

    /**
     * The shade window holds one row per header that carries a battery. Two rows -> SHADE and QS each
     * own one (tree order, pending until a panel edge proves the role). One row -> QS owns it and the
     * shade surface is `shared_with_qs`; no row -> note unavailable and retry on birth/panel.
     */
    private fun attachShadeWindow(window: ViewGroup, shadePresent: Boolean, qsPresent: Boolean) {
        val shadeEngine = engines[IosV3Surface.SHADE] ?: return
        val qsEngine = engines[IosV3Surface.QS] ?: return
        // A shade window can also host the keyguard status bar; its row belongs to KEYGUARD, not to
        // the shade/QS pair. HOME is a different window but is excluded for the same reason.
        val excluded = listOfNotNull(
            cachedRoots[IosV3Surface.KEYGUARD],
            surfaceRows[IosV3Surface.KEYGUARD],
            cachedRoots[IosV3Surface.HOME],
            surfaceRows[IosV3Surface.HOME]
        ).distinctByIdentity()
        val rows = runCatching { IosV3RowDiscovery.rows(window) }.getOrDefault(emptyList())
            .filterNot { node -> excluded.any { isUnder(node.row, it) } }
        val bothWindows = shadePresent && qsPresent
        val shadeChoice: IosV3BatteryNode?
        val qsChoice: IosV3BatteryNode?
        val shared: Boolean
        when {
            bothWindows && rows.size >= 2 -> {
                shadeChoice = rows[0]
                qsChoice = rows[1]
                shared = false
            }
            bothWindows && rows.size == 1 -> {
                shadeChoice = null
                qsChoice = rows[0]
                shared = true
            }
            shadePresent -> {
                shadeChoice = rows.getOrNull(0)
                qsChoice = null
                shared = false
            }
            else -> {
                shadeChoice = null
                qsChoice = rows.getOrNull(0)
                shared = false
            }
        }

        if (shared) {
            // One row, one block: the QS engine owns it. The shade surface is not a refusal though —
            // it is served by the same row, so it is published as shared/attached (see publishSurfaces)
            // instead of `na`, and its role stays locked to `qs`.
            releaseIfAttached(shadeEngine, "shared_with_qs")
            surfaceRows.remove(IosV3Surface.SHADE)
            runCatching { shadeEngine.noteUnavailable("shared_with_qs") }
        } else if (shadeChoice != null) {
            attachRow(IosV3Surface.SHADE, shadeEngine, window, shadeChoice)
        } else if (rows.isEmpty() && !isAttached(shadeEngine)) {
            runCatching { shadeEngine.noteUnavailable("no_shade_battery") }
        }

        if (qsChoice != null) {
            attachRow(IosV3Surface.QS, qsEngine, window, qsChoice)
        } else if (rows.isEmpty() && !isAttached(qsEngine)) {
            runCatching { qsEngine.noteUnavailable("no_battery_row") }
        }

        IosV3Status.sharedShadeQs = shared
    }

    /** Attaches one surface to the chosen row; a row that moved drops the old block first. */
    private fun attachRow(
        surface: IosV3Surface,
        engine: IosV3Engine,
        window: ViewGroup,
        node: IosV3BatteryNode
    ) {
        val attachedRow = if (isAttached(engine)) {
            runCatching { engine.attachedRow() }.getOrNull()
        } else {
            null
        }
        if (attachedRow != null && attachedRow !== node.row) {
            runCatching { engine.releaseAttachment("row_changed") }
        }
        attachSurface(surface, engine, window, node.view)
    }

    /** One surface's attach/reapply pass; a cached root that is still alive is reused. */
    private fun attachSurface(
        surface: IosV3Surface,
        engine: IosV3Engine,
        root: ViewGroup,
        anchor: View?
    ) {
        val placement = runCatching { current.iosV3Placement(surface) }
            .getOrDefault(IosV3Placement.NONE)
        val config = runCatching { current.iosV3LayoutConfig(surface) }
            .getOrDefault(IosV3LayoutConfig())
        val applied = runCatching { engine.applyLayout(root, placement, config) }
            .getOrDefault(false)
        val attachedNow = if (!applied) {
            val result = runCatching {
                engine.attach(surface, root, anchor, placement, config)
            }.getOrNull()
            if (result == AttachResult.Attached) {
                runCatching { engine.attachedBatteryView() }.getOrNull()
                    ?.let { anchors[surface] = it }
            }
            result == AttachResult.Attached
        } else {
            // Late vendor icons (Wi-Fi/mobile) can appear after the one-shot attach pass.
            runCatching { engine.rehideLatePieces() }
            false
        }
        val row = runCatching { engine.attachedRow() }.getOrNull()
        if (row != null) {
            surfaceRows[surface] = row
            runCatching { engine.attachedBatteryView() }.getOrNull()
                ?.let { anchors[surface] = it }
        } else {
            surfaceRows.remove(surface)
        }
        // R29: seed the tint only on the pass that actually attached a block.
        if (attachedNow) seedTint(engine, root)
    }

    private fun unavailableReason(surface: IosV3Surface): String =
        if (surface == IosV3Surface.SHADE) "no_shade_battery" else "no_battery_row"

    private fun isAttached(engine: IosV3Engine): Boolean =
        runCatching { engine.snapshot().attached }.getOrDefault(false)

    /** R31 fix 4: reuse the first resolved root while it is alive; only a detached root re-resolves. */
    private fun resolveRoot(surface: IosV3Surface): ViewGroup? {
        val cached = cachedRoots[surface]
        if (cached != null && runCatching { rootAlive(cached) }.getOrDefault(false)) return cached
        cachedRoots.remove(surface)
        val resolved = runCatching { rootFor(surface) }.getOrNull() ?: return null
        cachedRoots[surface] = resolved
        return resolved
    }


    /**
     * R31f role learner. Called once per real panel edge (never per frame). It labels the battery rows
     * from behaviour, not from a vendor class or a root identity:
     *
     * - keyguard locked -> the visible keyguard-window row is `keyguard`;
     * - QS expanded      -> the visible shade-window row is `qs`, the other visible/seen row is `shade`;
     * - shade expanded   -> the visible shade-window row is `shade`;
     * - collapsed        -> the visible home row is `home`, the visible keyguard row `keyguard`.
     *
     * A row keeps its last role until new evidence changes it. The role decides which settings the
     * block in that row uses; the block is never reattached, held or detached for a role change.
     */
    @Synchronized
    fun onPanelState(qsExpanded: Boolean, notificationExpanded: Boolean) {
        if (!started) return
        runCatching { learnRoles(qsExpanded, notificationExpanded) }
    }

    private fun learnRoles(qsExpanded: Boolean, notificationExpanded: Boolean) {
        val qs = qsExpanded
        val shade = notificationExpanded && !qs
        val keyguardShowing = runCatching { keyguardLockedProvider() }.getOrDefault(false)
        val shadeRows = listOfNotNull(
            surfaceRows[IosV3Surface.SHADE],
            surfaceRows[IosV3Surface.QS]
        ).distinctByIdentity()
        val keyguardRow = surfaceRows[IosV3Surface.KEYGUARD]
        val homeRow = surfaceRows[IosV3Surface.HOME]

        val roles = java.util.IdentityHashMap<View, String>()
        val evidence = java.util.IdentityHashMap<View, String>()

        if (keyguardRow != null && visible(keyguardRow) && (keyguardShowing || (!qs && !shade))) {
            roles[keyguardRow] = "keyguard"
            evidence[keyguardRow] = evidenceText(keyguardShowing, qs, shade, true)
        }

        // A single row is shared by construction; two rows only become shared when the same instance is
        // proven in both the shade and QS states. The attach pass owns the decision ([IosV3Status]),
        // so a QS-first edge cannot clear the structural proof and a shade edge cannot relabel it.
        val shared = IosV3Status.sharedShadeQs
        if (shared) {
            val sharedRow = surfaceRows[IosV3Surface.QS] ?: shadeRows.firstOrNull()
            if (sharedRow != null) {
                seenShadeRows[sharedRow] = true
                roles[sharedRow] = "qs"
                evidence[sharedRow] = SHARED_SHADE_QS
            }
        } else if (qs) {
            val visibleRows = shadeRows.filter { visible(it) }
            val qsRow = visibleRows.firstOrNull()
            if (qsRow != null) {
                roles[qsRow] = "qs"
                evidence[qsRow] = evidenceText(keyguardShowing, qs, shade, true)
                for (other in shadeRows) {
                    if (other === qsRow) continue
                    val otherVisible = visible(other)
                    if (otherVisible || seenShadeRows.containsKey(other)) {
                        roles[other] = "shade"
                        evidence[other] = evidenceText(keyguardShowing, qs, shade, otherVisible)
                    }
                }
            }
        } else if (shade) {
            for (row in shadeRows) {
                if (visible(row)) {
                    seenShadeRows[row] = true
                    roles[row] = "shade"
                    evidence[row] = evidenceText(keyguardShowing, qs, shade, true)
                }
            }
        } else if (!keyguardShowing) {
            if (homeRow != null && visible(homeRow)) {
                roles[homeRow] = "home"
                evidence[homeRow] = evidenceText(keyguardShowing, qs, shade, true)
            }
            if (keyguardRow != null && visible(keyguardRow)) {
                roles[keyguardRow] = "keyguard"
                evidence[keyguardRow] = evidenceText(keyguardShowing, qs, shade, true)
            }
        }

        for ((surface, row) in surfaceRows.toMap()) {
            val fallback = when (surface) {
                IosV3Surface.HOME -> "home"
                IosV3Surface.KEYGUARD -> "keyguard"
                else -> "pending"
            }
            val role = roles[row] ?: currentRole(row) ?: fallback
            val ev = evidence[row] ?: if (role == "pending") {
                "not_shown"
            } else {
                evidenceText(keyguardShowing, qs, shade, visible(row))
            }
            applyRole(surface, row, role)
            if (surface != IosV3Surface.HOME) updateRole(row, role, ev)
        }
    }

    /** Pending rows are reported once, at attach time, before any panel evidence exists. */
    private fun logPendingRoles() {
        if (IosV3Status.sharedShadeQs) {
            // One row serves both surfaces: log it once as the QS role, locked to the shared evidence.
            surfaceRows[IosV3Surface.QS]?.let { row ->
                updateRole(row, "qs", SHARED_SHADE_QS)
            }
            return
        }
        for (surface in listOf(IosV3Surface.SHADE, IosV3Surface.QS)) {
            val row = surfaceRows[surface] ?: continue
            if (currentRole(row) == null) updateRole(row, "pending", "not_shown")
        }
    }

    /**
     * Applies the role's placement/config to the engine that holds [row]. Pending uses QS settings, the
     * same default the row starts with. This only re-places the existing block.
     */
    private fun applyRole(surface: IosV3Surface, row: ViewGroup, role: String) {
        val engine = engines[surface] ?: return
        if (runCatching { engine.attachedRow() }.getOrNull() !== row) return
        val owner = when (role) {
            "shade" -> IosV3Surface.SHADE
            "keyguard" -> IosV3Surface.KEYGUARD
            "home" -> IosV3Surface.HOME
            else -> IosV3Surface.QS
        }
        val placement = runCatching { current.iosV3Placement(owner) }
            .getOrDefault(IosV3Placement.NONE)
        val config = runCatching { current.iosV3LayoutConfig(owner) }
            .getOrDefault(IosV3LayoutConfig())
        val root = when (surface) {
            IosV3Surface.SHADE, IosV3Surface.QS ->
                cachedRoots[IosV3Surface.SHADE] ?: cachedRoots[IosV3Surface.QS]
            else -> resolveRoot(surface)
        } ?: return
        runCatching { engine.applyLayout(root, placement, config) }
    }

    private fun currentRole(row: View): String? = rowRoles[row]

    /** Records one `v3 role:` line per row/role change; a steady state is silent. */
    private fun updateRole(row: View, role: String, evidence: String) {
        val previous = rowRoles[row]
        rowEvidence[row] = evidence
        if (previous == role) return
        rowRoles[row] = role
        L.i("v3 role: row=${IosV3Identity.of(row)} role=$role evidence=$evidence")
    }

    private fun evidenceText(
        keyguard: Boolean,
        qs: Boolean,
        shade: Boolean,
        visible: Boolean
    ): String = "keyguard=$keyguard,qs=$qs,shade=$shade,visible=$visible"

    /**
     * Visible itself and under visible ancestors, with a non-zero effective alpha, and a real measured
     * box. `isShown` is consulted only for an attached row so an in-process fixture still works.
     */
    private fun visible(row: View): Boolean {
        if (row.width <= 0 || row.height <= 0) return false
        if (row.isAttachedToWindow && !row.isShown) return false
        var alpha = 1f
        var node: View? = row
        while (node != null) {
            if (node.visibility != View.VISIBLE) return false
            alpha *= node.alpha
            node = node.parent as? View
        }
        return alpha > 0f
    }

    private fun List<ViewGroup>.distinctByIdentity(): List<ViewGroup> {
        val seen = java.util.IdentityHashMap<ViewGroup, Boolean>()
        return filter { seen.put(it, true) == null }
    }

    /** True when [view] is [ancestor] or one of its descendants. */
    private fun isUnder(view: View, ancestor: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node === ancestor) return true
            node = node.parent as? View
        }
        return false
    }
    /** R29 live settings: update the percent-inside choice and re-place every attached block. */
    @Synchronized
    fun applySettings(settings: ModuleSettings) {
        if (!started) {
            current = settings
            return
        }
        val previous = current
        current = settings
        // R31c fix A: a settings change re-applies only what changed on the surface it targets. It must
        // never run an attach pass (the owner saw the QS surface re-attach while dragging HOME) and must
        // never rearm a latched hold on an unrelated surface.
        applySettingsDiff(previous, settings)
    }

    /**
     * Re-applies the per-surface placement/config delta to already attached engines only.
     *
     * A surface whose placement/config did not change is not touched; an unattached surface is left for
     * its next attach pass. The percent-inside option is render-only and is forwarded only when it
     * changed. Nothing here creates, removes, re-holds or re-attaches a block.
     */
    private fun applySettingsDiff(previous: ModuleSettings, next: ModuleSettings) {
        if (previous.iosPercentInside != next.iosPercentInside) {
            for (engine in engines.values) {
                runCatching { engine.setPercentInside(next.iosPercentInside) }
            }
        }
        for (surface in SURFACES) {
            val engine = engines[surface] ?: continue
            val oldPlacement = runCatching { previous.iosV3Placement(surface) }
                .getOrDefault(IosV3Placement.NONE)
            val newPlacement = runCatching { next.iosV3Placement(surface) }
                .getOrDefault(IosV3Placement.NONE)
            val oldConfig = runCatching { previous.iosV3LayoutConfig(surface) }
                .getOrDefault(IosV3LayoutConfig())
            val newConfig = runCatching { next.iosV3LayoutConfig(surface) }
                .getOrDefault(IosV3LayoutConfig())
            if (oldPlacement == newPlacement && oldConfig == newConfig) continue
            if (runCatching { engine.snapshot().attached }.getOrDefault(false) != true) continue
            val root = resolveRoot(surface) ?: continue
            settingsApplies[surface] = (settingsApplies[surface] ?: 0) + 1
            runCatching { engine.applyLayout(root, newPlacement, newConfig) }
        }
    }

    /** Re-reads each surface's stock tint and forwards it to its engine; guarded and non-creating. */
    @Synchronized
    fun refreshTints() {
        if (!started) return
        for (surface in SURFACES) {
            val engine = engines[surface] ?: continue
            // R31 review R5: read the cached root. Asking rootFor again can resolve a duplicate
            // header and seed the wrong tint; this never creates a block.
            val root = resolveRoot(surface) ?: continue
            seedTint(engine, root)
        }
    }

    /** R31 review R2: release a block an earlier pass attached before the surface is skipped. */
    private fun releaseIfAttached(engine: IosV3Engine, reason: String) {
        if (runCatching { engine.snapshot().attached }.getOrDefault(false)) {
            runCatching { engine.releaseAttachment(reason) }
        }
    }

    /**
     * Records one pull-trace frame from the real v3 engine state for [surfaceName] (`shade`/`qs`).
     *
     * Off is the common case and costs exactly one volatile read: [PullTrace.enabled] is checked before
     * any map lookup, lock or formatting. No frame is logged and no view/engine is created here.
     */
    fun tracePull(surfaceName: String, fraction: Float) {
        if (!PullTrace.enabled) return
        val surface = when (surfaceName) {
            "shade" -> IosV3Surface.SHADE
            "qs" -> IosV3Surface.QS
            else -> return
        }
        // Only the on path takes the runtime lock, so the off path stays a single volatile read.
        val snapshot = synchronized(this) {
            // Shared header: the QS engine owns the one block, so the "shade" trace reads QS while the
            // emitted label stays "shade".
            val engineSurface =
                if (surface == IosV3Surface.SHADE && IosV3Status.sharedShadeQs) {
                    IosV3Surface.QS
                } else {
                    surface
                }
            val engine = engines[engineSurface] ?: return
            runCatching { engine.traceSnapshot() }.getOrNull()
        } ?: return
        PullTrace.frame(
            surface = surfaceName,
            fraction = fraction,
            blockVisible = snapshot.blockVisible,
            blockAlpha = snapshot.blockAlpha,
            blockBounds = snapshot.blockBounds,
            heldVisibleDescendants = snapshot.heldVisibleDescendants,
            ignoredSlots = snapshot.ignoredSlots,
            pieces = snapshot.pieces,
            creations = snapshot.creations,
            reasserts = snapshot.reasserts,
            rowWidth = snapshot.rowWidth,
            headerAlpha = snapshot.headerAlpha,
            ancestorAlpha = snapshot.ancestorAlpha
        )
    }

    /**
     * R31: records one pull-trace frame at a panel edge for the surface whose block is visible.
     *
     * AOSP 17 has no `PanelType`, so the per-frame [tracePull] caller never installs and the coverage
     * edge is the only trace source. Off stays a single volatile read, before any engine lookup.
     */
    fun tracePullEdge(expanded: Boolean) {
        if (!PullTrace.enabled) return
        val surface = synchronized(this) {
            when {
                // Shared header: the QS engine owns the one block, so the "shade" label is mapped by tracePull.
                IosV3Status.sharedShadeQs -> "shade"
                attachedForTrace(IosV3Surface.SHADE) -> "shade"
                attachedForTrace(IosV3Surface.QS) -> "qs"
                else -> return
            }
        }
        tracePull(surface, if (expanded) 1f else 0f)
    }

    private fun attachedForTrace(surface: IosV3Surface): Boolean =
        runCatching { engines[surface]?.snapshot()?.attached == true }.getOrDefault(false)

    /** Test seam: the engine that owns [surface] while the runtime is started. */
    internal fun engineForTest(surface: IosV3Surface): IosV3Engine? = engines[surface]

    /** Test seam: settings-diff placement applies for [surface] (attach passes excluded). */
    internal fun settingsAppliesForTest(surface: IosV3Surface): Int = settingsApplies[surface] ?: 0

    /** Publishes the last per-surface status so the diagnostics verdict can report the real v3 states. */
    private fun publishSurfaces() {
        val published = LinkedHashMap<String, IosV3SurfaceStatus>(engines.size)
        for ((surface, engine) in engines) {
            val snapshot = runCatching { engine.snapshot() }.getOrNull() ?: continue
            published[surface.name.lowercase()] = IosV3SurfaceStatus(
                attached = snapshot.attached,
                reason = snapshot.reason,
                creations = snapshot.creations,
                hideRoutes = snapshot.hideRoutes,
                hideFailures = snapshot.hideFailures,
                tintSource = snapshot.tintSource,
                proof = snapshot.proof
            )
        }
        // R31f: when the shade and QS headers are one row, the QS engine's block serves both. Publish
        // the shade surface from that same snapshot as shared/attached, so the verdict never reads the
        // shared shade as `na`/unmeasured. A QS that failed to attach keeps the honest refusal.
        if (IosV3Status.sharedShadeQs) {
            val qs = published["qs"]
            if (qs != null && qs.attached) {
                published["shade"] = qs.copy(reason = "shared_with_qs")
            }
        }
        IosV3Status.publish(published)
    }

    private fun buildEngine(surface: IosV3Surface): IosV3Engine = IosV3Engine(
        context = context,
        systemUiPackage = systemUiPackage,
        surface = surface,
        surfaceProver = { false },
        clockViewProvider = {
            clockId.takeIf { it != 0 }?.let { id ->
                runCatching { rootFor(surface) }.getOrNull()?.findViewById<TextView>(id)
            }
        },
        barRootProvider = { runCatching { rootFor(surface) }.getOrNull() },
        stockHeightProvider = stockHeightProvider,
        percentInside = current.iosPercentInside,
        systemUiClassLoader = classLoader,
        userListProvider = { null },
        hideUserValue = { null },
        hideFactory = { _ -> NoOpHideController },
        familyProvider = family,
        capabilityGate = { familyToken -> IosV3Capabilities.enabled(familyToken, override = beta()) },
        beta = beta,
        // R31 fix 5: one measured owner size. Home always wins; other surfaces reuse it; a first
        // measured surface seeds it until home arrives. Reset on stop.
        sizeOwnerProvider = { sizeOwner },
        sizeOwnerSink = { size, surface ->
            if (size.source == IosV3SizeSource.STOCK_INK &&
                (sizeOwner == null || surface == IosV3Surface.HOME)
            ) {
                sizeOwner = size
            }
        }
    )

    private fun seedTint(engine: IosV3Engine, root: View) {
        val tint = runCatching {
            BarTint.readSurfaceTint(root).takeIf { it != 0 } ?: BarTint.fgColor(context)
        }.getOrNull() ?: return
        runCatching { engine.setTint(tint) }
    }

    /**
     * Beta-1 hide action: reports itself available so the engine's hide pass is not failed by a missing
     * controller, but installs and changes nothing. The in-memory blacklist is deliberately not wired
     * in this beta.
     */
    private object NoOpHideController : IosV3HideController {
        override val available: Boolean = true
        override fun activate(plan: IosV3HidePlan) = Unit
        override fun deactivate() = Unit
    }

    private companion object {
        /** One row serves the shade and QS sections; the role/evidence pair is locked to this token. */
        const val SHARED_SHADE_QS = "shared_shade_qs"
        val SURFACES = listOf(
            IosV3Surface.HOME,
            IosV3Surface.KEYGUARD,
            IosV3Surface.SHADE,
            IosV3Surface.QS
        )
    }
}
