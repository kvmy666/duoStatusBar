package io.github.kvmy666.duostatusbar.hook.v3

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
    private val onPathFailure: (String) -> Unit = {}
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
     * Attaches one block per row. R31 fix 2/3/4: each surface resolves its root once and reuses it while
     * the root is alive; shade and QS that resolve to the same row attach the QS engine only, and any
     * row already claimed by another surface is never given a second block.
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
                    continue
                }
                roots[surface] = root
            }
            val qsRoot = roots[IosV3Surface.QS]
            val shadeRoot = roots[IosV3Surface.SHADE]
            val keyguardRoot = roots[IosV3Surface.KEYGUARD]
            // R31 fix 3: shade and QS are one header when their structural identity chain matches.
            val sharedShadeQs = qsRoot != null && shadeRoot != null &&
                IosV3QuickQsLocator.identity(qsRoot) == IosV3QuickQsLocator.identity(shadeRoot)
            val shadeSharedWithKeyguard = shadeRoot != null && keyguardRoot != null &&
                IosV3QuickQsLocator.identity(shadeRoot) ==
                IosV3QuickQsLocator.identity(keyguardRoot)
            IosV3Status.sharedShadeQs = sharedShadeQs
            if (sharedShadeQs) {
                sharedLog.once("shade+qs") {
                    L.i(
                        "v3 header: surface=shade shared=shade+qs " +
                            "header=${IosV3QuickQsLocator.identity(qsRoot)} settings=qs"
                    )
                }
            }
            // R31 fix 2/3: one block per row, ever. HOME -> KEYGUARD -> SHADE -> QS order. A root
            // identity and the real battery row identity are both claimed; a surface that loses either
            // claim releases a block an earlier pass left behind.
            val claimed = HashMap<String, IosV3Surface>(SURFACES.size)
            val claimedRows = HashMap<String, IosV3Surface>(SURFACES.size)
            for (surface in SURFACES) {
                val engine = engines[surface] ?: continue
                val root = roots[surface]
                if (root == null) {
                    when (surface) {
                        IosV3Surface.SHADE -> runCatching { engine.noteUnavailable("no_shade_battery") }
                        IosV3Surface.QS -> runCatching { engine.noteUnavailable("no_battery_row") }
                        else -> Unit
                    }
                    continue
                }
                if (surface == IosV3Surface.SHADE && sharedShadeQs) {
                    // The QS engine owns the shared row with QS settings; a shade block from an earlier
                    // pass must be removed, not merely skipped.
                    releaseIfAttached(engine, "shared_with_qs")
                    runCatching { engine.noteUnavailable("shared_with_qs") }
                    continue
                }
                if (surface == IosV3Surface.SHADE && shadeSharedWithKeyguard) {
                    releaseIfAttached(engine, "shared_with_keyguard")
                    runCatching { engine.noteUnavailable("shared_with_keyguard") }
                    continue
                }
                val identity = IosV3QuickQsLocator.identity(root)
                val claimedBy = claimed[identity]
                if (claimedBy != null && claimedBy != surface) {
                    val reason = "shared_with_${claimedBy.name.lowercase()}"
                    releaseIfAttached(engine, reason)
                    runCatching { engine.noteUnavailable(reason) }
                    continue
                }
                claimed[identity] = surface
                attachSurface(surface, engine, root)
                // R31 review R3: two different header roots can still hold the same battery row. The
                // first surface keeps the block; the second releases the one it just created.
                val rowIdentity = runCatching { engine.attachedRowIdentity() }.getOrNull() ?: continue
                val rowOwner = claimedRows[rowIdentity]
                if (rowOwner != null && rowOwner != surface) {
                    val reason = "shared_with_${rowOwner.name.lowercase()}"
                    runCatching { engine.releaseAttachment(reason) }
                    runCatching { engine.noteUnavailable(reason) }
                } else {
                    claimedRows[rowIdentity] = surface
                }
            }
        } catch (_: Throwable) {
            runCatching { onPathFailure("attach_pass_throw") }
        } finally {
            publishSurfaces()
        }
    }

    /** One surface's attach/reapply pass; a cached root that is still alive is reused. */
    private fun attachSurface(surface: IosV3Surface, engine: IosV3Engine, root: ViewGroup) {
        val placement = runCatching { current.iosV3Placement(surface) }
            .getOrDefault(IosV3Placement.NONE)
        val config = runCatching { current.iosV3LayoutConfig(surface) }
            .getOrDefault(IosV3LayoutConfig())
        val applied = runCatching { engine.applyLayout(root, placement, config) }
            .getOrDefault(false)
        val attachedNow = if (!applied) {
            val anchor = anchors[surface]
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
        // R29: seed the tint only on the pass that actually attached a block.
        if (attachedNow) seedTint(engine, root)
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
        val SURFACES = listOf(
            IosV3Surface.HOME,
            IosV3Surface.KEYGUARD,
            IosV3Surface.SHADE,
            IosV3Surface.QS
        )
    }
}
