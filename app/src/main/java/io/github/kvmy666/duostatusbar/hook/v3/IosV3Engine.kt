package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.IosMapping
import io.github.kvmy666.duostatusbar.hook.LogOnce
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * The hide action the engine drives. The production adapter ([XposedIosV3HideController]) wraps the
 * in-memory `icon_blacklist` augmenter; tests use a recording fake so no Xposed hook is installed.
 */
internal interface IosV3HideController {
    val available: Boolean
    fun activate(plan: IosV3HidePlan)
    fun deactivate()
}

/**
 * Production hide action: one blacklist augmenter, created only when the engine starts in iOS mode.
 * Constructing it installs the vendor hook, so it is never built while iOS mode is inactive.
 */
internal class XposedIosV3HideController(
    classLoader: ClassLoader,
    userValue: () -> String?
) : IosV3HideController {

    private val augmenter = IosV3BlacklistAugmenter(classLoader, userValue)

    override val available: Boolean get() = augmenter.available

    override fun activate(plan: IosV3HidePlan) = augmenter.activate(plan)

    override fun deactivate() = augmenter.deactivate()
}

/** One immutable view of the engine for the app/report; no listener or view is exposed. */
internal data class IosV3EngineSnapshot(
    val active: Boolean,
    val surface: IosV3Surface,
    val sizeSource: IosV3SizeSource,
    val pieces: Int,
    val hideAvailable: Boolean,
    val hideActive: Boolean,
    val attached: Boolean,
    /** R31g: the adopted stock battery is registered as the draw host (no inserted block). */
    val host: Boolean = false,
    /** R31g: the host measured/lays out at the block size with its stock end edge preserved. */
    val hostProven: Boolean = false,
    val reason: String,
    /** R29: the number of blocks this engine created, surfaced to the diagnostics verdict. */
    val creations: Int,
    /** R29: the engine's last hide routes, keyed by piece (`battery`/`wifi`/`mobile`/`data`). */
    val hideRoutes: Map<String, String> = emptyMap(),
    /** R29: every named hide refusal from the last pass, so the verdict can fail honestly. */
    val hideFailures: List<String> = emptyList(),
    /** R29: where the block's tint came from (`seed`/`receiver`/`none`). */
    val tintSource: String = "none",
    /** R29: the engine's last proof verdict (`ok`, `pending:<reason>`, `failed:<reason>` or `unavailable`). */
    val proof: String = "unavailable"
)

/**
 * One immutable trace read of the live engine state, taken under the engine lock exactly once.
 * The runtime maps this to [io.github.kvmy666.duostatusbar.hook.v3.trace.PullTrace.frame] while the
 * developer pull-trace switch is on, so the trace never touches the engine fields directly.
 */
internal data class IosV3TraceSnapshot(
    val blockVisible: Boolean,
    val blockAlpha: Float,
    val blockBounds: String,
    val heldVisibleDescendants: Int,
    val ignoredSlots: String,
    /** The pieces the block's own state draws, `sig,wifi,bat` order (`-` before any state). */
    val pieces: String,
    val creations: Int,
    val reasserts: Int,
    /** The attached row's width, or `-1` when no row is attached. */
    val rowWidth: Int,
    /** The attached header root's own alpha, or `-1` when unknown. */
    val headerAlpha: Float,
    /** Alpha product from the block's parent up to the attached root, or `-1` when unknown. */
    val ancestorAlpha: Float
)

/**
 * The observable row geometry of one real attach: the row width before the block was adopted/held,
 * the width after the layout, and whether the block stayed inside the row. Pure and read-only so both
 * the engine log and the real-layout harness assert the same numbers.
 */
internal data class IosV3RowCheck(
    val rowWidthBefore: Int,
    val rowWidthAfter: Int,
    val blockWidth: Int,
    val inside: Boolean,
    /** `|block end - stock battery end|` in px, or `-1` when either edge is unknown. */
    val endEdgeDelta: Int = -1,
    /** False when the probe ran before the block had a real measured box. */
    val measured: Boolean = true
) {
    fun line(surface: IosV3Surface): String =
        "v3 row: surface=${surface.name.lowercase()} rowWidthBefore=$rowWidthBefore " +
            "rowWidthAfter=$rowWidthAfter blockWidth=$blockWidth " +
            "inside=${if (inside) "yes" else "no"} endEdgeDelta=${endEdgeDelta}px" +
            if (measured) "" else " measured=false"
}

/** Reads the real laid-out bounds without mutating the tree (called once per attach). */
internal object IosV3RowProof {
    fun check(
        row: ViewGroup,
        block: View,
        rowWidthBefore: Int,
        stockEnd: Int? = null
    ): IosV3RowCheck {
        val rowWidthAfter = row.width
        val blockWidth = block.width
        // R31f fix 2: a zero-size block is not "inside"; the probe says measured=false instead.
        val measured = block.width > 0 && block.height > 0
        // R31f fix 2: the end translation is part of the visual box the owner measures.
        val visualLeft = block.left + block.translationX
        val visualRight = block.right + block.translationX
        val inside = measured && visualLeft >= 0f && visualRight <= rowWidthAfter &&
            block.top >= 0 && block.bottom <= row.height
        return IosV3RowCheck(
            rowWidthBefore,
            rowWidthAfter,
            blockWidth,
            inside,
            if (measured) endEdgeDelta(block, stockEnd) else -1,
            measured
        )
    }

    /**
     * The view's end edge in window coordinates, or null when it has no measured width. A live view is
     * read with `getLocationInWindow` (so the row's real placement and the block's end translation
     * count); an in-process test view that is not attached falls back to the parent-chain left offset.
     */
    fun endInWindow(view: View): Int? {
        if (view.width <= 0) return null
        return runCatching {
            if (view.isAttachedToWindow) {
                val location = IntArray(2)
                view.getLocationInWindow(location)
                location[0] + view.width
            } else {
                var x = 0f
                var node: View? = view
                while (node != null) {
                    x += node.left + node.translationX
                    node = node.parent as? View
                }
                (x + view.width).toInt()
            }
        }.getOrNull()
    }

    /** `|block end - stock end|`, or `-1` when the stock end was not captured. */
    fun endEdgeDelta(block: View, stockEnd: Int?): Int {
        if (stockEnd == null || stockEnd < 0) return -1
        val blockEnd = endInWindow(block) ?: return -1
        return abs(blockEnd - stockEnd)
    }
}

/** Closed outcome of an [IosV3Engine.attach] call. */
internal sealed class AttachResult {
    data object Attached : AttachResult()
    data class Refused(val reason: String) : AttachResult()
}

/**
 * [ModeRuntime] adapter so R28 can register `ModeFactory { reg -> IosV3ModeRuntime(engine, reg) }`
 * without touching the engine. The engine's own `start()` reports assembly via a boolean; a refused
 * start is surfaced as [IllegalStateException] so [ModeKey] records `factory_threw` and stays OFF.
 */
internal class IosV3ModeRuntime(
    private val engine: IosV3Engine,
    private val registry: ActiveRegistry
) : ModeRuntime {

    override val mode: Mode = Mode.IOS

    private var removal: (() -> Unit)? = null

    override fun start() {
        if (!engine.start()) throw IllegalStateException("v3 refused")
        removal = registry.register("ios-engine")
    }

    override fun stop() {
        runCatching { engine.stop() }
        removal?.invoke()
        removal = null
    }
}

/**
 * Assembles the iOS v3 runtime: one [IosV3StateSource], one [IosV3SizeResolver], one
 * [IosV3PlacementApplier], the hide controller and (lazily) one [IosBlockView] per surface.
 *
 * `start()` assembles only while [ModeKeyController] is in [Mode.IOS]; in any other mode it records a
 * single refusal line and returns false without throwing into System UI. The runtime is not registered
 * as a `ModeRuntime` here: R28 wraps it, because `ModeRuntime.start()` returns Unit while this
 * `start()` reports whether it assembled.
 *
 * The state listener projects a pushed state, resolves the ink size once through
 * [IosV3SizeResolver], measures [IosBlockGeometry] and updates the one view; it never polls and never
 * schedules frames. The hide plan is activated only when [surfaceProver] proves the block on every
 * surface that owns those slots; otherwise stock icons stay and the plan is recorded inactive.
 *
 * `attach()` refuses until R28 measures the vendor attach point. Its future contract: create exactly
 * one block at the stock battery's birth as its sibling on that surface, reuse the size pinned for the
 * main bar (only this bar's height caps it), and never reparent or resize it afterwards.
 *
 * UNVERIFIED: attach points, blacklist honour, keyguard/shade/QS surfaces and iPhone pixel parity.
 */
