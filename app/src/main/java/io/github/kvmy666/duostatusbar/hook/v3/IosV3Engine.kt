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
    val reason: String
)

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
    private val percentInside: Boolean = false,
    private val lowThreshold: Int = IosMapping.FALLBACK_LOW_THRESHOLD,
    private val systemUiClassLoader: ClassLoader = context.classLoader,
    private val userListProvider: () -> Set<String>? = { null },
    private val hideUserValue: () -> String? = { null },
    private val hideFactory: (ClassLoader) -> IosV3HideController = {
        XposedIosV3HideController(it) { hideUserValue() }
    }
) {

    private val appContext: Context = context.applicationContext ?: context
    private val refusalOnce = LogOnce()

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

    private var layoutConfig: IosV3LayoutConfig = IosV3LayoutConfig()
    private var lastState: IosV3BlockState? = null
    private var lastMetrics: IosV3Metrics? = null
    private var selectedSize: IosV3Size = IosV3Size(IosV3SizeSource.NONE, 0f, "none")

    private var active: Boolean = false
    private var attached: Boolean = false
    private var hideAvailable: Boolean = false
    private var hideActive: Boolean = false
    private var reason: String = "stopped"

    /**
     * Builds the runtime only in [Mode.IOS]. Returns false (with one refusal line) in every other mode;
     * it never throws into System UI. A second call while active is a no-op success.
     */
    @Synchronized
    fun start(): Boolean {
        if (active) return true
        val mode = ModeKeyController.current()
        if (mode != Mode.IOS) {
            reason = "mode_${mode.name.lowercase()}"
            refusalOnce.once(reason) { L.i("v3 engine: refused reason=$reason") }
            return false
        }

        val stateSource = source ?: IosV3StateSource(
            gatewayFactory(),
            surface,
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
        val hideController = hide
        hide = null
        hideActive = false
        hideAvailable = false
        runCatching { hideController?.deactivate() }
        runCatching { removeView() }
        applier = null
        lastState = null
        lastMetrics = null
        selectedSize = IosV3Size(IosV3SizeSource.NONE, 0f, "none")
        active = false
        attached = false
        reason = "stopped"
    }

    /** Records the live bar tint; forwarded while active and ignored otherwise (no redraw). */
    @Synchronized
    fun setTint(tint: Int) {
        if (!active) return
        source?.updateTint(tint)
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
        reason = reason
    )

    /**
     * Refuses every vendor attach until R28 proves the point. Constructs no view and does not touch
     * [parent]. The future contract is documented on the class.
     */
    fun attach(
        surface: IosV3Surface,
        parent: ViewGroup,
        anchor: View?,
        placement: IosV3Placement = IosV3Placement.NONE,
        config: IosV3LayoutConfig = IosV3LayoutConfig()
    ): AttachResult = AttachResult.Refused(ATTACH_POINT_UNVERIFIED)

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
        val size = resolver().resolve(appContext, barRootProvider(), clockViewProvider())
        selectedSize = size
        val metrics = if (size.source != IosV3SizeSource.NONE) {
            IosBlockGeometry.measure(state, size.px, density(), config, percentInside)
        } else {
            null
        }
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

    private fun onState(state: IosV3BlockState) {
        // This runs on a SystemUI callback thread: nothing may escape from here.
        try {
            lastState = state
            val resolver = resolver()
            val size = resolver.resolve(appContext, barRootProvider(), clockViewProvider())
            resolver.logOnce(size, surfaceKey())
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

            applyHide()
        } catch (_: Throwable) {
        }
    }

    /**
     * The list is global: only a proven block on every surface may add the owned slots. A null user
     * list means the owner is not wired, so hide stays inactive rather than restoring an empty list
     * over the user's real `icon_blacklist`.
     */
    private fun applyHide() {
        val hideController = hide ?: return
        val userList = userListProvider()
        if (userList == null) {
            if (hideActive) {
                hideController.deactivate()
                hideActive = false
            }
            return
        }
        val plan = IosV3HidePlan(
            userList = userList,
            owned = IosV3HidePlan.IOS_OWNED.toSet(),
            enabled = true,
            provenOnAllSurfaces = surfaceProver()
        )
        if (plan.active) {
            hideController.activate(plan)
            hideActive = true
        } else if (hideActive) {
            hideController.deactivate()
            hideActive = false
        }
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
        executor = stateExecutor
    ).also { source = it }

    private fun resolver(): IosV3SizeResolver =
        resolver ?: IosV3SizeResolver(systemUiPackage) { stockHeightProvider() }
            .also { resolver = it }

    private fun placementApplier(): IosV3PlacementApplier =
        applier ?: IosV3PlacementApplier(surfaceKey()).also { applier = it }

    private fun density(): Float =
        appContext.resources?.displayMetrics?.density?.takeIf { it.isFinite() && it > 0f } ?: 1f

    private fun endAligned(parent: ViewGroup): Boolean {
        val gravity = when (parent) {
            is LinearLayout -> parent.gravity
            else -> Gravity.RIGHT
        }
        return IosV3PlacementModel.endAligned(gravity)
    }

    private fun surfaceKey(): String = surface.name.lowercase()

    private companion object {
        /** The one reason an attach returns until R28 measures the vendor point. */
        const val ATTACH_POINT_UNVERIFIED = "attach_point_unverified"
    }
}
