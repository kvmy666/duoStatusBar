package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeRuntime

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
    private val clockId: Int
) : ModeRuntime {

    override val mode: Mode = Mode.IOS

    private var current: ModuleSettings =
        runCatching { settings() }.getOrNull() ?: ModuleSettings.DEFAULT

    private var engines: Map<IosV3Surface, IosV3Engine> = emptyMap()
    /** R30 fix 4.2: the battery node adopted per surface, re-used after our hide makes it 0x0/GONE. */
    private val anchors: MutableMap<IosV3Surface, View> = HashMap()
    private var removal: (() -> Unit)? = null
    private var started: Boolean = false

    @Synchronized
    override fun start() {
        if (started) return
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
        current = runCatching { settings() }.getOrNull() ?: current
        applySettingsInternal(current)
        attachPass()
        refreshTints()
    }

    @Synchronized
    override fun stop() {
        for (engine in engines.values) runCatching { engine.stop() }
        // Publish the stopped state before dropping the engines so the last status is not a stale attach.
        publishSurfaces()
        engines = emptyMap()
        anchors.clear()
        removal?.invoke()
        removal = null
        started = false
        IosV3Status.reset()
    }

    /** Attaches one block per surface that has a root; a QS root under the shade is never duplicated. */
    @Synchronized
    fun attachPass() {
        if (!started) return
        try {
            // The SHADE engine is processed before QS below; its attached row is the only row a QS root
            // may not duplicate. A QS root that merely sits under the shade still attaches its own row.
            val shadeEngine = engines[IosV3Surface.SHADE]
            for (surface in SURFACES) {
                val engine = engines[surface] ?: continue
                val root = runCatching { rootFor(surface) }.getOrNull()
                if (root == null) {
                    when (surface) {
                        IosV3Surface.SHADE -> runCatching { engine.noteUnavailable("no_shade_battery") }
                        IosV3Surface.QS -> runCatching { engine.noteUnavailable("no_battery_row") }
                        else -> Unit
                    }
                    continue
                }
                if (surface == IosV3Surface.QS) {
                    val shadeRootView = runCatching { shadeEngine?.attachedRootView() }.getOrNull()
                    if (shadeRootView != null && shadeRootView === root) {
                        // R30 fix 4: only a genuinely identical root identity is one shared row; two
                        // structurally distinct headers each keep their own block.
                        L.i(
                            "v3 shared_row_proven: surface=qs header=${IosV3Identity.of(root)} " +
                                "root=${IosV3Identity.of(shadeRootView)}"
                        )
                        runCatching { engine.noteUnavailable("shared_row_proven") }
                        continue
                    }
                }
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
                // R29: seed the tint only on the pass that actually attached a block. An already
                // attached pass is a no-op here; BarTint's settled listener is the tint update path.
                if (attachedNow) seedTint(engine, root)
            }
        } catch (_: Throwable) {
        } finally {
            publishSurfaces()
        }
    }

    /** R29 live settings: update the percent-inside choice and re-place every attached block. */
    @Synchronized
    fun applySettings(settings: ModuleSettings) {
        current = settings
        if (!started) return
        applySettingsInternal(settings)
    }

    private fun applySettingsInternal(settings: ModuleSettings) {
        for (engine in engines.values) {
            runCatching { engine.setPercentInside(settings.iosPercentInside) }
        }
        attachPass()
    }

    /** Re-reads each surface's stock tint and forwards it to its engine; guarded and non-creating. */
    @Synchronized
    fun refreshTints() {
        if (!started) return
        for (surface in SURFACES) {
            val engine = engines[surface] ?: continue
            val root = runCatching { rootFor(surface) }.getOrNull() ?: continue
            seedTint(engine, root)
        }
    }

    /** Test seam: the engine that owns [surface] while the runtime is started. */
    internal fun engineForTest(surface: IosV3Surface): IosV3Engine? = engines[surface]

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
        stockHeightProvider = { null },
        percentInside = current.iosPercentInside,
        systemUiClassLoader = classLoader,
        userListProvider = { null },
        hideUserValue = { null },
        hideFactory = { _ -> NoOpHideController },
        familyProvider = family,
        capabilityGate = { familyToken -> IosV3Capabilities.enabled(familyToken, override = beta()) },
        beta = beta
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