internal class IosV3Engine(
    context: Context,
    private val systemUiPackage: String,
    private val surface: IosV3Surface = IosV3Surface.HOME,
    private val gatewayFactory: () -> IosV3Gateway = { AndroidIosV3Gateway(context) },
    private val surfaceProver: () -> Boolean = { false },
    private val clockViewProvider: () -> TextView? = { null },
    private val barRootProvider: () -> View? = { null },
    private val stockHeightProvider: () -> Int? = { null },
    private var percentInside: Boolean = false,
    private val lowThreshold: Int = IosMapping.FALLBACK_LOW_THRESHOLD,
    private val systemUiClassLoader: ClassLoader = context.classLoader,
    private val userListProvider: () -> Set<String>? = { null },
    private val hideUserValue: () -> String? = { null },
    private val hideFactory: (ClassLoader) -> IosV3HideController = {
        XposedIosV3HideController(it) { hideUserValue() }
    },
    private val familyProvider: () -> String = { "unknown" },
    private val capabilityGate: (String) -> Boolean = { IosV3Capabilities.enabled(it) },
    /** R29: copied into the proof so a dump says whether the v3 beta opt-in produced this run. */
    private val beta: () -> Boolean = { false },
    /**
     * R31 fix 5: one size owner. A non-HOME surface reuses the owner's size when present; otherwise it
     * resolves its own stock ink. Production wires these to the shared per-process holder.
     */
    private val sizeOwnerProvider: () -> IosV3Size? = { null },
    private val sizeOwnerSink: (IosV3Size, IosV3Surface) -> Unit = { _, _ -> },
    /** Test seam: production leaves this null and the hider posts on the UI thread. */
    private val proofPost: ((View, Runnable) -> Unit)? = null
) {

    private val appContext: Context = context.applicationContext ?: context
    private val refusalOnce = LogOnce()
    private val attachOnce = LogOnce()
    private val proofOnce = LogOnce()
    private val holdLatchOnce = LogOnce()

    /**
     * Test seam: a direct executor makes the source dispatch synchronously. Production leaves this
     * null and the source posts on the main looper.
     */
    internal var stateExecutor: Executor? = null

    private var source: IosV3StateSource? = null
    private var sourceHandle: IosV3StateSource.Handle? = null
    private var resolver: IosV3SizeResolver? = null
    private var applier: IosV3PlacementApplier? = null
    private var hide: IosV3HideController? = null
    private var view: IosBlockView? = null
    private var hider: IosV3ViewHider? = null
    private var rowWatcher: IosV3RowWatcher? = null
    private var tintReceiver: IosV3TintReceiver? = null

    private var layoutConfig: IosV3LayoutConfig = IosV3LayoutConfig()
    private var lastState: IosV3BlockState? = null
    private var lastMetrics: IosV3Metrics? = null
    private var selectedSize: IosV3Size = IosV3Size(IosV3SizeSource.NONE, 0f, "none")
    private var lastFollow: IosV3Follow? = null
    private var lastProof: IosV3ProofData? = null

    /**
     * R29: the placement/config already applied to the live block. [applyLayout] returns true without
     * remeasuring or relayout when both are equal and the block is still in the hierarchy; every path
     * that can replace the block (new block, row rebind, detach, stop) clears them so it is re-applied.
     */
    private var lastPlacement: IosV3Placement? = null
    private var lastConfig: IosV3LayoutConfig? = null

    /** R31 fix 5: the size identity the block was last measured with; part of the fast-path key. */
    private var lastSizeKey: String? = null

    private var attachedSurface: IosV3Surface? = null
    private var attachedRoot: ViewGroup? = null
    private var attachedNode: IosV3BatteryNode? = null

    /**
     * R31g: the adopted stock battery view is the draw host. It stays in the tree and keeps its own
     * layout params/position; [view] is the offscreen [IosBlockView] renderer that [IosV3HostGate]
     * draws into the host canvas. There is no inserted block and no row mutation.
     */
    private var attachedHost: View? = null

    /**
     * R31i: the row container that owns the attached row's ignore list. Kept so a reassert can re-apply
     * only Wi-Fi/mobile to the same container; it is never used to re-host or re-attach.
     */
    private var attachedRowContainer: ViewGroup? = null

    private var hostPlacement: HostPlacementState? = null
    private val hostProofKeys = HashSet<String>()

    /**
     * R31g: the stock battery's end edge captured before the host gate owns its layout. The host proof
     * compares the laid-out host end against this; null means unknown.
     */
    private var attachedStockEnd: Int? = null

    /** One row proof per attach/re-placement: the same block/placement never logs twice. */
    private val rowProofKeys = HashSet<String>()
    private var hideRoutesSnapshot: Map<String, String> = emptyMap()
    private var hideReasonsSnapshot: Map<String, String> = emptyMap()
    private var hideFailuresSnapshot: List<String> = emptyList()
    private var tintSourceSnapshot: String = "seed"

    private var active: Boolean = false
    private var attached: Boolean = false
    private var hideAvailable: Boolean = false
    private var hideActive: Boolean = false
    private var reason: String = "stopped"

    /** R30: the stock Wi-Fi/mobile drawn ink measured at attach, the first size source. */
    private var measuredStockInk: Int? = null

    /** R30: the stock battery box measured at attach; the size log's `boxPx`, never the size. */
    private var measuredBoxPx: Int? = null

    /**
     * R31 review R4: a root whose battery hold could not prove its subtree. Attaching again on the
     * same root is refused with `hold_unproven` without touching the stock row; a different root, a
     * settings change or a stop clears the latch.
     */
    private var holdFailedRoot: ViewGroup? = null
    private var holdFailedReason: String? = null

    /**
     * R31c fix 2: the same failure keyed by shape (surface + row class/id + battery class/id), not by
     * the header instance. QS re-inflates `quick_qs_status_icons` under a new parent every pull; the
     * instance latch missed every one of them, so the failed hold was re-held 21 times in 10 minutes
     * (`phone-r31b/m.txt:5876,5901,5922`). A different shape clears the latch and is tried.
     */
    private var holdFailedShape: String? = null

    /** R29: how many blocks this engine ever created, carried on every proof line. */
    private var creations: Int = 0

    /**
     * R31 fix 1: every attach invalidates a teardown queued by an older attach, so a deferred
     * `detachAttachment` can never remove the block of a newer attach.
     */
    @Volatile
    private var attachGeneration: Int = 0

    /** The one queued teardown key for this engine surface (unique per live engine instance). */
    private val detachKey: String =
        "v3_detach:${surface.name}:${System.identityHashCode(this)}"

    /**
     * Builds the runtime only in [Mode.IOS]. Returns false (with one refusal line) in every other mode;
     * it never throws into System UI. A second call while active is a no-op success.
     */
    @Synchronized
    fun start(): Boolean {
        if (active) return true
        val mode = ModeKeyController.current()
        if (mode != Mode.IOS) return refuse("mode_${mode.name.lowercase()}")

        val family = runCatching { familyProvider() }.getOrDefault("unknown")
        val allowed = runCatching { capabilityGate(family) }.getOrDefault(false)
        if (!allowed) return refuse("capability_off:$family")

        // R31 fix 1: the draw gate is a process-wide, identity-only safety net for held subtrees. A
        // failed install is contained inside install() and the 0x0/INVISIBLE hold still applies.
        runCatching { IosV3DrawGate.install(systemUiClassLoader) }
        // R31g: the host gate owns the adopted battery's measure/layout/draw. A failed install is
        // contained and the stock bar stays whole; the host proof then reports `drawn=stock`.
        runCatching { IosV3HostGate.install(systemUiClassLoader) }
        // R31 fix 1: the measure gate and the layout-pass observer keep every tree mutation out of a
        // traversal; a failed install is contained inside install() and the engine keeps running.
        runCatching { IosV3MeasureGate.install(systemUiClassLoader) }
        runCatching { IosV3LayoutPass.install(systemUiClassLoader) }

        val stateSource = source ?: IosV3StateSource(
            gatewayFactory(),
            surface,
            lowThreshold = lowThreshold,
            executor = stateExecutor
        ).also { source = it }
        resolver()
        if (hide == null) {
            val created = hideFactory(systemUiClassLoader)
            hide = created
            hideAvailable = created.available
        }

        sourceHandle = stateSource.addListener(::onState)
        try {
            stateSource.start()
        } catch (_: Throwable) {
            // A source that cannot start must not leave the engine claiming to be active.
            sourceHandle?.remove()
            sourceHandle = null
            stop()
            return false
        }
        active = true
        reason = "started"
        return true
    }

    /**
     * Removes the listener, stops the source/hide, restores placement and tears the view down. Clears
     * every field so nothing (listener, view, hook) survives; safe to call twice.
     */
    @Synchronized
    fun stop() {
        // Every step is isolated: a throwing fingerprint/hook/view must never leave a listener, source
        // or view alive, and the engine must always end inactive with its fields cleared.
        val handle = sourceHandle
        sourceHandle = null
        runCatching { handle?.remove() }
        val stateSource = source
        source = null
        runCatching { stateSource?.stop() }
        // R31 fix 1: stop must leave nothing alive. Invalidate a teardown queued by a hold failure and
        // tear down synchronously here instead of posting it (a stop may itself be reached from a
        // callback). detachAttachmentNow is idempotent; the fields it clears are reset below too.
        attachGeneration++
        runCatching { IosV3LayoutPass.cancel(detachKey) }
        runCatching { detachAttachmentNow() }
        val hideController = hide
        hide = null
        hideActive = false
        hideAvailable = false
        runCatching { hideController?.deactivate() }
        applier = null
        layoutConfig = IosV3LayoutConfig()
        lastPlacement = null
        lastConfig = null
        lastSizeKey = null
        lastState = null
        lastMetrics = null
        lastFollow = null
        lastProof = null
        selectedSize = IosV3Size(IosV3SizeSource.NONE, 0f, "none")
        holdFailedRoot = null
        holdFailedReason = null
        holdFailedShape = null
        active = false
        attached = false
        measuredStockInk = null
        measuredBoxPx = null
        reason = "stopped"
    }

    /** Records the live bar tint; forwarded while active and ignored otherwise (no redraw). */
    @Synchronized
    fun setTint(tint: Int) {
        if (!active) return
        source?.updateTint(tint)
    }

    /**
     * R29: records why a surface could not attach, without a finder call. The production runtime calls
     * this for a QS root that is missing or shared with the shade, so the one-shot attach line still
     * names the reason.
     */
    @Synchronized
    internal fun noteUnavailable(reason: String) {
        refuseAttach(surface, reason)
    }

    /**
     * R29: applies the user's percent-inside choice to a live engine. An attached block is remeasured
     * and redrawn with the same state; nothing is created and no surface is reattached.
     */
    @Synchronized
    internal fun setPercentInside(value: Boolean) {
        if (percentInside == value) return
        percentInside = value
        try {
            val block = view ?: return
            val state = lastState ?: return
            val size = resolvedSize()
            if (size.source == IosV3SizeSource.NONE) return
            val metrics = IosBlockGeometry.measure(
                state,
                size.px,
                density(),
                layoutConfig,
                percentInside
            )
            val previous = lastMetrics
            lastMetrics = metrics
            block.setBlock(state, metrics, lowThreshold, percentInside)
            val host = attachedHost
            if (host != null) {
                if (previous == null ||
                    previous.drawWidth != metrics.drawWidth ||
                    previous.drawHeight != metrics.drawHeight
                ) {
                    IosV3HostGate.update(host, metrics.drawWidth, metrics.drawHeight, surfaceKey())
                    runCatching { host.requestLayout() }
                }
                runCatching { host.invalidate() }
                scheduleHostProof(surface, host, metrics, attachGeneration)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * R29: re-applies one placement/config to the already attached block in place. Returns false when
     * there is nothing to update (inactive, unattached, no state or no size) or when [root] is a
     * different surface root than the one this block was attached to, so the runtime re-attaches to
     * the replaced root instead of poking a block that no longer belongs to it. No view is created,
     * removed or reparented.
     */
    @Synchronized
    internal fun applyLayout(
        root: ViewGroup?,
        placement: IosV3Placement,
        config: IosV3LayoutConfig
    ): Boolean {
        if (!active || !attached) return false
        val renderer = view ?: return false
        val state = lastState ?: return false
        val size = resolvedSize()
        if (size.source == IosV3SizeSource.NONE) return false
        val sizeKey = sizeKey(size)
        if (root != null && attachedRoot !== root) return false
        val host = attachedHost ?: return false
        // A host that is no longer registered or detached is not ours anymore: let the runtime
        // re-attach instead of drawing onto a stale stock view.
        if (!IosV3HostGate.isHost(host)) return false
        // R29/R30 fast path: only skip when this exact placement/config/size was applied to the live
        // host. A size change must update the gate/renderer even when the placement is unchanged.
        if (lastPlacement == placement && lastConfig == config && lastSizeKey == sizeKey) {
            return true
        }
        return try {
            layoutConfig = config
            val previous = lastMetrics
            val metrics = IosBlockGeometry.measure(
                state,
                size.px,
                density(),
                config,
                percentInside
            )
            lastMetrics = metrics
            renderer.setBlock(state, metrics, lowThreshold, percentInside)
            if (previous == null ||
                previous.drawWidth != metrics.drawWidth ||
                previous.drawHeight != metrics.drawHeight
            ) {
                IosV3HostGate.update(host, metrics.drawWidth, metrics.drawHeight, surfaceKey())
                runCatching { host.requestLayout() }
            }
            applyHostPlacement(host, placement)
            runCatching { host.invalidate() }
            lastPlacement = placement
            lastConfig = config
            lastSizeKey = sizeKey
            scheduleHostProof(surface, host, metrics, attachGeneration)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Immutable current status, safe to read from the app/report thread. */
    @Synchronized
    fun snapshot(): IosV3EngineSnapshot = IosV3EngineSnapshot(
        active = active,
        surface = surface,
        sizeSource = selectedSize.source,
        pieces = lastMetrics?.pieces?.size ?: 0,
        hideAvailable = hideAvailable,
        hideActive = hideActive,
        attached = attached,
        host = attachedHost != null && IosV3HostGate.isHost(attachedHost!!),
        hostProven = runCatching {
            // R31g: geometry alone is not proof; at least one real draw must have reached the host.
            attachedHost?.let {
                IosV3HostGate.isHost(it) && hostProofNow(it) && IosV3HostGate.drawCalls(it) > 0
            } ?: false
        }.getOrDefault(false),
        reason = reason,
        creations = creations,
        hideRoutes = hideRoutesSnapshot,
        hideFailures = hideFailuresSnapshot,
        tintSource = tintSourceSnapshot,
        proof = lastProof?.verdict ?: "unavailable"
    )

    /**
     * One immutable pull-trace read. The engine lock is taken once for the whole snapshot; the hider's
     * own lock is the only nested one (the battery-hold count). It reads only: it formats strings but
     * must not create, refresh or hide any view.
     */
    @Synchronized
    internal fun traceSnapshot(): IosV3TraceSnapshot {
        val renderer = view
        val host = attachedHost
        val node = attachedNode?.view
        val row = attachedNode?.row
        val root = attachedRoot
        val ignoredSlots = hideRoutesSnapshot
            .filterValues { it == "ignored_slots" }
            .keys
            .joinToString(",")
            .ifBlank { "-" }
        return IosV3TraceSnapshot(
            blockVisible = host != null && IosV3HostGate.isHost(host) &&
                host.visibility == View.VISIBLE && host.alpha > 0f,
            blockAlpha = host?.alpha ?: 0f,
            blockBounds = if (host == null) {
                "-"
            } else {
                "${host.left},${host.top}-${host.right},${host.bottom}"
            },
            heldVisibleDescendants = if (node == null) 0 else {
                hider?.heldVisibleDescendants(node) ?: 0
            },
            ignoredSlots = ignoredSlots,
            // Read the state the block was given (lastState) so a partial first frame is visible in a
            // report instead of looking like a rendering bug.
            pieces = lastState?.piecesMask() ?: "-",
            creations = creations,
            reasserts = hider?.reasserts() ?: 0,
            rowWidth = row?.width ?: -1,
            headerAlpha = root?.alpha ?: -1f,
            ancestorAlpha = ancestorAlpha(host ?: renderer, root)
        )
    }

    /**
     * Read-only alpha product from the block's parent up to [root]. Returns `0` when any node on that
     * path is not VISIBLE or has alpha <= 0, and `-1` when the path is unknown (no block/parent/root,
     * or [root] is not an ancestor). No view is touched or allocated.
     */
    private fun ancestorAlpha(block: View?, root: ViewGroup?): Float {
        if (block == null || root == null) return -1f
        var node: View? = block.parent as? View ?: return -1f
        var alpha = 1f
        var reachedRoot = false
        while (node != null) {
            if (node.visibility != View.VISIBLE) return 0f
            val value = node.alpha
            if (!value.isFinite() || value <= 0f) return 0f
            alpha *= value.coerceIn(0f, 1f)
            if (node === root) {
                reachedRoot = true
                break
            }
            node = node.parent as? View
        }
        return if (reachedRoot) alpha.coerceIn(0f, 1f) else -1f
    }

    /**
     * R29: the node row this engine's block lives in while it is attached, or null. The runtime uses it
     * to tell a genuinely shared QS/shade row from a separate QS battery row, without re-finding.
     */
    @Synchronized
    internal fun attachedRow(): ViewGroup? = if (attached) attachedNode?.row else null

    /**
     * R31 review R3: the bounded `Class#id` chain of the attached row, or null. The runtime claims
     * this identity so two different header roots that contain the same battery row cannot both keep
     * a block.
     */
    @Synchronized
    internal fun attachedRowIdentity(): String? {
        if (!attached) return null
        val row = attachedNode?.row ?: return null
        return IosV3QuickQsLocator.identity(row)
    }

    /**
     * R31 review R2: drop a block this engine attached on an earlier pass (the surface became shared
     * or was claimed by another surface). Safe when nothing is attached; [reason] is published.
     */
    @Synchronized
    internal fun releaseAttachment(reason: String) {
        if (!attached && view == null) return
        runCatching { detachAttachment() }
        attached = false
        this.reason = reason
    }

    /**
     * R31 review R4: an explicit settings change re-enters the surface, so a latched
     * `hold_unproven` root may be tried again.
     */
    @Synchronized
    internal fun rearmHold() {
        holdFailedRoot = null
        holdFailedReason = null
        holdFailedShape = null
    }

    /**
     * R31c fix 2: the stable shape key of the row this attach would hold. It names the surface, the row
     * class/id and the battery class/id, never the ancestor instance chain, so a re-inflated
     * `quick_qs_status_icons` under a new parent produces the same key (`phone-r31b/m.txt:5876-5922`).
     * An unresolved id reads `-`, so two id-less rows of the same classes still match.
     */
    private fun holdShape(surface: IosV3Surface, node: IosV3BatteryNode?): String? {
        val row = node?.row ?: return null
        return buildString {
            append(surface.name)
            append('|')
            append(IosV3NodeNames.typeName(row))
            append('#')
            append(IosV3NodeNames.idName(row))
            append('|')
            append(IosV3NodeNames.typeName(node.view))
            append('#')
            append(IosV3NodeNames.idName(node.view))
        }
    }

    /** Clears the instance + shape latches and logs the shape clear once, so a report sees the retry. */
    private fun clearHoldLatches() {
        val shape = holdFailedShape
        holdFailedRoot = null
        holdFailedReason = null
        holdFailedShape = null
        if (shape != null) {
            holdLatchOnce.once("hold-latch:cleared:$shape") {
                L.i("v3 hold latch: shape=$shape state=cleared")
            }
        }
    }

    /** R30: the adopted battery view, cached by the runtime and re-used after we hide it. */
    @Synchronized
    internal fun attachedBatteryView(): View? = if (attached) attachedNode?.view else null

    /** R30: the surface root this engine's block was attached into (structural identity check). */
    @Synchronized
    internal fun attachedRootView(): View? = if (attached) attachedRoot else null

    /**
     * Attaches one block after the visible battery anchor on [parent], hides the stock occupants,
     * seeds the tint and records the proof. Refuses without touching [parent] when the engine is not
     * active, the family capability is off, the finder has no node, or no size can be resolved.
     */
    @Synchronized
    fun attach(
        surface: IosV3Surface,
        parent: ViewGroup,
        anchor: View?,
        placement: IosV3Placement = IosV3Placement.NONE,
        config: IosV3LayoutConfig = IosV3LayoutConfig()
    ): AttachResult {
        if (!active) return AttachResult.Refused("not_active")
        // R31 review R4: never re-hold a root whose subtree proof already failed. A different root
        // clears the instance latch; the stock row is not touched on the refused pass.
        val failedRoot = holdFailedRoot
        if (failedRoot != null && failedRoot !== parent) {
            holdFailedRoot = null
            // R31c fix 2: keep the reason while a shape latch still covers the new instance.
            if (holdFailedShape == null) holdFailedReason = null
        }
        if (failedRoot === parent) {
            return refuseAttach(surface, holdFailedReason ?: "hold_unproven")
        }
        // Idempotent only while the block is genuinely in the hierarchy on the same surface/root. A
        // detached block must not report Attached while the stock battery stays hidden; tear down and
        // attach for real. Any other target drops the old block first so a refused re-attach can never
        // leave a block behind or keep the stock battery hidden.
        if (view != null) {
            val host = attachedHost
            if (attachedSurface == surface && attachedRoot === parent && host != null &&
                host.parent != null && isInRoot(host, parent)
            ) {
                return AttachResult.Attached
            }
            // A host released for a row replacement keeps the renderer offscreen; only an actually
            // attached surface (or a stale root) needs the full teardown.
            if (host != null || attachedRoot != null) detachAttachment()
        }
        val family = runCatching { familyProvider() }.getOrDefault("unknown")
        val allowed = runCatching { capabilityGate(family) }.getOrDefault(false)
        if (!allowed) return AttachResult.Refused("capability_off")

        // R30 fix 4.2: an anchor adopted on an earlier pass stays the node even after our hide made it
        // GONE/0x0. Only a detached/replaced anchor falls back to the visible-only finder.
        val cached = anchor?.let { candidate ->
            val row = candidate.parent as? ViewGroup
            if (row != null && isInRoot(candidate, parent) &&
                IosV3BatteryFinder.isAdoptedAnchor(candidate, row)
            ) {
                IosV3BatteryFinder.nodeFor(candidate, surface)
            } else {
                null
            }
        }
        val node = cached ?: when (val result = try {
            IosV3BatteryFinder.find(surface, parent)
        } catch (_: Throwable) {
            return refuseAttach(surface, "find_threw")
        }) {
            is IosV3FindResult.Found -> result.node
            is IosV3FindResult.None -> return refuseAttach(surface, result.reason)
        }
        // R31g: a shared Compose/non-battery node draws other icons in the same view. Making it the
        // host would hide those icons, so the stock surface stays whole.
        if (isSharedHost(node)) return refuseAttach(surface, "node_shared")
        // R31c fix 2: refuse a re-inflated row of the same shape before holding/detaching/creating.
        // The instance chain is deliberately not part of the key: every new `quick_qs_status_icons`
        // under a new parent is the same wire shape and must not be re-held. A different shape clears
        // the latch and is tried normally.
        val shape = holdShape(surface, node)
        if (shape != null && shape == holdFailedShape) {
            return refuseAttach(surface, holdFailedReason ?: "hold_unproven")
        }
        if (shape != null && holdFailedShape != null) clearHoldLatches()
        // R30 fix 4.4: one stable header line per real attach so a report can quote the identity.
        L.i(
            "v3 header: surface=${surfaceKey()} header=${IosV3Identity.of(parent)} " +
                "battery=${IosV3Identity.of(node.view)} root=${IosV3Identity.of(parent)}"
        )
        // R30: measure the stock Wi-Fi/mobile drawn ink BEFORE the hide pass; its 63 px box
        // (`phone-v3b/m.txt:397`) is only the log's boxPx, never the size.
        measuredBoxPx = node.view.height.takeIf { it > 0 }
        remeasureStockInk(parent, node.view)

        val state = lastState ?: try {
            ensureSource().snapshot().also { lastState = it }
        } catch (_: Throwable) {
            return refuseAttach(surface, "state_unavailable")
        }
        val size = resolvedSize()
        selectedSize = size
        if (size.source == IosV3SizeSource.NONE) return refuseAttach(surface, "size_none")

        val metrics = IosBlockGeometry.measure(
            state,
            size.px,
            density(),
            config,
            percentInside
        )
        lastMetrics = metrics
        layoutConfig = config

        // R31g: the stock battery is the host. Its end edge is captured before the gate owns its
        // measure/layout; the renderer is offscreen and is never inserted into the tree.
        val stockEnd = IosV3RowProof.endInWindow(node.view)
        val renderer = view ?: newBlock()
        renderer.setBlock(state, metrics, lowThreshold, percentInside)
        val registered = runCatching {
            IosV3HostGate.register(
                node.view,
                renderer,
                metrics.drawWidth,
                metrics.drawHeight,
                surface.name.lowercase()
            )
        }.getOrDefault(false)
        // R31g: an uninstalled gate cannot intercept measure/layout/draw, so the host would paint with
        // its children hidden. Refuse here, before any child/stock visibility is touched.
        if (!registered) return refuseAttach(surface, "host_unavailable")
        val childrenHeld = runCatching { hider().holdHostChildren(node.view) }.isSuccess
        if (!childrenHeld) {
            runCatching { IosV3HostGate.unregister(node.view) }
            return refuseAttach(surface, "host_children_failed")
        }
        // R31i: the header row is often hidden/alpha 0 when the host is created. Hide Wi-Fi/mobile from
        // the row's own subtree now, independent of visibility; the visible router runs after this.
        val rowIgnore = runCatching { hider().hideRowSlots(surface, node.row) }.getOrNull()
        // R31 fix 1: this attach now owns the surface. A teardown queued by an older attach (a hold
        // failure inside the previous layout pass) sees a stale generation and does not remove it.
        attachGeneration++
        view = renderer
        attached = true
        attachedSurface = surface
        attachedRoot = parent
        attachedNode = node
        attachedHost = node.view
        attachedRowContainer = rowIgnore?.container
        attachedStockEnd = stockEnd
        reason = "attached"
        applyHostPlacement(node.view, placement)
        lastPlacement = placement
        lastConfig = config
        lastSizeKey = sizeKey(size)
        runCatching { node.view.invalidate() }

        bindWatchers(surface, node, node.view)

        val pass = hidePass(surface, parent, node)
        val routes = LinkedHashMap(pass.routes)
        val reasons = LinkedHashMap(pass.reasons)
        val failures = pass.failures.toMutableList()
        // R31i: the row hide is independent of the visible router, so its `ignored_slots` route wins for
        // Wi-Fi/mobile and clears the old hidden-row `no_visible_node` failure. With no row container the
        // visible router's route is left intact and the next pass retries.
        if (rowIgnore != null) {
            mergeRowIgnore(rowIgnore, routes, reasons, failures)
            if (rowIgnore.applied) attachedRowContainer = rowIgnore.container
        }
        hideRoutesSnapshot = routes
        hideReasonsSnapshot = reasons
        hideFailuresSnapshot = failures
        // R31c fix 2: a pass that produced no hold failure proves this shape can be attached, so the
        // shape latch no longer applies. (A later async host failure re-latches it.)
        if (failures.none { it.endsWith(":hold_unproven") }) clearHoldLatches()
        lastProof = buildProof(
            baseProof(surface, node, parent),
            node,
            routes,
            reasons,
            failures,
            tintSourceSnapshot
        )
        lastProof?.let { emitProof(it) }
        // R31g: one read-only host proof per attach/re-placement, on the device path (post + layout
        // listener, measured guard). It never mutates the row.
        scheduleHostProof(surface, node.view, metrics, attachGeneration)
        return AttachResult.Attached
    }

    /**
     * Test-only attach: builds/reuses the offscreen renderer from the current metrics. R31g has no
     * inserted view, so this seam never adds a child to [parent]; tests read the renderer through
     * [rendererForTest].
     */
    internal fun attachForTest(
        parent: ViewGroup,
        anchor: View? = null,
        placement: IosV3Placement = IosV3Placement.NONE,
        config: IosV3LayoutConfig = IosV3LayoutConfig()
    ): AttachResult {
        removeView()
        layoutConfig = config
        val state = lastState ?: ensureSource().snapshot()
        // Keep the block's state so traceSnapshot().pieces is not "-" on the test attach seam.
        lastState = state
        val size = resolvedSize()
        selectedSize = size
        val metrics = if (size.source != IosV3SizeSource.NONE) {
            IosBlockGeometry.measure(state, size.px, density(), config, percentInside)
        } else {
            null
        }
        val renderer = newBlock()
        if (metrics != null) {
            lastMetrics = metrics
            renderer.setBlock(state, metrics, lowThreshold, percentInside)
        }
        view = renderer
        attached = true
        attachedSurface = surface
        attachedRoot = parent
        lastPlacement = placement
        lastConfig = config
        lastSizeKey = sizeKey(size)
        return AttachResult.Attached
    }

    /** Test seam: the offscreen renderer this engine draws through (never attached to a tree). */
    internal fun rendererForTest(): IosBlockView? = view

    /** Test seam: the adopted stock battery that is currently registered as the host. */
    internal fun attachedHostForTest(): View? = attachedHost

    /** Test seam: the row container the row hide bound (never used to re-host). */
    internal fun attachedRowContainerForTest(): ViewGroup? = attachedRowContainer

    /** Test seam: placement updates applied to the live host (one per settings change). */
    internal fun hostPlacementAppliesForTest(): Int = hostPlacementApplies

    /** Test seam: the metrics the renderer/host were last sized with. */
    internal fun metricsForTest(): IosV3Metrics? = lastMetrics

    /** Test-only: the source owns exactly the listener [start] registered, and none after [stop]. */
    internal fun listenerCountForTest(): Int = source?.listenerCount ?: 0

    /**
     * R31f: one-shot row observer on the device path. A real row layout change *or* the posted probe
     * emits the geometry once and removes itself; it mutates nothing except the horizontal-LinearLayout
     * end translation. The post is deliberate: the QS/shade row can skip a layout pass entirely, and the
     * probe must still leave a line. The same block/placement is deduped by [rowProofKey], so attach +
     * applyLayout never double-log.
     *
     * The emission waits for a measured block: a first post that lands before layout keeps the
     * listener and retries once; only the second post may report an unmeasured block, and that line
     * says `measured=false` with `inside=no endEdgeDelta=-1`, never `inside=yes` for a 0x0 block.
     */
    private inner class RowProofOnce(
        private val surface: IosV3Surface,
        private val row: ViewGroup,
        private val block: View,
        private val rowWidthBefore: Int,
        private val generation: Int,
        private val stockEnd: Int?,
        private val key: String
    ) : Runnable {

        private val lock = Any()
        private var emitted = false
        private var postedProbes = 0
        private val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // A layout pass is the honest measurement point; only emit when the block really measured.
            if (isMeasured()) emit()
        }

        fun install() {
            runCatching { row.addOnLayoutChangeListener(listener) }
            postSelf()
        }

        override fun run() {
            if (isMeasured()) {
                emit()
                return
            }
            // R31f fix 2: the first post can run before layout. Keep the listener/key and retry once;
            // only the second posted probe may report an unmeasured block, and it says so honestly.
            val probes = synchronized(lock) {
                if (emitted) return
                postedProbes += 1
                postedProbes
            }
            if (probes >= 2) emit() else postSelf()
        }

        private fun isMeasured(): Boolean = block.width > 0 && block.height > 0

        private fun postSelf() {
            val post = proofPost
            if (post != null) {
                runCatching { post(row, this) }
            } else {
                runCatching { row.post(this) }
            }
        }

        private fun emit() {
            synchronized(lock) {
                if (emitted) return
                emitted = true
            }
            runCatching { row.removeOnLayoutChangeListener(listener) }
            runCatching { row.removeCallbacks(this) }
            emitRowProof(surface, row, block, rowWidthBefore, generation, stockEnd, key)
        }
    }

    /** Schedules one row proof for [block]'s current attachment. */
    private fun scheduleRowProof(
        surface: IosV3Surface,
        row: ViewGroup,
        block: View,
        rowWidthBefore: Int,
        key: String
    ) {
        if (!attached) return
        RowProofOnce(surface, row, block, rowWidthBefore, attachGeneration, attachedStockEnd, key)
            .install()
    }

    /** The stable identity of one attach/re-placement, so the row proof logs exactly once for it. */
    private fun rowProofKey(
        block: View,
        placement: IosV3Placement,
        config: IosV3LayoutConfig
    ): String = buildString {
        append("row:")
        append(attachGeneration)
        append(':')
        append(System.identityHashCode(block))
        append(':')
        append(placement.xDp)
        append(',')
        append(placement.yDp)
        append(':')
        append(config.simple)
        append(',')
        append(config.blockScale)
        append(',')
        append(config.pieces.hashCode())
    }

    /**
     * Reads the final row/block bounds once and logs the `v3 row:` proof. The only mutation is the
     * horizontal-LinearLayout end translation; a block that still ends up outside the row or off the
     * stock end is reported with one warning and the existing fail-safe path is left alone.
     */
    @Synchronized
    private fun emitRowProof(
        surface: IosV3Surface,
        row: ViewGroup,
        block: View,
        rowWidthBefore: Int,
        generation: Int,
        stockEnd: Int?,
        key: String
    ) {
        if (generation != attachGeneration || !attached) return
        if (!rowProofKeys.add(key)) return
        val target = if (block.parent === row) block else view ?: return
        // R31f fix 2: a horizontal LinearLayout ignores the child's horizontal Gravity.END, so the
        // block is translated to the row end after layout. This writes only block.translationX; the
        // placement applier owns row.translationX, so the user X slider is never fought.
        IosV3RowEndAlignment.apply(row, target)
        val check = IosV3RowProof.check(row, target, rowWidthBefore, stockEnd)
        val line = check.line(surface)
        L.i(line)
        val endMargin = IosV3RowEndAlignment.blockEndMargin(target)
        val rowWidthDelta = check.rowWidthAfter - (check.blockWidth + endMargin)
        val shared = hasOtherVisibleChild(row, target)
        // R31f fix 2: a valid end-margin row is `blockWidth + endMargin` wide, and a shared row is not
        // sized by this block alone, so neither may produce a warning.
        if (!check.inside || (!shared && (check.endEdgeDelta > 2 || abs(rowWidthDelta) > 5))) L.w(line)
    }

    /** True when the row holds a visible child other than the block (a shared icon row). */
    private fun hasOtherVisibleChild(row: ViewGroup, block: View): Boolean {
        for (index in 0 until row.childCount) {
            val child = row.getChildAt(index)
            if (child !== block && child.visibility == View.VISIBLE) return true
        }
        return false
    }

    @Synchronized
    private fun onState(state: IosV3BlockState) {
        // This runs on a SystemUI callback thread: nothing may escape from here.
        try {
            lastState = state
            val size = resolvedSize()
            selectedSize = size

            if (size.source != IosV3SizeSource.NONE) {
                val previous = lastMetrics
                val metrics = IosBlockGeometry.measure(
                    state,
                    size.px,
                    density(),
                    layoutConfig,
                    percentInside
                )
                lastMetrics = metrics
                view?.setBlock(state, metrics, lowThreshold, percentInside)
                val host = attachedHost
                if (host != null) {
                    if (previous == null ||
                        previous.drawWidth != metrics.drawWidth ||
                        previous.drawHeight != metrics.drawHeight
                    ) {
                        IosV3HostGate.update(
                            host,
                            metrics.drawWidth,
                            metrics.drawHeight,
                            surfaceKey()
                        )
                        runCatching { host.requestLayout() }
                    }
                    runCatching { host.invalidate() }
                }
            }

            runCatching { hider?.reassertIfNeeded() }
            val verifySurface = attachedSurface
            if (attached && verifySurface != null) {
                val root = attachedRoot
                val host = attachedHost
                val node = attachedNode
                if (root != null && host != null && node != null) {
                    val hostLive = host.parent === node.row && isInRoot(host, root)
                    if (!hostLive) {
                        // A vendor replaced/detached the row. Drop the stale host and re-adopt the
                        // current one; the renderer is reused, no inserted view is ever involved.
                        val placement = lastPlacement ?: IosV3Placement.NONE
                        runCatching { releaseHostOnly() }
                        runCatching { attach(verifySurface, root, null, placement, layoutConfig) }
                    } else {
                        if (!IosV3HostGate.isHost(host)) {
                            val metrics = lastMetrics
                            val renderer = view
                            if (metrics != null && renderer != null) {
                                runCatching {
                                    IosV3HostGate.register(
                                        host,
                                        renderer,
                                        metrics.drawWidth,
                                        metrics.drawHeight,
                                        verifySurface.name.lowercase()
                                    )
                                }
                            }
                        }
                        val proof = buildProof(
                            baseProof(verifySurface, node, root),
                            node,
                            hideRoutesSnapshot,
                            hideReasonsSnapshot,
                            hideFailuresSnapshot,
                            tintSourceSnapshot
                        )
                        lastProof = proof
                        emitProof(proof)
                    }
                }
            }

            applyHide()?.let { addFailure(it) }
            rehideLatePieces()
        } catch (_: Throwable) {
        }
    }

    /** One row/block rebind after a vendor row replacement; every listener and the hide pass follow it. */
    private fun rebindRow(surface: IosV3Surface, block: View) {
        // The vendor replaced the row: the new block has no placement applied yet, so the next
        // applyLayout must do the real work instead of taking the fast path.
        lastPlacement = null
        lastConfig = null
        val updated = block as? IosBlockView
        if (updated != null) {
            view = updated
            val currentState = lastState
            val currentMetrics = lastMetrics
            if (currentState != null && currentMetrics != null) {
                updated.setBlock(currentState, currentMetrics, lowThreshold, percentInside)
            }
        }
        val root = attachedRoot
        if (root == null) {
            addFailure("verify:no_root")
            return
        }
        when (val found = findNode(surface, root)) {
            is IosV3FindResult.Found -> {
                attachedNode = found.node
                remeasureStockInk(root, found.node.view)
                bindWatchers(surface, found.node, block)
                // Never restore the old row's hidden nodes: the whole-root hide pass hides the new
                // node while the previously hidden ones stay GONE, so a surviving old row cannot
                // re-show a second battery beside the block.
                val pass = hidePass(surface, root, found.node)
                hideRoutesSnapshot = pass.routes
                hideReasonsSnapshot = pass.reasons
                hideFailuresSnapshot = pass.failures
            }
            is IosV3FindResult.None -> addFailure("verify:${found.reason}")
        }
    }

    private fun findNode(surface: IosV3Surface, root: View): IosV3FindResult =
        runCatching { IosV3BatteryFinder.find(surface, root) }
            .getOrElse { IosV3FindResult.None("find_threw") }

    /** Rebinds the row watcher and tint receiver to the node/block that currently owns the slot. */
    private fun bindWatchers(surface: IosV3Surface, node: IosV3BatteryNode, block: View) {
        rowWatcher?.detach()
        rowWatcher = IosV3RowWatcher(surface) { lastFollow = it }.also {
            runCatching { it.attach(node.row, block) }
        }

        val seed = IosV3TintReader.seed(node.view)
        tintReceiver?.detach()
        val receiver = IosV3TintReceiver { setTint(it) }
        val receiverAttached = runCatching { receiver.attach(node.view) }.getOrDefault(false)
        tintReceiver = receiver
        tintSourceSnapshot = if (receiverAttached) "receiver" else seed.source
    }

    /**
     * Routes and applies every occupied slot for [node]. A blacklist complement for a piece that is not
     * an IOS-owned slot (the `data` leaf) is a named failure, never a recorded success.
     */
    private fun hidePass(
        surface: IosV3Surface,
        parent: ViewGroup,
        node: IosV3BatteryNode
    ): IosV3HidePass {
        val proven = runCatching { surfaceProver() }.getOrDefault(false)
        val userKnown = runCatching { userListProvider() != null }.getOrDefault(false)
        val blacklistUsable = proven && userKnown && hide?.available == true
        val routes = LinkedHashMap<String, String>()
        val reasons = LinkedHashMap<String, String>()
        val failures = ArrayList<String>()
        var blacklistNeeded = false
        for (piece in HIDE_PIECES) {
            // R31g: the stock battery is the visible draw host; only its descendants are hidden.
            if (piece == "battery" && attachedHost === node.view) {
                routes[piece] = "host"
                reasons[piece] = "battery_host"
                continue
            }
            val decision = IosV3HideRouter.route(surface, parent, piece, node, proven)
            val outcome = runCatching { hider().hide(decision) }.getOrElse {
                failures += "$piece:hide_threw"
                null
            }
            routes[piece] = decision.kind.name.lowercase()
            reasons[piece] = decision.reason
            if (outcome != null) failures += outcome.failures
            if (decision.kind == IosV3HideRouteKind.BLACKLIST) {
                if (piece !in IosV3HidePlan.IOS_OWNED) {
                    failures += "$piece:blacklist_no_slot"
                } else if (blacklistUsable) {
                    blacklistNeeded = true
                } else {
                    failures += "$piece:blacklist_unavailable"
                }
            }
        }
        val ensured = runCatching { hider().ensureIgnoredSlots(surface, parent) }
            .getOrElse { IosV3IgnoredEnsure(failures = listOf("ignored_slots:ensure_threw")) }
        for ((piece, route) in ensured.routes) {
            routes[piece] = route
            reasons[piece] = "ignored_slots"
        }
        failures += ensured.failures
        if (blacklistNeeded) applyHide()?.let { failures += it }
        return IosV3HidePass(routes, reasons, failures)
    }

    /**
     * R31i: records the row-owned slots as `ignored_slots`/`row_ignored` and drops any pending
     * Wi-Fi/mobile failure that the row proof just resolved. A non-applied row proof changes nothing.
     */
    private fun mergeRowIgnore(
        proof: IosV3RowIgnoreOutcome,
        routes: MutableMap<String, String>,
        reasons: MutableMap<String, String>,
        failures: MutableList<String>
    ) {
        if (!proof.applied) return
        for (piece in ROW_IGNORE_PIECES) {
            routes[piece] = "ignored_slots"
            reasons[piece] = "row_ignored"
            failures.removeAll { it.startsWith("$piece:") }
        }
    }

    private fun addFailure(failure: String) {
        if (failure !in hideFailuresSnapshot) hideFailuresSnapshot = hideFailuresSnapshot + failure
    }

    /**
     * R29: hides icons the vendor adds *after* the block attached (on AOSP 17 the Wi-Fi/mobile views
     * populate a second or two after System UI restarts). The battery anchor is already hidden by us,
     * so it is not routed again (a GONE anchor would read as `no_visible_node`); only late pieces are
     * re-evaluated. A piece that is still absent keeps its previous route/failure: absence is not a new
     * failure here, and turning airplane on must not turn a proven hide into a failure.
     */
    @Synchronized
    internal fun rehideLatePieces() {
        if (!active || !attached) return
        val root = attachedRoot ?: return
        val node = attachedNode ?: return
        // A vendor re-inflation (keyguard shown, theme change) can re-show a node we already hid; the
        // hider owns that set, so re-assert it before looking for newly-arrived pieces.
        runCatching { hider().reassertIfNeeded() }
        val routes = LinkedHashMap(hideRoutesSnapshot)
        val reasons = LinkedHashMap(hideReasonsSnapshot)
        val failures = hideFailuresSnapshot.toMutableList()
        var changed = false
        for (piece in LATE_HIDE_PIECES) {
            val decision = runCatching {
                IosV3HideRouter.route(surface, root, piece, node, false)
            }.getOrNull() ?: continue
            if (decision.kind == IosV3HideRouteKind.NONE) continue
            val outcome = runCatching { hider().hide(decision) }.getOrNull()
            routes[piece] = decision.kind.name.lowercase()
            reasons[piece] = decision.reason
            failures.removeAll { it.startsWith("$piece:") }
            if (outcome != null) failures += outcome.failures else failures += "$piece:hide_threw"
            changed = true
        }
        // R30 fix 1: the leaves this hider already made GONE are invisible to the route above. Put their
        // slots on the container's own ignore list now, exactly as the visible IGNORED_SLOTS route does.
        val ensured = runCatching { hider().ensureIgnoredSlots(surface, root) }
            .getOrElse { IosV3IgnoredEnsure(failures = listOf("ignored_slots:ensure_threw")) }
        for ((piece, route) in ensured.routes) {
            routes[piece] = route
            reasons[piece] = "ignored_slots"
            failures.removeAll { it.startsWith("$piece:") }
            changed = true
        }
        if (ensured.failures.isNotEmpty()) {
            failures += ensured.failures
            changed = true
        }
        // R31i: re-apply the row's own slots when a vendor reset cleared them. This is the same
        // container reference; no host is registered, no row is re-attached and no view is inserted.
        val rowProof = runCatching { hider().hideRowSlots(surface, node.row) }.getOrNull()
        if (rowProof != null) {
            val routesBefore = routes.toMap()
            val reasonsBefore = reasons.toMap()
            val failuresBefore = failures.toList()
            mergeRowIgnore(rowProof, routes, reasons, failures)
            if (rowProof.applied) attachedRowContainer = rowProof.container
            if (routes != routesBefore || reasons != reasonsBefore || failures != failuresBefore) {
                changed = true
            }
        }
        if (!changed) return
        hideRoutesSnapshot = routes
        hideReasonsSnapshot = reasons
        hideFailuresSnapshot = failures
        val base = lastProof ?: return
        val proof = buildProof(base, node, routes, reasons, failures, tintSourceSnapshot)
        lastProof = proof
        emitProof(proof)
    }

    /**
     * The list is global: only a proven block on every surface and a hide controller whose hook is
     * actually installed may add the owned slots. A null user list means the owner is not wired, so hide
     * stays inactive rather than restoring an empty list over the user's real `icon_blacklist`.
     *
     * Returns a named failure when activation was required but could not happen, so the proof records it.
     */
    private fun applyHide(): String? {
        val hideController = hide ?: return "hide:unavailable"
        if (!hideController.available) {
            if (hideActive) {
                runCatching { hideController.deactivate() }
                hideActive = false
            }
            return "hide:unavailable"
        }
        val userList = userListProvider()
        if (userList == null) {
            if (hideActive) {
                runCatching { hideController.deactivate() }
                hideActive = false
            }
            return null
        }
        val plan = IosV3HidePlan(
            userList = userList,
            owned = IosV3HidePlan.IOS_OWNED.toSet(),
            enabled = true,
            provenOnAllSurfaces = surfaceProver()
        )
        if (plan.active) {
            val activated = runCatching { hideController.activate(plan) }.isSuccess
            hideActive = activated
            return if (activated) null else "hide:unavailable"
        } else if (hideActive) {
            runCatching { hideController.deactivate() }
            hideActive = false
        }
        return null
    }

    /**
     * R31 fix 1: teardown reached from a layout callback (a failed battery hold) must not remove the
     * block inside `View.layout`; that is the `ConstraintLayout.onLayout` NPE. Outside a traversal the
     * action runs now, preserving the synchronous teardown; inside one it is queued once for the next
     * main-loop turn. A teardown queued by an older attach is a no-op after a newer attach.
     */
    private fun detachAttachment() {
        val generation = attachGeneration
        IosV3LayoutPass.run("detach_attachment", detachKey) {
            detachAttachmentNow(generation)
        }
    }

    /**
     * Drops the attached block and every listener without touching the source or the hide controller.
     * Each step is isolated so one throwing field cannot block the rest of the teardown.
     */
    @Synchronized
    private fun detachAttachmentNow(expectedGeneration: Int = -1) {
        // A queued teardown must never drop a block a newer attach installed.
        if (expectedGeneration >= 0 && expectedGeneration != attachGeneration) return
        runCatching { rowWatcher?.detach() }
        rowWatcher = null
        runCatching { tintReceiver?.detach() }
        tintReceiver = null
        runCatching { hider?.restoreAll() }
        hider = null
        runCatching { removeView() }
        attachedSurface = null
        attachedRoot = null
        attachedNode = null
        attachedHost = null
        attachedRowContainer = null
        lastPlacement = null
        lastConfig = null
        lastSizeKey = null
        lastProof = null
        hideRoutesSnapshot = emptyMap()
        hideReasonsSnapshot = emptyMap()
        hideFailuresSnapshot = emptyList()
        tintSourceSnapshot = "seed"
        // A detached block has no proven stock row: force the next attach/rebind to measure again.
        measuredStockInk = null
        measuredBoxPx = null
        attachedStockEnd = null
        rowProofKeys.clear()
        hostProofKeys.clear()
        hostPlacement = null
    }

    private fun refuse(reason: String): Boolean {
        this.reason = reason
        refusalOnce.once(reason) { L.i("v3 engine: refused reason=$reason") }
        return false
    }

    private fun refuseAttach(surface: IosV3Surface, reason: String): AttachResult {
        // Carry the refusal in the snapshot too: the diagnostics status publishes this reason, and a
        // `no_battery_row`/`no_battery_node`/`shared_with_shade` refusal must not read as `started`.
        this.reason = reason
        attachOnce.once("attach-none:${surface.name}:$reason") {
            L.i("v3 attach: none surface=${surface.name.lowercase()} reason=$reason")
        }
        return AttachResult.Refused(reason)
    }

    private fun buildProof(
        base: IosV3ProofData,
        node: IosV3BatteryNode,
        routes: Map<String, String>,
        reasons: Map<String, String>,
        failures: List<String>,
        tintSource: String
    ): IosV3ProofData {
        val host = attachedHost
        val attachedNow = attached && host != null
        // R31g: a host only counts as measured when it is exactly the block size and its stock end
        // edge is preserved. Unproven work stays `pending`, never `ok`.
        val measured = host != null && hostProofNow(host)
        val reasserts = hider?.reasserts() ?: 0
        return base.copy(
            header = IosV3Identity.of(attachedRoot),
            container = IosV3Identity.containerOf(node, attachedRoot),
            hideRoutes = routes,
            hideReasons = reasons,
            hideFailures = failures,
            tintSource = tintSource,
            capsuleFollow = "host",
            reasserts = reasserts,
            beta = beta(),
            creations = creations,
            verdict = IosV3Proof.verdict(attachedNow, measured, failures)
        )
    }

    /**
     * R31f: one attach line per creation, plus any material change. The `reasserts` counter alone is
     * noise (the phone logged `reason=attached` 35 times with `creations=1`); it is excluded from the
     * dedupe key while still being printed on the first line of each creation/change.
     */
    private fun emitProof(proof: IosV3ProofData) {
        val line = IosV3Proof.line(proof)
        proofOnce.once(proofMaterialKey(proof)) { L.i(line) }
    }

    /** Every proof field that matters; `reasserts` is deliberately absent. */
    private fun proofMaterialKey(p: IosV3ProofData): String = buildString {
        append(p.surface).append('|')
        append(p.rowClass).append('|')
        append(p.header).append('|')
        append(p.container).append('|')
        append(p.batteryClass).append('|')
        append(p.batteryId).append('|')
        append(p.index).append('|')
        append(p.attachRoute).append('|')
        append(p.attachReason).append('|')
        append(p.hideRoutes.entries.joinToString(",") { "${it.key}=${it.value}" }).append('|')
        append(p.hideReasons.entries.joinToString(",") { "${it.key}=${it.value}" }).append('|')
        append(p.hideFailures.joinToString(",")).append('|')
        append(p.tintSource).append('|')
        append(p.capsuleFollow).append('|')
        append(p.beta).append('|')
        append(p.creations).append('|')
        append(p.verdict)
    }

    private fun hider(): IosV3ViewHider = hider ?: IosV3ViewHider(
        onProofFailure = ::onHiderProofFailure,
        onBatteryHoldFailed = ::onBatteryHoldFailed,
        postProof = proofPost ?: { view, runnable ->
            view.post(runnable)
            Unit
        }
    ).also { hider = it }

    /**
     * R30: a post-layout ignored-slot / battery proof failure must reach the engine's failures and the
     * next proof line, so a silent width non-shrink cannot stay `ok`. Runs on the UI thread.
     */
    @Synchronized
    private fun onHiderProofFailure(failure: String) {
        if (!active) return
        addFailure(failure)
        val base = lastProof ?: return
        val node = attachedNode ?: return
        val proof = runCatching {
            buildProof(
                base,
                node,
                hideRoutesSnapshot,
                hideReasonsSnapshot,
                hideFailuresSnapshot,
                tintSourceSnapshot
            )
        }.getOrNull() ?: return
        lastProof = proof
        emitProof(proof)
    }

    /**
     * R31 fix 1: a battery hold that cannot prove the subtree is not a partial success. Roll the whole
     * surface back (block, holds, hidden leaves) and record `hold_unproven`; the stock row is whole.
     */
    @Synchronized
    private fun onBatteryHoldFailed(failure: String) {
        if (!active) return
        // R31 review R4: remember the failed root so the next attach pass on the same root is refused
        // without re-holding/re-detaching the stock row. R31c fix 2 also records the stable shape, so a
        // re-inflated row (a new `quick_qs_status_icons` instance under a new parent) is refused too.
        val failedRoot = attachedRoot
        val failedShape = holdShape(attachedSurface ?: surface, attachedNode)
        addFailure(failure)
        reason = "hold_unproven"
        if (failedRoot != null) {
            holdFailedRoot = failedRoot
            holdFailedReason = "hold_unproven"
        }
        if (failedShape != null) {
            holdFailedShape = failedShape
            holdLatchOnce.once("hold-latch:set:$failedShape") {
                L.i("v3 hold latch: shape=$failedShape state=set")
            }
        }
        runCatching { detachAttachment() }
    }

    private fun newBlock(): IosBlockView {
        // A fresh renderer has no placement yet; never let the fast path skip applying it. It is
        // offscreen: no LayoutParams, no parent and no tree insertion (R31g).
        lastPlacement = null
        lastConfig = null
        lastSizeKey = null
        creations++
        val renderer = IosBlockView(appContext)
        val state = lastState
        val metrics = lastMetrics
        if (state != null && metrics != null) {
            renderer.setBlock(state, metrics, lowThreshold, percentInside)
        }
        return renderer
    }

    /**
     * R31g: release the host but keep the offscreen renderer for an immediate re-adopt after a vendor
     * row replacement. The stock children/placement are restored exactly; no inserted view exists.
     */
    private fun releaseHostOnly() {
        val host = attachedHost ?: return
        runCatching { IosV3HostGate.unregister(host) }
        runCatching { hider?.releaseHost(host) }
        restoreHostPlacement()
        attachedHost = null
        attachedNode = null
        attachedRowContainer = null
        attachedRoot = null
        attachedSurface = null
        attached = false
        reason = "rebinding"
        lastPlacement = null
        lastConfig = null
        lastSizeKey = null
    }

    private fun removeView() {
        val host = attachedHost
        if (host != null) {
            runCatching { IosV3HostGate.unregister(host) }
            runCatching { hider?.releaseHost(host) }
        }
        restoreHostPlacement()
        runCatching { view?.teardown() }
        view = null
        attached = false
        attachedHost = null
    }

    // ---------------------------------------------------------------------------------------------
    // R31g host placement and proof
    // ---------------------------------------------------------------------------------------------

    /** Snapshot of the host's own margins/translation, restored exactly on detach. */
    private class HostPlacementState(
        val host: View,
        val params: ViewGroup.MarginLayoutParams?,
        val startMargin: Int,
        val endMargin: Int,
        val leftMargin: Int,
        val rightMargin: Int,
        val translationX: Float,
        val translationY: Float
    ) {
        companion object {
            fun capture(host: View): HostPlacementState {
                val lp = host.layoutParams as? ViewGroup.MarginLayoutParams
                return HostPlacementState(
                    host = host,
                    params = lp,
                    startMargin = lp?.marginStart ?: 0,
                    endMargin = lp?.marginEnd ?: 0,
                    leftMargin = lp?.leftMargin ?: 0,
                    rightMargin = lp?.rightMargin ?: 0,
                    translationX = host.translationX,
                    translationY = host.translationY
                )
            }
        }
    }

    private var hostPlacementApplies: Int = 0

    /**
     * Applies the v3 placement to the host only on a settings/attach pass (never per layout pass and
     * never during a pull). X moves the host's own end margin when it has one, so the linked
     * neighbours keep their gap; a host without margin params uses a one-shot translation. Y is the
     * host's translation. Nothing here writes the row, inserts a view or requests a layout unless the
     * margin actually changed.
     */
    private fun applyHostPlacement(host: View, placement: IosV3Placement) {
        val state = hostPlacement?.takeIf { it.host === host }
            ?: HostPlacementState.capture(host).also { hostPlacement = it }
        val density = density()
        val yDp = if (placement.yDp.isFinite()) placement.yDp else 0f
        val xDp = if (placement.xDp.isFinite()) placement.xDp else 0f
        host.translationY = IosV3PlacementModel.translationYPx(yDp, density)
        val params = state.params
        if (params != null) {
            val base = if (state.endMargin != DEFAULT_MARGIN_RELATIVE) {
                state.endMargin
            } else {
                state.rightMargin
            }
            val end = IosV3PlacementModel.endMarginPx(base, xDp, density)
            var changed = false
            if (state.endMargin != DEFAULT_MARGIN_RELATIVE && params.marginEnd != end) {
                params.marginEnd = end
                changed = true
            }
            if (params.rightMargin != end) {
                params.rightMargin = end
                changed = true
            }
            // X is owned by the margin on this route; never leave an older translation behind.
            host.translationX = state.translationX
            if (changed) runCatching { host.requestLayout() }
        } else {
            host.translationX = state.translationX + xDp * density
        }
        hostPlacementApplies++
    }

    private fun restoreHostPlacement() {
        val state = hostPlacement ?: return
        hostPlacement = null
        val host = state.host
        state.params?.let { lp ->
            lp.marginStart = state.startMargin
            lp.marginEnd = state.endMargin
            lp.leftMargin = state.leftMargin
            lp.rightMargin = state.rightMargin
        }
        runCatching {
            host.translationX = state.translationX
            host.translationY = state.translationY
            host.requestLayout()
        }
    }

    /** The immutable attach proof seed for a host attach (no inserted block lifecycle). */
    private fun baseProof(
        surface: IosV3Surface,
        node: IosV3BatteryNode,
        parent: ViewGroup
    ): IosV3ProofData = IosV3ProofData(
        surface = surface,
        rowClass = IosV3NodeNames.typeName(node.row),
        header = IosV3Identity.of(parent),
        container = IosV3Identity.containerOf(node, parent),
        batteryClass = IosV3NodeNames.typeName(node.view),
        batteryId = node.idName,
        index = node.row.indexOfChild(node.view),
        attachRoute = "host",
        attachReason = "host",
        hideRoutes = emptyMap(),
        hideReasons = emptyMap(),
        hideFailures = emptyList(),
        tintSource = "pending",
        capsuleFollow = "host",
        reasserts = 0,
        beta = beta(),
        creations = creations,
        verdict = "pending"
    )

    /**
     * The host proof: measured == block size, the stock end edge preserved (±2 px), no visible battery
     * descendant and the identity still registered. It reads only; it never lays out or mutates.
     */
    private fun hostProofNow(host: View): Boolean {
        val metrics = lastMetrics ?: return false
        if (!IosV3HostGate.isHost(host)) return false
        if (host.measuredWidth != metrics.drawWidth || host.measuredHeight != metrics.drawHeight) {
            return false
        }
        // The gate rewrites the host so it keeps the parent's stock `r` on every layout pass. Read
        // that local edge first: it stays valid while the row slides during a pull. The attach-time
        // window edge is only a fallback when no layout rewrite has been recorded yet.
        val gateStockEnd = IosV3HostGate.stockEnd(host)
        val stockEnd: Int
        val hostEnd: Int
        if (gateStockEnd != null) {
            stockEnd = gateStockEnd
            hostEnd = host.right
        } else {
            stockEnd = attachedStockEnd ?: return false
            hostEnd = IosV3RowProof.endInWindow(host) ?: return false
        }
        if (abs(hostEnd - stockEnd) > HOST_END_TOLERANCE_PX) return false
        val node = attachedNode?.view
        if (node != null && (hider?.heldVisibleDescendants(node) ?: 0) != 0) return false
        return true
    }

    private fun scheduleHostProof(
        surface: IosV3Surface,
        host: View,
        metrics: IosV3Metrics,
        generation: Int
    ) {
        if (!attached || attachedHost !== host) return
        val key = "host:$generation:${System.identityHashCode(host)}:" +
            "${metrics.drawWidth}x${metrics.drawHeight}:" +
            "${lastPlacement?.xDp}:${lastPlacement?.yDp}"
        if (!hostProofKeys.add(key)) return
        HostProofOnce(surface, host, metrics.drawWidth, metrics.drawHeight, generation, key).install()
    }

    /**
     * R31g: one host proof per attach/update, emitted from a post and a layout listener with a measured
     * guard. A failed proof rolls the surface back to the whole stock bar; it never inserts/reparents
     * anything.
     */
    private inner class HostProofOnce(
        private val surface: IosV3Surface,
        private val host: View,
        private val blockWidth: Int,
        private val blockHeight: Int,
        private val generation: Int,
        private val key: String
    ) : Runnable {

        private val lock = Any()
        private var emitted = false
        private var postedProbes = 0
        private val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isMeasured()) emit()
        }

        fun install() {
            runCatching { host.addOnLayoutChangeListener(listener) }
            postSelf()
        }

        override fun run() {
            if (isMeasured()) {
                emit()
                return
            }
            val probes = synchronized(lock) {
                if (emitted) return
                postedProbes += 1
                postedProbes
            }
            if (probes >= 2) emit() else postSelf()
        }

        /**
         * The proof guard: with the gate installed the host must reach exactly the block size **and**
         * have performed at least one real draw (the WILL_NOT_DRAW ViewGroup may not have drawn yet).
         * The post retry gives the draw pass a turn; without a usable gate (unit seams) any real
         * measurement is enough to report the honest `drawn=stock` result after the two posted probes.
         */
        private fun isMeasured(): Boolean {
            if (IosV3HostGate.installedForTest() && IosV3HostGate.isHost(host)) {
                return host.measuredWidth == blockWidth && host.measuredHeight == blockHeight &&
                    IosV3HostGate.drawCalls(host) > 0
            }
            return host.measuredWidth > 0 && host.measuredHeight > 0
        }

        private fun postSelf() {
            val post = proofPost
            if (post != null) {
                runCatching { post(host, this) }
            } else {
                runCatching { host.post(this) }
            }
        }

        private fun emit() {
            synchronized(lock) {
                if (emitted) return
                emitted = true
            }
            runCatching { host.removeOnLayoutChangeListener(listener) }
            runCatching { host.removeCallbacks(this) }
            emitHostProof(surface, host, blockWidth, blockHeight, generation, key)
        }
    }

    @Synchronized
    private fun emitHostProof(
        surface: IosV3Surface,
        host: View,
        blockWidth: Int,
        blockHeight: Int,
        generation: Int,
        key: String
    ) {
        if (generation != attachGeneration || attachedHost !== host) return
        if (!hostProofKeys.contains(key)) return
        runCatching { hider?.reassertIfNeeded() }
        val measuredWidth = host.measuredWidth
        val measuredHeight = host.measuredHeight
        // R31g: registration is not a draw. Only a real hook draw proves the block reached the host;
        // otherwise the stock result must be reported, never a claimed block that never painted.
        val calls = IosV3HostGate.drawCalls(host)
        val drawn = if (IosV3HostGate.isHost(host) && calls > 0) "block" else "stock"
        val node = attachedNode?.view
        val hidden = node == null || (hider?.heldVisibleDescendants(node) ?: 0) == 0
        val proven = hostProofNow(host)
        val line = "v3 host: surface=${surface.name.lowercase()} " +
            "class=${IosV3NodeNames.typeName(host)} " +
            "measured=${measuredWidth}x${measuredHeight} " +
            "blockSize=${blockWidth}x${blockHeight} " +
            "rowWidth=${attachedNode?.row?.width ?: -1} " +
            "drawn=$drawn children=${if (hidden) "hidden" else "visible"} calls=$calls"
        L.i(line)
        if (!proven && IosV3HostGate.installedForTest()) {
            // A registered host that did not measure/lay out as the block cannot draw it without
            // hiding the stock children. Fail silent: restore the whole stock bar.
            runCatching { onHostUnproven(host) }
        }
    }

    @Synchronized
    private fun onHostUnproven(host: View) {
        if (!active || attachedHost !== host) return
        addFailure("battery:host_unproven")
        reason = "host_unproven"
        val failedRoot = attachedRoot
        val failedShape = holdShape(attachedSurface ?: surface, attachedNode)
        if (failedRoot != null) {
            holdFailedRoot = failedRoot
            holdFailedReason = "host_unproven"
        }
        if (failedShape != null) {
            holdFailedShape = failedShape
            holdLatchOnce.once("hold-latch:set:$failedShape") {
                L.i("v3 hold latch: shape=$failedShape state=set")
            }
        }
        runCatching { detachAttachment() }
    }

    /**
     * A Compose or structural node that draws other icons cannot be a dedicated battery host.
     *
     * R31g2: a battery-only Compose node *is* a valid host. AOSP 17's only anchor is
     * `ComposeView#battery_meter_composable_view 80x34`, which draws nothing but the battery; the old
     * "every Compose node is shared" rule left the module at `node_shared` with the stock surface
     * intact. A Compose node is accepted only when it is battery-specific by id/class **and** its bounds
     * are a battery slot (not the full row, no overlap with the signal/wifi cluster). A shared
     * icon-cluster Compose node (e.g. `status_bar_icons`, or a class that names the strip) keeps stock.
     */
    private fun isSharedHost(node: IosV3BatteryNode): Boolean {
        if (node.kind == IosV3BatteryKind.COMPOSE) return isSharedComposeHost(node)
        val group = node.view as? ViewGroup ?: return false
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child.visibility != View.VISIBLE) continue
            val name = IosV3NodeNames.typeName(child).lowercase()
            val id = IosV3NodeNames.idName(child).lowercase()
            if (SHARED_HOST_TOKENS.any { token -> name.contains(token) || id.contains(token) }) {
                return true
            }
        }
        return false
    }

    /**
     * A Compose node is shared unless its id/class names the battery and its measured bounds stay in
     * the battery slot. A cached node (`laidOut=false`) was already accepted by shape, so only the
     * name rule applies to it; a fresh find always has real bounds to check.
     */
    private fun isSharedComposeHost(node: IosV3BatteryNode): Boolean {
        val name = IosV3NodeNames.typeName(node.view).lowercase()
        val id = IosV3NodeNames.idName(node.view).lowercase()
        val batterySpecific = id.contains("battery") || name.contains("battery")
        val sharedShape = COMPOSE_SHARED_TOKENS.any { token ->
            id.contains(token) || name.contains(token)
        }
        if (!batterySpecific || sharedShape) return true
        return spansIconCluster(node)
    }

    /**
     * True when a laid-out Compose node is not a battery slot: it fills the row or crosses into the
     * sibling signal/wifi cluster. A battery-only Compose view is narrower than the row and sits clear
     * of the cluster; a shared node (battery plus signal/wifi) spans both.
     */
    private fun spansIconCluster(node: IosV3BatteryNode): Boolean {
        val view = node.view
        val row = node.row
        if (!node.laidOut || view.width <= 0 || view.height <= 0) return false
        if (row.width > 0 && view.width >= row.width) return true
        for (index in 0 until row.childCount) {
            val child = row.getChildAt(index)
            if (child === view) continue
            if (!IosV3BatteryFinder.isIconContainer(child)) continue
            if (child.width <= 0 || child.height <= 0) continue
            val overlap = minOf(view.right, child.right) - maxOf(view.left, child.left)
            if (overlap > HOST_CLUSTER_OVERLAP_TOLERANCE_PX) return true
        }
        return false
    }

    private fun ensureSource(): IosV3StateSource = source ?: IosV3StateSource(
        gatewayFactory(),
        surface,
        lowThreshold = lowThreshold,
        executor = stateExecutor
    ).also { source = it }

    /**
     * Measures and caches the stock Wi-Fi/mobile drawn ink. A null measurement leaves the cache
     * intact: after the hide pass those stock icons are gone, so re-measuring must never erase the
     * value the resolver keeps using across state passes. A new attach/row rebind calls this again.
     */
    internal fun remeasureStockInk(root: View, battery: View) {
        val ink = runCatching { IosV3Ink.measure(root, battery) }.getOrNull() ?: return
        // R30 review fix 3: ink() returns an intrinsic/view/leaf fallback when rasterisation fails, so a
        // rebind after the hide must never replace a good alpha measurement with a box value. Only an
        // alpha measurement may overwrite an existing cache; a fallback is used only when the cache is
        // still empty. A null/failed measurement returns above and keeps the cache.
        if (ink.px > 0 && (ink.source == INK_SOURCE_ALPHA || measuredStockInk == null)) {
            measuredStockInk = ink.px
        }
        measuredBoxPx = battery.height.takeIf { it > 0 }
            ?: ink.boxPx.takeIf { it > 0 }
            ?: measuredBoxPx
    }

    /** Test-only read of the cached stock ink so a rebind cannot silently overwrite it. */
    internal fun measuredStockInkForTest(): Int? = measuredStockInk

    private fun resolver(): IosV3SizeResolver =
        resolver ?: IosV3SizeResolver(
            systemUiPackage,
            // R30: the cached ink wins; the old stock-height seam stays as a fallback for tests that
            // attach without a live stock icon row (production passes null here).
            { measuredStockInk ?: stockHeightProvider() },
            { measuredBoxPx }
        ).also { resolver = it }

    /**
     * R31 fix 5: the single size resolution used by attach/onState/applyLayout/setPercentInside.
     *
     * A non-HOME surface reuses the owner's size (home first, else the first measured surface). A
     * surface with no owner resolves its own stock ink. Every own STOCK_INK resolution is published to
     * the sink so the next surface can reuse it. NONE means no stock ink was measurable anywhere; the
     * caller refuses to attach and the stock icons stay whole.
     */
    private fun resolvedSize(): IosV3Size {
        if (surface != IosV3Surface.HOME) {
            val owner = runCatching { sizeOwnerProvider() }.getOrNull()
            if (owner != null && owner.source != IosV3SizeSource.NONE) {
                val reused = owner.copy(
                    ownerSurface = owner.ownerSurface.takeIf { it != "-" } ?: "first",
                    reusedBy = surfaceKey()
                )
                resolver().logOnce(reused, surfaceKey())
                return reused
            }
        }
        val own = resolver().resolve(appContext, barRootProvider(), clockViewProvider())
        val size = if (own.source == IosV3SizeSource.STOCK_INK) {
            own.copy(
                ownerSurface = if (surface == IosV3Surface.HOME) "home" else "first",
                reusedBy = surfaceKey()
            )
        } else {
            own
        }
        if (size.source == IosV3SizeSource.STOCK_INK) {
            runCatching { sizeOwnerSink(size, surface) }
        }
        resolver().logOnce(size, surfaceKey())
        return size
    }

    /** The size identity: an owner-size change must remeasure the same block without recreation. */
    private fun sizeKey(size: IosV3Size): String =
        "${size.source}:${size.inkPx ?: 0}:${size.boxPx ?: 0}:" +
            "${size.ownerSurface}:${size.reusedBy}"

    private fun placementApplier(): IosV3PlacementApplier =
        applier ?: IosV3PlacementApplier(surfaceKey()).also { applier = it }

    private fun density(): Float =
        appContext.resources?.displayMetrics?.density?.takeIf { it.isFinite() && it > 0f } ?: 1f

    /** True when [view] is [root] or one of its descendants (a replaced anchor is not re-used). */
    private fun isInRoot(view: View, root: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node === root) return true
            node = node.parent as? View
        }
        return false
    }

    private fun endAligned(parent: ViewGroup): Boolean {
        val gravity = when (parent) {
            is LinearLayout -> parent.gravity
            else -> Gravity.RIGHT
        }
        return IosV3PlacementModel.endAligned(gravity)
    }

    private fun surfaceKey(): String = surface.name.lowercase()

    /** One hide pass: each piece's route/reason plus every named refusal. */
    private data class IosV3HidePass(
        val routes: Map<String, String>,
        val reasons: Map<String, String>,
        val failures: List<String>
    )

    private companion object {
        /** R30 fix 3: the only ink source that may overwrite an already measured cache. */
        const val INK_SOURCE_ALPHA = "alpha"

        /** The slots the block replaces; airplane is deliberately absent (system-owned). */
        val HIDE_PIECES = listOf("battery", "wifi", "mobile", "data")

        /** Re-evaluated after attach because these views can appear after the battery anchor. */
        val LATE_HIDE_PIECES = listOf("wifi", "mobile", "data")

        /** R31i: the slots the row container owns; the route is recorded as `ignored_slots`. */
        val ROW_IGNORE_PIECES = listOf("wifi", "mobile")

        /** The layout gate preserves the parent's stock end edge, so 2 px is measurement slack. */
        const val HOST_END_TOLERANCE_PX = 2

        /** `ViewGroup.MarginLayoutParams.DEFAULT_MARGIN_RELATIVE` is not public. */
        const val DEFAULT_MARGIN_RELATIVE = Int.MIN_VALUE

        /** A host child with one of these shapes means the node also draws non-battery icons. */
        val SHARED_HOST_TOKENS = listOf(
            "wifi", "mobile", "signal", "airplane", "bluetooth", "clock", "carrier", "alarm"
        )

        /**
         * A Compose id/class with one of these shapes is an icon-cluster/strip node, never a battery
         * slot. `status_bar_icons` is the AOSP shared-node name; the rest are the same strip shapes.
         */
        val COMPOSE_SHARED_TOKENS = SHARED_HOST_TOKENS + listOf(
            "icons", "cluster", "status_bar", "shade_header"
        )

        /** Nothing but the icon cluster may share a pixel row with the battery host. */
        const val HOST_CLUSTER_OVERLAP_TOLERANCE_PX = 2
    }
}
