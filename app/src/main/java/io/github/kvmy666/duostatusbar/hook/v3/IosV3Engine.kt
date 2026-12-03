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
    private var lifecycle: IosV3SurfaceLifecycle? = null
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
     * R31f: the stock cluster's end edge, captured before the hold makes the battery 0x0, and the row's
     * own end. The row proof compares the laid-out block end against this; null means unknown (`-1`).
     */
    private var attachedStockEnd: Int? = null
    private var attachedStockRowEnd: Int? = null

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
        placementApplier()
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
            lastMetrics = metrics
            val layoutParams = block.layoutParams as? ViewGroup.MarginLayoutParams
            if (layoutParams != null) {
                layoutParams.width = metrics.drawWidth
                layoutParams.height = metrics.drawHeight
                block.layoutParams = layoutParams
            }
            block.setBlock(state, metrics, lowThreshold, percentInside)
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
        val block = view ?: return false
        val state = lastState ?: return false
        val size = resolvedSize()
        if (size.source == IosV3SizeSource.NONE) return false
        val sizeKey = sizeKey(size)
        if (root != null && attachedRoot !== root) return false
        // A detached block is not laid out anymore: let the runtime re-attach it instead of poking a
        // view that is not in the hierarchy.
        if (block.parent == null) return false
        // R29/R30 fast path: only skip when this exact placement/config/size was applied *and* the
        // on-screen delta was proven. A pending/failed measurement or an owner-size change must retry.
        if (lastPlacement == placement && lastConfig == config &&
            lastSizeKey == sizeKey && placementApplier().isProven(block, placement)
        ) {
            return true
        }
        return try {
            layoutConfig = config
            val metrics = IosBlockGeometry.measure(
                state,
                size.px,
                density(),
                config,
                percentInside
            )
            lastMetrics = metrics
            val layoutParams = block.layoutParams as? ViewGroup.MarginLayoutParams
            if (layoutParams != null) {
                layoutParams.width = metrics.drawWidth
                layoutParams.height = metrics.drawHeight
                block.layoutParams = layoutParams
            }
            block.setBlock(state, metrics, lowThreshold, percentInside)
            val node = attachedNode ?: return false
            // R31f: the row width before this in-place re-placement, for the device row proof.
            val rowWidthBefore = node.row.width
            placementApplier().apply(
                block,
                node.row,
                placement,
                endAligned(node.row),
                node.row.height
            )
            lastPlacement = placement
            lastConfig = config
            lastSizeKey = sizeKey
            scheduleRowProof(
                surface,
                node.row,
                block,
                rowWidthBefore,
                rowProofKey(block, placement, config)
            )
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
        val block = view
        val node = attachedNode?.view
        val row = attachedNode?.row
        val root = attachedRoot
        val ignoredSlots = hideRoutesSnapshot
            .filterValues { it == "ignored_slots" }
            .keys
            .joinToString(",")
            .ifBlank { "-" }
        return IosV3TraceSnapshot(
            blockVisible = block != null && block.parent != null &&
                block.visibility == View.VISIBLE && block.alpha > 0f,
            blockAlpha = block?.alpha ?: 0f,
            blockBounds = if (block == null) {
                "-"
            } else {
                "${block.left},${block.top}-${block.right},${block.bottom}"
            },
            heldVisibleDescendants = if (node == null) 0 else {
                hider?.heldVisibleDescendants(node) ?: 0
            },
            ignoredSlots = ignoredSlots,
            // Read the state the block was given (lastState) so a partial first frame is visible in a
            // report instead of looking like a rendering bug.
            pieces = lastState?.piecesMask() ?: "-",
            creations = creations,
            reasserts = (lifecycle?.reassertCount(surface) ?: 0) + (hider?.reasserts() ?: 0),
            rowWidth = row?.width ?: -1,
            headerAlpha = root?.alpha ?: -1f,
            ancestorAlpha = ancestorAlpha(block, root)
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
            if (attachedSurface == surface && attachedRoot === parent && view?.parent != null) {
                return AttachResult.Attached
            }
            detachAttachment()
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

        // R31e: the row width before the block is adopted/held. A real attach must leave the block as a
        // measured child and the row stock-equivalent, never a row narrower than the block.
        val rowWidthBefore = node.row.width
        val adoption = lifecycle().adopt(surface, parent, node)
        val block: View
        val baseProof: IosV3ProofData
        when (adoption) {
            is IosV3Adoption.Attached -> {
                block = adoption.block
                baseProof = adoption.proof
            }
            is IosV3Adoption.Same -> {
                block = adoption.block
                baseProof = adoption.proof
            }
            is IosV3Adoption.None -> return refuseAttach(surface, adoption.reason)
        }
        val blockView = block as? IosBlockView
        blockView?.setBlock(state, metrics, lowThreshold, percentInside)
        // R31 fix 1: this attach now owns the tree. A teardown queued by an older attach (a hold
        // failure inside the previous layout pass) sees a stale generation and does not remove it.
        attachGeneration++
        view = blockView
        attached = true
        attachedSurface = surface
        attachedRoot = parent
        attachedNode = node
        reason = "attached"

        placementApplier().apply(
            block,
            node.row,
            placement,
            endAligned(node.row),
            node.row.height
        )
        lastPlacement = placement
        lastConfig = config
        lastSizeKey = sizeKey(size)

        bindWatchers(surface, node, block)

        // R31f: record the stock cluster end BEFORE the hold makes the battery 0x0. On a first attach
        // the battery still has its stock frame; on a Same attach it may already be held, so keep the
        // captured value instead of overwriting it with a zero-width edge.
        val stockEnd = IosV3RowProof.endInWindow(node.view)
        if (stockEnd != null || adoption is IosV3Adoption.Attached) {
            attachedStockEnd = stockEnd
            attachedStockRowEnd = IosV3RowProof.endInWindow(node.row)
        }

        val pass = hidePass(surface, parent, node)
        hideRoutesSnapshot = pass.routes
        hideReasonsSnapshot = pass.reasons
        hideFailuresSnapshot = pass.failures
        // R31c fix 2: a pass that produced no hold failure proves this shape can be attached, so the
        // shape latch no longer applies. (A later async hold failure re-latches it.)
        if (pass.failures.none { it.endsWith(":hold_unproven") }) clearHoldLatches()
        lastProof = buildProof(
            baseProof,
            node,
            pass.routes,
            pass.reasons,
            pass.failures,
            tintSourceSnapshot
        )
        lastProof?.let { emitProof(it) }
        // R31f: one read-only row proof per attach/re-placement, on the device path.
        scheduleRowProof(
            surface,
            node.row,
            block,
            rowWidthBefore,
            rowProofKey(block, placement, config)
        )
        return AttachResult.Attached
    }

    /**
     * Test-only attach: creates the one block view, sizes it once from the current metrics, adds it to
     * [parent] and applies [placement] once. A second call replaces the previous block without leaking.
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
        lastSizeKey = sizeKey(size)
        val block = IosBlockView(appContext)
        val width = metrics?.drawWidth ?: 0
        val height = metrics?.drawHeight ?: 0
        block.layoutParams = ViewGroup.MarginLayoutParams(width, height)
        if (metrics != null) {
            lastMetrics = metrics
            block.setBlock(state, metrics, lowThreshold, percentInside)
        }
        parent.addView(block)
        placementApplier().apply(
            block,
            parent,
            placement,
            endAligned(parent),
            parent.height
        )
        view = block
        attached = true
        return AttachResult.Attached
    }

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
                val metrics = IosBlockGeometry.measure(
                    state,
                    size.px,
                    density(),
                    layoutConfig,
                    percentInside
                )
                lastMetrics = metrics
                view?.setBlock(state, metrics, lowThreshold, percentInside)
            }

            runCatching { hider?.reassertIfNeeded() }
            val verifySurface = attachedSurface
            if (attached && verifySurface != null && lifecycle != null) {
                val root = attachedRoot
                val verified = runCatching { lifecycle?.verify(verifySurface) }.getOrNull()
                // A vendor row replacement returns a new block: rebind the node, watchers and hide pass
                // to it and paint the current state before proving.
                if (verified is IosV3Adoption.Attached) {
                    rebindRow(verifySurface, verified.block)
                }
                val base = when (verified) {
                    is IosV3Adoption.Attached -> verified.proof
                    is IosV3Adoption.Same -> {
                        // R30 fix 4.2: the lifecycle keeps the adopted node on the same row/root, so a
                        // newly visible sibling must not steal the hide pass or replace the anchor.
                        verified.proof
                    }
                    is IosV3Adoption.None -> {
                        // A transient miss fails this proof; never rebuild an `ok` from the last one.
                        addFailure("verify:${verified.reason}")
                        lastProof
                    }
                    null -> lastProof
                }
                val node = attachedNode
                if (base != null && node != null) {
                    val proof = buildProof(
                        base,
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
        runCatching { lifecycle?.releaseAll() }
        lifecycle = null
        runCatching { hider?.restoreAll() }
        hider = null
        runCatching { removeView() }
        attachedSurface = null
        attachedRoot = null
        attachedNode = null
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
        attachedStockRowEnd = null
        rowProofKeys.clear()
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
        val block = view
        val attachedNow = block?.parent != null
        val measured = (block?.width ?: 0) > 0 && (block?.height ?: 0) > 0
        val reasserts =
            (lifecycle?.reassertCountForTest(base.surface) ?: 0) + (hider?.reasserts() ?: 0)
        return base.copy(
            header = IosV3Identity.of(attachedRoot),
            container = IosV3Identity.containerOf(node, attachedRoot),
            hideRoutes = routes,
            hideReasons = reasons,
            hideFailures = failures,
            tintSource = tintSource,
            capsuleFollow = if (block?.parent === node.row) "parent" else "ancestor",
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

    private fun lifecycle(): IosV3SurfaceLifecycle =
        lifecycle ?: IosV3SurfaceLifecycle(
            createBlock = { newBlock() },
            // The lifecycle proof is pending/false; the engine logs only the enriched proof after the
            // measured hide/tint values are folded in.
            onProof = { }
        ).also { lifecycle = it }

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
        // A fresh block has no placement yet; never let the fast path skip applying it.
        lastPlacement = null
        lastConfig = null
        lastSizeKey = null
        creations++
        val block = IosBlockView(appContext)
        val state = lastState
        val metrics = lastMetrics
        block.layoutParams = ViewGroup.MarginLayoutParams(
            metrics?.drawWidth ?: 0,
            metrics?.drawHeight ?: 0
        )
        if (state != null && metrics != null) {
            block.setBlock(state, metrics, lowThreshold, percentInside)
        }
        return block
    }

    private fun removeView() {
        val block = view ?: return
        runCatching { applier?.restore() }
        runCatching { (block.parent as? ViewGroup)?.removeView(block) }
        runCatching { block.teardown() }
        view = null
        attached = false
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
    }
}
