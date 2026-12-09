package io.github.kvmy666.duostatusbar.hook.v3

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.DuoProbe
import io.github.kvmy666.duostatusbar.hook.LogOnce
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import io.github.kvmy666.duostatusbar.hook.locate.HostLocator
import io.github.kvmy666.duostatusbar.hook.v3.trace.PullTrace

/**
 * R39 hotfix: process-wide host creations, monotonic for the process and deliberately **not** zeroed
 * by a runtime restart ([IosV3Status.reset] leaves it alone). The diagnostics dump reads it next to
 * the live gateway listener counts so a stuck QS churn (`host create count=84..113`) is visible in one
 * bounded line without a log per registration.
 */
internal object IosV3HostCreates {
    private val total = java.util.concurrent.atomic.AtomicLong(0L)

    fun increment() {
        total.incrementAndGet()
    }

    val count: Long get() = total.get()

    /** Test isolation: the process counter starts at zero for a replay's delta assertion. */
    fun resetForTest() {
        total.set(0L)
    }
}

/**
 * R29 production runtime for the iOS v3 engine.
 *
 * One [IosV3Engine] per surface (HOME, KEYGUARD, SHADE, QS) is created only when the master key enters
 * [Mode.IOS]; v3 is the only engine. The capability override is the only iOS path: a known family is
 * allowed even though the table is frozen off; without it, the engine is never reached.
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
    /**
     * R31h: the persistent row -> owner assignment. A row is assigned once, at discovery, and keeps the
     * same engine for its whole life. A later pass never re-selects rows[0]/rows[1], never detaches a
     * live row and never re-hides it; the role only re-applies placement/config to that host.
     */
    private val rowAssignments: MutableMap<ViewGroup, IosV3Surface> = java.util.IdentityHashMap()
    /** R31h: the actual engine that owns each row (canonical surfaces plus extra per-row engines). */
    private val rowEngines: MutableMap<ViewGroup, IosV3Engine> = java.util.IdentityHashMap()
    /**
     * R41-C U6: the per-row ledgers are weak-keyed. A row left parented under a detached/old root is
     * never removed from an identity map, which leaked the whole abandoned row+subtree for the process
     * life; a weak key ages out with the row instance, while a re-added live row keeps its history.
     * R31h: how many hosts were created for each row instance; must stay 1 for a session.
     */
    private val rowHostCreations: MutableMap<ViewGroup, Int> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<ViewGroup, Int>())
    /** R31h: reattaches/re-hides after the first attach, so a test can prove the steady state is silent. */
    private val rowReattaches: MutableMap<ViewGroup, Int> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<ViewGroup, Int>())
    private val rowRehides: MutableMap<ViewGroup, Int> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<ViewGroup, Int>())
    /**
     * R41-C U6: the engine that created this row's host and the renderer generation it had then. A
     * re-attach may only count as a reuse when it is the same engine with the same renderer; a stopped/
     * replaced extra engine that built a new renderer is a real creation, not a reattach.
     */
    private val rowHostOwner: MutableMap<ViewGroup, IosV3Engine> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<ViewGroup, IosV3Engine>())
    private val rowHostCreationGen: MutableMap<ViewGroup, Int> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<ViewGroup, Int>())
    /**
     * R34 A3: a discovery walk is expensive (full shade window, battery shape + resource-name per
     * node). The same root on two attach passes with no tree change must reuse its row list. The key
     * is the root identity + the root's direct-child identity list + each discovered row's box; a
     * child-count/dimension/identity change invalidates it. [IosV3Status.rowGeneration] covers a row
     * born deeper under an unchanged direct child, and [atMs] is a bounded backstop for a missed birth
     * event. Nothing is cached across [stop].
     */
    private class RowCache(
        val directChildren: List<Long>,
        val rowSignature: Long,
        val rows: List<IosV3BatteryNode>,
        val generation: Long,
        val atMs: Long
    )
    private val rowCaches: MutableMap<ViewGroup, RowCache> =
        java.util.WeakHashMap<ViewGroup, RowCache>()
    private var rowWalkCount: Int = 0
    private var rowCacheHitCount: Int = 0
    /** R31h: engines created for battery rows beyond the SHADE/QS pair (one row per extra engine). */
    private val extraEngines: MutableList<IosV3Engine> = ArrayList()
    /** R31 fix 5: one measured stock-ink size shared by every surface (home always wins). */
    private var sizeOwner: IosV3Size? = null
    /** R39-KG item 1: one clock-resolved size reused where a surface measures no ink and no clock. */
    private var clockSizeOwner: IosV3Size? = null
    private var sharedLog: LogOnce = LogOnce()
    /**
     * R41-C U6: the bounded `v3 host reuse` proof. One line per row per process, never per pass, so a
     * 500 ms re-attach churn cannot flood the log.
     */
    private var hostReuseLog: LogOnce = LogOnce()
    /** R41-C U6: the executed `attachPass` sequence, included in the reuse proof. */
    private var attachPassSeq: Int = 0
    /**
     * R43-A: a surface that re-creates its host more than [SurfaceChurnGuard] allows is stopped
     * cleanly and skipped by every later pass; the other surfaces keep working.
     */
    private val churnGuard = SurfaceChurnGuard()
    private val churnStopped: MutableSet<IosV3Surface> = HashSet()
    /** R43-A: real host creations per surface, for the bounded `v3 host create` line. */
    private val surfaceHostCreates: MutableMap<IosV3Surface, Int> = HashMap()
    private val surfaceReattaches: MutableMap<IosV3Surface, Int> = HashMap()

    /**
     * R43-A: the last canonical host (engine + renderer) born per surface. A host attach on a new
     * row with the same engine + renderer is a rehome/reuse, not a new creation.
     */
    private class SurfaceHostLedger(val engine: IosV3Engine, val renderer: IosBlockView?)
    private val surfaceHostLedger: MutableMap<IosV3Surface, SurfaceHostLedger> = HashMap()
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
        // R43-A: a fresh run starts with no churn history and no surface stopped by the guard.
        churnGuard.reset()
        churnStopped.clear()
        surfaceHostCreates.clear()
        surfaceReattaches.clear()
        surfaceHostLedger.clear()
        // The process hooks dispatch through the active registry; iOS owns it before any engine
        // registers a host, and each engine's idempotent install happens inside its start().
        IosV3HostGate.activate()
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
        for (engine in extraEngines) runCatching { engine.stop() }
        extraEngines.clear()
        // The engines have unregistered their hosts; leave the mode pointer for a later mode.
        IosV3HostGate.deactivate()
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
        rowAssignments.clear()
        rowEngines.clear()
        rowHostCreations.clear()
        rowReattaches.clear()
        rowRehides.clear()
        rowHostOwner.clear()
        rowHostCreationGen.clear()
        rowCaches.clear()
        settingsApplies.clear()
        churnGuard.reset()
        churnStopped.clear()
        surfaceHostCreates.clear()
        surfaceReattaches.clear()
        surfaceHostLedger.clear()
        sizeOwner = null
        clockSizeOwner = null
        sharedLog = LogOnce()
        hostReuseLog = LogOnce()
        attachPassSeq = 0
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
        DuoProbe.noteEntry("ios", "attachPass")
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
        attachPassSeq++
        try {
            val roots = HashMap<IosV3Surface, ViewGroup>(SURFACES.size)
            for (surface in SURFACES) {
                // R43-A: a surface stopped by the churn guard owns no host and is never re-attached.
                if (churnStopped.contains(surface)) continue
                val engine = engines[surface] ?: continue
                val root = resolveRoot(surface)
                if (root == null) {
                    if (surface == IosV3Surface.HOME) {
                        StageTrace.stop("v3_root_home", "root_missing")
                    }
                    // R31 review fix 6: the surface root disappeared while the engine is still
                    // attached. Release the stale block/listeners instead of leaving them on a
                    // detached tree. Safe/idempotent when nothing is attached.
                    // R31h: a row that left its root loses its assignment so a new row instance gets
                    // a new host; a still-live row under a cached root is kept.
                    releaseSurface(surface, engine, "root_gone")
                    continue
                }
                roots[surface] = root
                if (surface == IosV3Surface.HOME) StageTrace.clear("v3_root_home")
            }

            for (surface in listOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)) {
                if (churnStopped.contains(surface)) continue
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
                    if (churnStopped.contains(surface)) continue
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
            reapExtraEngines(shadeWindow)
            StageTrace.clear("v3_attach")
        } catch (t: Throwable) {
            StageTrace.stop("v3_attach", "attach_pass_throw")
            L.stack("IosV3Runtime.attachPass", t)
            runCatching { onPathFailure("attach_pass_throw") }
        } finally {
            publishSurfaces()
        }
    }

    /**
     * R31h: discovers the shade/QS battery rows and keeps a persistent row -> engine assignment.
     *
     * Two rows normally map to SHADE and QS (tree order, pending until a panel edge proves the role).
     * One row is shared and owned once. Rows beyond the SHADE/QS pair get their own extra engine with
     * QS settings, so every row instance owns exactly one host. A row that is still assigned and
     * attached is never re-selected, released or re-hidden: only the role's settings are re-applied.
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
        // R39 hotfix (C6): a row under a GONE ancestor is a dead vendor stub (Samsung A17
        // `common_statusbar_battery_container_internal` inside `keyguard_status_view`). Filter it
        // before any assignment/extra-engine so it can never spawn an engine on each pass.
        val rows = adoptableRows(window)
            .filterNot { node -> excluded.any { isUnder(node.row, it) } }

        // Free only rows that really left this window (destroyed, or the window was replaced). A row
        // that is merely hidden/0x0 is still alive and keeps its host. R43-A: a dead row releases the
        // host but keeps the offscreen renderer (never [releaseAttachment] / re-create).
        for (entry in rowAssignments.entries.toList()) {
            val row = entry.key
            val surface = entry.value
            if (!isShadeSurface(surface)) continue
            if (rows.any { it.row === row }) continue
            if (rowAlive(row) && isUnder(row, window)) continue
            val owner = rowEngines[row]
            if (owner != null && engineAttachedTo(owner, row)) {
                runCatching { owner.releaseForRowAlive("row_gone") }
                IosV3HostLog.release(surface, row, owner, "row_gone")
            }
            forgetRow(row)
            if (surfaceRows[surface] === row) surfaceRows.remove(surface)
        }

        val assignedHere = rowAssignments.keys.filter { row ->
            val surface = rowAssignments[row]
            surface != null && isShadeSurface(surface) && isUnder(row, window)
        }
        val effectiveRows = (rows.map { it.row } + assignedHere).distinctByIdentity()
        if (rows.isEmpty() && assignedHere.isEmpty()) {
            IosV3Status.sharedShadeQs = false
            if (!isAttached(shadeEngine) && !churnStopped.contains(IosV3Surface.SHADE)) {
                StageTrace.stop("v3_rows_shade", "no_shade_battery")
                runCatching { shadeEngine.noteUnavailable("no_shade_battery") }
            }
            if (!isAttached(qsEngine) && !churnStopped.contains(IosV3Surface.QS)) {
                StageTrace.stop("v3_rows_qs", "no_battery_row")
                runCatching { qsEngine.noteUnavailable("no_battery_row") }
            }
            return
        }
        StageTrace.clear("v3_rows_shade")
        StageTrace.clear("v3_rows_qs")

        val shared = shadePresent && qsPresent && effectiveRows.size == 1
        IosV3Status.sharedShadeQs = shared
        if (shared) {
            attachSharedRow(
                rows.firstOrNull(),
                assignedHere.firstOrNull(),
                shadeEngine,
                qsEngine,
                window
            )
            return
        }

        for (node in rows) {
            val row = node.row
            val surface = rowAssignments[row]
            val owner = rowEngines[row]
            if (surface != null && owner != null && engineAttachedTo(owner, row)) {
                // The row never moves: only its role's placement/config may change.
                recordAssignment(row, surface, owner)
                applyRole(row, currentRole(row) ?: defaultRole(surface))
                continue
            }
            if (surface != null && owner != null) {
                // The engine lost its host while the row instance survived; re-adopt this same row.
                if (assignAndAttach(surface, owner, window, node)) continue
            }
            val free = chooseFreeSurface(shadePresent, qsPresent)
            if (free != null) {
                assignAndAttach(free, engines[free] ?: continue, window, node)
                continue
            }
            // Extras are QS-labeled: after ANY churn stop no extra may be spawned, or a stopped
            // SHADE row would be re-hosted as a QS extra on the next pass.
            if (churnStopped.isNotEmpty()) {
                L.i("v3 host: extra_row skipped row=${IosV3Identity.of(row)} reason=surface_churn")
                continue
            }
            val extra = ensureExtraEngine()
            if (extra != null) {
                assignAndAttach(IosV3Surface.QS, extra, window, node)
            } else {
                L.i("v3 host: extra_row skipped row=${IosV3Identity.of(row)} reason=no_extra_engine")
            }
        }
    }

    /** One row shared by the shade and QS surfaces: the owner is kept, never moved or re-created. */
    private fun attachSharedRow(
        node: IosV3BatteryNode?,
        assignedRow: ViewGroup?,
        shadeEngine: IosV3Engine,
        qsEngine: IosV3Engine,
        window: ViewGroup
    ) {
        val row = node?.row ?: assignedRow ?: return
        val surface = rowAssignments[row]
        val owner = rowEngines[row]
        if (owner != null && engineAttachedTo(owner, row)) {
            recordAssignment(row, surface ?: IosV3Surface.QS, owner)
            applyRole(row, currentRole(row) ?: "qs")
        } else {
            val targetSurface = when (surface) {
                IosV3Surface.SHADE -> IosV3Surface.SHADE
                IosV3Surface.QS -> IosV3Surface.QS
                else -> IosV3Surface.QS
            }
            // A stopped surface is never re-hosted, not even through the shared-row path.
            if (churnStopped.contains(targetSurface)) return
            val target = owner ?: engines[targetSurface] ?: qsEngine
            if (node != null) assignAndAttach(targetSurface, target, window, node)
        }
        val ownerNow = rowEngines[row]
        if (ownerNow !== shadeEngine && !isAttached(shadeEngine)) {
            runCatching { shadeEngine.noteUnavailable("shared_with_qs") }
            surfaceRows.remove(IosV3Surface.SHADE)
        }
        if (ownerNow !== qsEngine && !isAttached(qsEngine)) {
            runCatching { qsEngine.noteUnavailable("shared_with_qs") }
            surfaceRows.remove(IosV3Surface.QS)
        }
    }

    /**
     * One surface's attach/reapply pass for HOME/KEYGUARD. A row already owned by this engine and still
     * under the current root is never re-attached or re-hidden; the legacy finder path is used only
     * when discovery cannot name the row.
     */
    private fun attachSurface(
        surface: IosV3Surface,
        engine: IosV3Engine,
        root: ViewGroup,
        anchor: View?
    ) {
        val assigned = canonicalRow(surface)
        if (assigned != null && isUnder(assigned, root)) {
            if (engineAttachedTo(engine, assigned)) {
                recordAssignment(assigned, surface, engine)
                applyRole(assigned, currentRole(assigned) ?: defaultRole(surface))
                return
            }
            val node = adoptableRows(root)
                .firstOrNull { it.row === assigned }
            if (node != null && assignAndAttach(surface, engine, root, node)) return
        } else if (assigned != null) {
            // R43-A: the assigned row left this root. Keep the offscreen renderer and re-home the same
            // engine onto the first adoptable row; with no adoptable row the assignment stays pending
            // (never restore stock on a live row). Only a gone/stopped root tears the renderer down.
            val node = adoptableRows(root).firstOrNull()
            if (node != null) {
                runCatching { engine.releaseForRowAlive("row_gone") }
                IosV3HostLog.release(surface, assigned, engine, "row_gone")
                forgetRow(assigned)
                if (surfaceRows[surface] === assigned) surfaceRows.remove(surface)
                assignAndAttach(surface, engine, root, node)
            }
            rowCaches.remove(root)
            return
        }
        val node = adoptableRows(root).firstOrNull()
        if (node != null && assignAndAttach(surface, engine, root, node)) return
        attachSurfaceLegacy(surface, engine, root, anchor)
    }

    /** Legacy finder fallback: attach through the engine's own anchor finder, then record the row. */
    private fun attachSurfaceLegacy(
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
            result == AttachResult.Attached
        } else {
            false
        }
        val row = runCatching { engine.attachedRow() }.getOrNull()
        if (row != null) {
            recordAssignment(row, surface, engine)
            surfaceRows[surface] = row
            runCatching { engine.attachedBatteryView() }.getOrNull()
                ?.let { anchors[surface] = it }
            if (attachedNow) {
                // R41-C U6: [noteHostCreated] owns the one-create-per-row rule, so a legacy re-attach
                // after a transient release is counted as a reuse instead of being silently dropped.
                noteHostCreated(row, surface, engine)
                seedTint(engine, root)
                StageTrace.clear("v3_host_${surface.name.lowercase()}")
            } else if (applied) {
                // Late vendor icons (Wi-Fi/mobile) can appear after the one-shot attach pass. This is
                // the only path that re-hides, and only when discovery could not name the row.
                rowRehides[row] = (rowRehides[row] ?: 0) + 1
                runCatching { engine.rehideLatePieces() }
            }
        } else {
            surfaceRows.remove(surface)
            if (!attachedNow && !applied) {
                val why = runCatching { engine.snapshot().reason }
                    .getOrNull().orEmpty().ifBlank { "no_attach" }
                StageTrace.stop("v3_host_${surface.name.lowercase()}", why)
            }
        }
    }

    /**
     * Attaches [node]'s row to [engine] exactly once. An engine that already owns this row only gets the
     * role settings; an engine that owns a different live row is never stolen.
     */
    private fun assignAndAttach(
        surface: IosV3Surface,
        engine: IosV3Engine,
        window: ViewGroup,
        node: IosV3BatteryNode
    ): Boolean {
        val row = node.row
        if (churnStopped.contains(surface)) return false
        val ownedSurface = rowAssignments[row]
        val ownedEngine = rowEngines[row]
        if (ownedEngine != null && ownedEngine !== engine) {
            // A row instance already has its one host; never move it to another engine.
            return engineAttachedTo(ownedEngine, row)
        }
        if (engineAttachedTo(engine, row)) {
            recordAssignment(row, ownedSurface ?: surface, engine)
            applyRole(row, currentRole(row) ?: defaultRole(ownedSurface ?: surface))
            return true
        }
        val oldRow = runCatching { engine.attachedRow() }.getOrNull()
        if (oldRow != null && oldRow !== row) {
            if (rowAlive(oldRow)) return false
            // R43-A: the engine stayed on a dead old row; keep its renderer and rehome it onto the
            // discovered node instead of destroying the block.
            runCatching { engine.releaseForRowAlive("row_gone") }
            IosV3HostLog.release(rowAssignments[oldRow] ?: ownedSurface ?: surface, oldRow, engine, "row_gone")
            forgetRow(oldRow)
        }
        val ownerSurface = ownedSurface ?: surface
        val placement = runCatching { current.iosV3Placement(ownerSurface) }
            .getOrDefault(IosV3Placement.NONE)
        val config = runCatching { current.iosV3LayoutConfig(ownerSurface) }
            .getOrDefault(IosV3LayoutConfig())
        val result = runCatching {
            // R43-A: adopt the exact discovery node (row identity), never the battery's parent. A
            // shared discovery node is not a host the engine may take (`node_shared`); fall back to
            // the engine's finder, which resolves the battery-only leaf inside that row (R38 Samsung).
            if (IosV3HostPolicy.isShared(node)) {
                engine.attach(ownerSurface, window, node.view, placement, config)
            } else {
                engine.attachNode(ownerSurface, window, node, placement, config)
            }
        }.getOrNull()
        if (result != AttachResult.Attached) return false
        StageTrace.clear("v3_host_${ownerSurface.name.lowercase()}")
        StageTrace.clear("v3_host_${surface.name.lowercase()}")
        val actualRow = runCatching { engine.attachedRow() }.getOrNull() ?: row
        recordAssignment(actualRow, ownerSurface, engine)
        runCatching { engine.attachedBatteryView() }.getOrNull()
            ?.let { anchors[ownerSurface] = it }
        noteHostCreated(actualRow, ownerSurface, engine)
        seedTint(engine, window)
        return true
    }

    /** The canonical surface engine that is still free for a new row, in the current window order. */
    private fun chooseFreeSurface(shadePresent: Boolean, qsPresent: Boolean): IosV3Surface? {
        val order = if (qsPresent && !shadePresent) {
            listOf(IosV3Surface.QS, IosV3Surface.SHADE)
        } else {
            listOf(IosV3Surface.SHADE, IosV3Surface.QS)
        }
        return order.firstOrNull { surface ->
            if (churnStopped.contains(surface)) return@firstOrNull false
            val engine = engines[surface] ?: return@firstOrNull false
            canonicalRow(surface) == null && !isAttached(engine)
        }
    }

    /** The row the canonical engine for [surface] owns, or null if the surface is free. */
    private fun canonicalRow(surface: IosV3Surface): ViewGroup? {
        for (entry in rowAssignments.entries) {
            if (entry.value == surface && rowEngines[entry.key] === engines[surface]) return entry.key
        }
        return null
    }

    /** One extra engine (QS settings) for a battery row beyond the SHADE/QS pair. */
    private fun ensureExtraEngine(): IosV3Engine? {
        for (engine in extraEngines) {
            val row = runCatching { engine.attachedRow() }.getOrNull()
            if (row == null || rowAssignments[row] == null) return engine
        }
        val created = runCatching { buildEngine(IosV3Surface.QS) }.getOrNull() ?: return null
        val accepted = runCatching { created.start() }.getOrDefault(false)
        if (!accepted) {
            runCatching { created.stop() }
            return null
        }
        extraEngines += created
        return created
    }

    /**
     * R39 hotfix: an extra engine exists only to own one extra live row. Once its row is forgotten or
     * released (a GONE stub filtered out, a vendor row replacement, or a detached row) it must be
     * stopped and dropped: no started extra engine or its gateway subscriber may outlive its row.
     * Canonical engines are untouched and still stop at [stop].
     */
    private fun reapExtraEngines(window: ViewGroup?) {
        if (extraEngines.isEmpty()) return
        val iterator = extraEngines.iterator()
        while (iterator.hasNext()) {
            val engine = iterator.next()
            val row = runCatching { engine.attachedRow() }.getOrNull()
            // R43-A: an extra engine stops only when its row is detached from the tree (or gone),
            // never because it is hidden/0x0. [rowAttached] is the isAttachedToWindow signal: a
            // hidden/0-size row in a live window stays live, while a row left in a detached/replaced
            // window is reaped instead of leaking its engine. A row still under the current shade
            // window is live too, so a fixture window without a real window attachment is not reaped.
            val live = row != null &&
                rowAssignments[row] != null &&
                rowEngines[row] === engine &&
                (rowAttached(row) || (window != null && isUnder(row, window))) &&
                engineAttachedTo(engine, row)
            if (live) continue
            val surface = row?.let { rowAssignments[it] } ?: IosV3Surface.QS
            if (row != null) {
                runCatching { engine.releaseForRowAlive("row_gone") }
                IosV3HostLog.release(surface, row, engine, "row_gone")
                forgetRow(row)
            }
            IosV3HostLog.reap(surface, row, engine)
            runCatching { engine.stop() }
            iterator.remove()
        }
    }

    /**
     * R41-C U6: one host per row instance for the process life. R43-A adds a surface-level ledger so a
     * canonical engine re-homed onto a *new* vendor row with the same engine and renderer is a reuse,
     * not a creation. The first birth or a different engine/renderer is a real creation (counted,
     * logged and guarded by [SurfaceChurnGuard]). Extra engines keep the per-row reuse rule.
     */
    private fun noteHostCreated(row: ViewGroup, surface: IosV3Surface, engine: IosV3Engine) {
        if (churnStopped.contains(surface)) return
        val generation = runCatching { engine.snapshot().creations }.getOrNull()
        val host = runCatching { engine.attachedHostForTest() }.getOrNull()
        val hostRegistered = host != null &&
            runCatching { IosV3HostGate.isHost(host) }.getOrDefault(false)
        val canonical = engines[surface] === engine
        val renderer = runCatching { engine.rendererForTest() }.getOrNull()

        if (canonical) {
            val previous = surfaceHostLedger[surface]
            // Same canonical engine + same renderer + a registered host on a new row = rehome.
            if (previous != null && previous.engine === engine && previous.renderer === renderer &&
                renderer != null && hostRegistered
            ) {
                rowHostCreations[row] = 1
                rowHostOwner[row] = engine
                if (generation != null) rowHostCreationGen[row] = generation
                val reattaches = (surfaceReattaches[surface] ?: 0) + 1
                surfaceReattaches[surface] = reattaches
                surfaceHostLedger[surface] = SurfaceHostLedger(engine, renderer)
                hostReuseLog.once("reuse:${surface.name}:canonical") {
                    L.i(
                        "v3 host reuse: row=${IosV3Identity.of(row)} " +
                            "surface=${surface.name.lowercase()} reattaches=$reattaches " +
                            "pass=$attachPassSeq rowHex=${IosV3HostLog.hex(row)} " +
                            "engine=${IosV3HostLog.hex(engine)}"
                    )
                }
                return
            }
        } else {
            val sameOwner = rowHostOwner[row] === engine
            val sameGeneration = generation != null && rowHostCreationGen[row] == generation
            if (sameOwner && sameGeneration && hostRegistered) {
                rowHostCreations[row] = 1
                val reattaches = (rowReattaches[row] ?: 0) + 1
                rowReattaches[row] = reattaches
                hostReuseLog.once("reuse:${surface.name}:${IosV3Identity.of(row)}") {
                    L.i(
                        "v3 host reuse: row=${IosV3Identity.of(row)} " +
                            "surface=${surface.name.lowercase()} reattaches=$reattaches pass=$attachPassSeq"
                    )
                }
                return
            }
        }

        // R43-A guard: the (limit + 1)th creation is still a real creation, so count and log it
        // first, then stop the surface. The trip is honest about the host that was just born.
        val trip = churnGuard.onCreation(surface)
        IosV3HostCreates.increment()
        val surfaceCreates = (surfaceHostCreates[surface] ?: 0) + 1
        surfaceHostCreates[surface] = surfaceCreates
        rowHostCreations[row] = 1
        rowHostOwner[row] = engine
        if (generation != null) rowHostCreationGen[row] = generation
        if (canonical) surfaceHostLedger[surface] = SurfaceHostLedger(engine, renderer)
        L.i(
            "v3 host create: row=${IosV3Identity.of(row)} " +
                "surface=${surface.name.lowercase()} count=1 pass=$attachPassSeq " +
                "surfaceCreates=$surfaceCreates rowHex=${IosV3HostLog.hex(row)} " +
                "engine=${IosV3HostLog.hex(engine)}"
        )
        if (trip != null) stopSurfaceForChurn(trip)
    }

    /**
     * R43-A: stops one churned surface with the same FULL teardown as the vendor_fight path. The
     * canonical engine is stopped (not merely released), so `engine.stop()` runs
     * `detachAttachmentNow` -> `hider.restoreAll()` and `hide.deactivate()`, restoring the row's
     * ignored slots and leaf visibility and stopping the state source. Releasing the hold alone
     * (`releaseForRowAlive`) leaves the hidden leaves GONE, which is why the stop must be a teardown.
     * QS-owned extra engines are stopped with a QS stop; every later attach pass skips the surface.
     */
    private fun stopSurfaceForChurn(trip: SurfaceChurnGuard.Trip) {
        val surface = trip.surface
        if (!churnStopped.add(surface)) return
        L.i(
            "v3 surface_churn_stop: surface=${surface.name.lowercase()} " +
                "creates=${trip.creates} windowMs=${trip.windowMs}"
        )
        // Extras are QS-labeled: a QS stop stops every extra; a SHADE stop leaves QS extras alone.
        if (surface == IosV3Surface.QS) {
            val iterator = extraEngines.iterator()
            while (iterator.hasNext()) {
                val extra = iterator.next()
                val row = runCatching { extra.attachedRow() }.getOrNull()
                if (row != null) {
                    IosV3HostLog.release(surface, row, extra, "surface_churn")
                    forgetRow(row)
                }
                IosV3HostLog.reap(surface, row, extra)
                runCatching { extra.stop() }
                iterator.remove()
            }
        }
        val engine = engines[surface] ?: return
        val owned = rowAssignments.entries
            .filter { rowEngines[it.key] === engine }
            .map { it.key }
        for (row in owned) {
            IosV3HostLog.release(surface, row, engine, "surface_churn")
            forgetRow(row)
        }
        surfaceRows.remove(surface)
        runCatching { engine.stop() }
        publishSurfaces()
    }

    /** R43-A test seam: runs exactly the production guard + stop path for one creation. */
    @Synchronized
    internal fun noteSurfaceCreationForTest(surface: IosV3Surface) {
        churnGuard.onCreation(surface)?.let { stopSurfaceForChurn(it) }
    }

    /** Binds a row to its one engine; canonical surfaces also keep [surfaceRows] current. */
    private fun recordAssignment(row: ViewGroup, surface: IosV3Surface, engine: IosV3Engine) {
        rowAssignments[row] = surface
        rowEngines[row] = engine
        if (engines[surface] === engine) surfaceRows[surface] = row
    }

    /**
     * Drops the assignment/role for a row. R41-C U6: the per-row host ledger is weak-keyed, so it does
     * not need (and must not use) a liveness condition here — a row momentarily unparented and re-added
     * keeps its one-host history, and a row that is truly gone ages out of the weak map with its key.
     */
    private fun forgetRow(row: ViewGroup) {
        rowAssignments.remove(row)
        rowEngines.remove(row)
        rowRoles.remove(row)
        rowEvidence.remove(row)
        seenShadeRows.remove(row)
    }

    /**
     * Releases one surface's host and forgets the rows that engine owned. R41-C U6: when an owned row
     * is still attached to the window (a root flicker or shade re-share), the engine only drops its
     * attachment bookkeeping while keeping the offscreen renderer; the HostGate host itself is still
     * unregistered and its stock children/margins restored, so a forgotten row cannot stay a host. A
     * detached row keeps the full [releaseAttachment]. Either way the weak ledger survives, so the next
     * attach on the same row reuses the renderer instead of reporting a second creation.
     */
    private fun releaseSurface(surface: IosV3Surface, engine: IosV3Engine, reason: String) {
        val owned = rowAssignments.entries
            .filter { rowEngines[it.key] === engine }
            .map { it.key }
        if (owned.any { rowAttached(it) }) {
            runCatching { engine.releaseForRowAlive(reason) }
        } else {
            runCatching { engine.releaseAttachment(reason) }
        }
        for (row in owned) {
            IosV3HostLog.release(surface, row, engine, reason)
            forgetRow(row)
        }
        surfaceRows.remove(surface)
    }

    private fun engineAttachedTo(engine: IosV3Engine?, row: ViewGroup): Boolean =
        engine != null && runCatching { engine.attachedRow() }.getOrNull() === row

    private fun rowAlive(row: View): Boolean =
        runCatching { row.isAttachedToWindow || row.parent != null }.getOrDefault(false)

    /** A row genuinely in a live window; a detached row never keeps its host Entry across a release. */
    private fun rowAttached(row: View): Boolean =
        runCatching { row.isAttachedToWindow }.getOrDefault(false)

    private fun isShadeSurface(surface: IosV3Surface?): Boolean =
        surface == IosV3Surface.SHADE || surface == IosV3Surface.QS

    private fun defaultRole(surface: IosV3Surface): String = when (surface) {
        IosV3Surface.HOME -> "home"
        IosV3Surface.KEYGUARD -> "keyguard"
        else -> "pending"
    }

    private fun unavailableReason(surface: IosV3Surface): String =
        if (surface == IosV3Surface.SHADE) "no_shade_battery" else "no_battery_row"

    private fun isAttached(engine: IosV3Engine): Boolean =
        runCatching { engine.snapshot().attached }.getOrDefault(false)

    /**
     * R34 A3: returns the rows for [root], reusing the last discovery when the root's identity, shape,
     * birth generation and age are unchanged. The check reads only the root's direct children and the
     * discovered rows' boxes - never the full tree - so an unchanged attach pass costs no walk. The
     * time backstop self-heals a birth event that was missed.
     */
    private fun rowsFor(root: ViewGroup): List<IosV3BatteryNode> {
        // The cache value no longer holds its key, so drop entries for other roots that have detached.
        // Keep the current root's entry even if a test fixture is not attached; pruning is a leak fix.
        val stale = rowCaches.entries.iterator()
        while (stale.hasNext()) {
            val entry = stale.next()
            if (entry.key !== root && !entry.key.isAttachedToWindow) stale.remove()
        }
        val cached = rowCaches[root]
        if (cached != null && rowCacheMatches(cached, root)) {
            rowCacheHitCount++
            return cached.rows
        }
        rowWalkCount++
        val rows = IosV3RowDiscovery.rows(root)
        rowCaches[root] = RowCache(
            directChildIds(root),
            rowSignature(rows),
            rows,
            IosV3Status.rowGeneration,
            SystemClock.uptimeMillis()
        )
        return rows
    }

    /**
     * R39 hotfix (C6): discovered rows that may become a host. A row under a GONE ancestor is a dead
     * vendor stub and is never adopted; INVISIBLE/0x0 rows stay adoptable (R38-A frozen trees). This
     * filter runs before any assignment or extra-engine creation.
     */
    private fun adoptableRows(root: ViewGroup): List<IosV3BatteryNode> =
        runCatching {
            // R42: the ink-plausibility guard is a host *base* rule for Duo; this list is an iOS row
            // inventory, so keep base adoption and let ranked/locate enforce the guard on a host pick.
            HostLocator.adoptable(rowsFor(root), root, requirePlausibleInk = false).map { it.node }
        }.getOrDefault(emptyList())

    private fun rowCacheMatches(cache: RowCache, root: ViewGroup): Boolean {
        if (cache.generation != IosV3Status.rowGeneration) return false
        if (SystemClock.uptimeMillis() - cache.atMs > ROW_CACHE_TTL_MS) return false
        if (root.childCount != cache.directChildren.size) return false
        for (index in cache.directChildren.indices) {
            val child = root.getChildAt(index) ?: return false
            val identity = System.identityHashCode(child).toLong()
            val grandChildren = (child as? ViewGroup)?.childCount ?: 0
            if (identity * 31 + grandChildren != cache.directChildren[index]) return false
        }
        if (rowSignature(cache.rows) != cache.rowSignature) return false
        for (node in cache.rows) {
            if (!isUnder(node.row, root)) return false
        }
        return true
    }

    /** Direct-child identity plus its own child count, so a nested birth invalidates cheaply. */
    private fun directChildIds(root: ViewGroup): List<Long> {
        val ids = ArrayList<Long>(root.childCount)
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            val identity = child?.let { System.identityHashCode(it).toLong() } ?: 0L
            val grandChildren = (child as? ViewGroup)?.childCount ?: 0
            ids += identity * 31 + grandChildren
        }
        return ids
    }

    private fun rowSignature(rows: List<IosV3BatteryNode>): Long {
        var hash = 1L
        for (node in rows) {
            hash = hash * 31 + System.identityHashCode(node.row)
            hash = hash * 31 + node.row.childCount
            hash = hash * 31 + node.row.width
            hash = hash * 31 + node.row.height
            hash = hash * 31 + System.identityHashCode(node.view)
            hash = hash * 31 + node.view.width
            hash = hash * 31 + node.view.height
        }
        return hash
    }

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
        DuoProbe.noteEntry("ios", "onPanelState")
        if (!started) return
        runCatching { learnRoles(qsExpanded, notificationExpanded) }
    }

    private fun learnRoles(qsExpanded: Boolean, notificationExpanded: Boolean) {
        val qs = qsExpanded
        val shade = notificationExpanded && !qs
        val keyguardShowing = runCatching { keyguardLockedProvider() }.getOrDefault(false)
        val shadeRows = assignedShadeRows()
        val keyguardRow = assignedRow(IosV3Surface.KEYGUARD)
        val homeRow = assignedRow(IosV3Surface.HOME)

        val roles = java.util.IdentityHashMap<View, String>()
        val evidence = java.util.IdentityHashMap<View, String>()

        if (keyguardRow != null && visible(keyguardRow) && (keyguardShowing || (!qs && !shade))) {
            roles[keyguardRow] = "keyguard"
            evidence[keyguardRow] = evidenceText(keyguardShowing, qs, shade, true)
        }

        // A single row is shared by construction; the attach pass owns the decision ([IosV3Status]).
        // The role is keyed by row identity, so a change never moves the host between rows.
        val shared = IosV3Status.sharedShadeQs
        if (shared) {
            val sharedRow = shadeRows.firstOrNull()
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

        for (entry in rowAssignments.entries.toList()) {
            val row = entry.key
            val surface = entry.value
            val fallback = defaultRole(surface)
            val role = roles[row] ?: currentRole(row) ?: fallback
            val ev = evidence[row] ?: if (role == "pending") {
                "not_shown"
            } else {
                evidenceText(keyguardShowing, qs, shade, visible(row))
            }
            applyRole(row, role)
            if (surface != IosV3Surface.HOME) updateRole(row, role, ev)
        }
    }

    /** Every row currently assigned to the shade/QS window, canonical surfaces first. */
    private fun assignedShadeRows(): List<ViewGroup> {
        val out = ArrayList<ViewGroup>(4)
        fun add(row: ViewGroup?) {
            if (row == null) return
            val surface = rowAssignments[row] ?: return
            if (!isShadeSurface(surface)) return
            if (out.any { it === row }) return
            out += row
        }
        add(surfaceRows[IosV3Surface.SHADE])
        add(surfaceRows[IosV3Surface.QS])
        for (entry in rowAssignments.entries) add(entry.key)
        return out
    }

    /** The row the canonical engine for [surface] owns (HOME/KEYGUARD included). */
    private fun assignedRow(surface: IosV3Surface): ViewGroup? {
        surfaceRows[surface]?.let { row ->
            if (rowAssignments[row] == surface) return row
        }
        for (entry in rowAssignments.entries) {
            if (entry.value == surface && rowEngines[entry.key] === engines[surface]) return entry.key
        }
        return null
    }

    /** Pending rows are reported once, at attach time, before any panel evidence exists. */
    private fun logPendingRoles() {
        if (IosV3Status.sharedShadeQs) {
            // One row serves both surfaces: log it once as the QS role, locked to the shared evidence.
            assignedShadeRows().firstOrNull()?.let { row ->
                updateRole(row, "qs", SHARED_SHADE_QS)
            }
            return
        }
        for (row in assignedShadeRows()) {
            if (currentRole(row) == null) updateRole(row, "pending", "not_shown")
        }
    }

    /**
     * Applies the role's placement/config to the engine that actually holds [row]. Pending uses QS
     * settings, the same default the row starts with. This only re-places the existing host: it never
     * attaches, releases, hides or moves it.
     */
    private fun applyRole(row: ViewGroup, role: String) {
        val engine = rowEngines[row] ?: return
        if (!engineAttachedTo(engine, row)) return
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
        val root = runCatching { engine.attachedRootView() }.getOrNull() as? ViewGroup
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
            // A shared row is traced through the engine that actually owns it (QS on a fresh start,
            // the surviving owner if the pair collapsed to one row).
            val engine = if (surface == IosV3Surface.SHADE && IosV3Status.sharedShadeQs) {
                sharedOwnerEngine() ?: engines[IosV3Surface.QS]
            } else {
                engines[surface]
            } ?: return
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

    /** The engine that owns the one shared shade/QS row, or null when no row is assigned. */
    private fun sharedOwnerEngine(): IosV3Engine? {
        val row = assignedShadeRows().firstOrNull() ?: return null
        return rowEngines[row]
    }

    /** Test seam: the engine that owns [surface] while the runtime is started. */
    internal fun engineForTest(surface: IosV3Surface): IosV3Engine? = engines[surface]

    /** Test seam: settings-diff placement applies for [surface] (attach passes excluded). */
    internal fun settingsAppliesForTest(surface: IosV3Surface): Int = settingsApplies[surface] ?: 0

    /** Test seam: the surface role a row was assigned once at discovery. */
    internal fun assignedSurfaceForTest(row: ViewGroup): IosV3Surface? = rowAssignments[row]

    /** Test seam: the actual engine (canonical or extra) that owns [row]. */
    internal fun engineForRowForTest(row: ViewGroup): IosV3Engine? = rowEngines[row]

    /** Test seam: hosts created for [row]; must stay 1 for the row's session. */
    internal fun hostCreationsForTest(row: ViewGroup): Int = rowHostCreations[row] ?: 0

    /** Test seam: reattaches after the first host creation for [row]. */
    internal fun reattachesForTest(row: ViewGroup): Int = rowReattaches[row] ?: 0

    /** Test seam: late-piece re-hides the runtime asked for on [row]. */
    internal fun rehidesForTest(row: ViewGroup): Int = rowRehides[row] ?: 0

    /** Test seam: per-row engines created beyond SHADE/QS. */
    internal fun extraEngineCountForTest(): Int = extraEngines.size

    /** Test seam: real `IosV3RowDiscovery.rows` calls made by this runtime. */
    internal fun rowWalkCountForTest(): Int = rowWalkCount

    /** Test seam: attach passes that reused a cached row list. */
    internal fun rowCacheHitCountForTest(): Int = rowCacheHitCount

    /** Test seam: clears the row walk/cache-hit counters and the discovery walk counter. */
    internal fun resetRowWalkCountsForTest() {
        rowWalkCount = 0
        rowCacheHitCount = 0
        IosV3RowDiscovery.resetWalkCountForTest()
    }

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
        // R31f/R31h: when the shade and QS headers are one row, whichever engine owns that row serves
        // both surfaces. Publish the missing one from the same snapshot as shared/attached, so the
        // verdict never reads the shared surface as `na`/unmeasured. A failed owner keeps its refusal.
        if (IosV3Status.sharedShadeQs) {
            val owner = runCatching { sharedOwnerEngine()?.snapshot() }.getOrNull()
            if (owner != null && owner.attached) {
                if (published["shade"]?.attached != true) {
                    published["shade"] = owner.toSurfaceStatus(reason = "shared_with_qs")
                }
                if (published["qs"]?.attached != true) {
                    published["qs"] = owner.toSurfaceStatus(reason = "shared_with_qs")
                }
            }
        }
        IosV3Status.publish(published)
    }

    private fun IosV3EngineSnapshot.toSurfaceStatus(reason: String): IosV3SurfaceStatus =
        IosV3SurfaceStatus(
            attached = attached,
            reason = reason,
            creations = creations,
            hideRoutes = hideRoutes,
            hideFailures = hideFailures,
            tintSource = tintSource,
            proof = proof
        )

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
        // R38 item 2: the battery's own row clock wins for the no-ink size; the surface clock above
        // stays the fallback. This also finds GONE/0x0 TextViews (Samsung QSClock/
        // QSClockIndicatorView, Xiaomi MiuiClock and AOSP Clock are TextView subclasses).
        rowClockViewProvider = { row ->
            clockId.takeIf { it != 0 }?.let { id ->
                runCatching { row.findViewById<TextView>(id) }.getOrNull()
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
        },
        // R39-KG item 1: the clock owner home seeds and a no-ink/no-clock surface reuses.
        clockSizeProvider = { clockSizeOwner },
        clockSizeSink = { size, surface ->
            clockSizeOwner = IosV3SizeShare.publishClock(clockSizeOwner, size, surface)
        }
    )

    private fun seedTint(engine: IosV3Engine, root: View) {
        val tint = runCatching {
            BarTint.readSurfaceTint(root).takeIf { it != 0 } ?: BarTint.fgColor(context)
        }.getOrNull() ?: return
        runCatching { engine.setTint(tint) }
    }

    /**
     * The hide action: reports itself available so the engine's hide pass is not failed by a missing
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
        /** R34 A3 fix 1: the row-cache backstop when a birth event was missed (5 s). */
        const val ROW_CACHE_TTL_MS = 5_000L
        val SURFACES = listOf(
            IosV3Surface.HOME,
            IosV3Surface.KEYGUARD,
            IosV3Surface.SHADE,
            IosV3Surface.QS
        )
    }
}
