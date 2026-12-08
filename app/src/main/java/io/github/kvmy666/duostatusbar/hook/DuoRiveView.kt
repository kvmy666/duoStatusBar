package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.content.ContextWrapper
import android.graphics.SurfaceTexture
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import app.rive.runtime.kotlin.RiveAnimationView
import app.rive.runtime.kotlin.core.Alignment
import app.rive.runtime.kotlin.core.Direction
import app.rive.runtime.kotlin.core.Fit
import app.rive.runtime.kotlin.core.Loop
import app.rive.runtime.kotlin.core.RendererType
import app.rive.runtime.kotlin.core.ViewModelInstance
import app.rive.runtime.kotlin.renderers.Renderer
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.RiveInit
import io.github.kvmy666.duostatusbar.DeviceFacts
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import java.util.concurrent.atomic.AtomicBoolean


/** Gives an injected view a stable, non-NO_ID id exactly once, before it is added to a parent. */
internal fun ensureInjectedViewId(view: View, parent: ViewGroup?) {
    if (view.id == View.NO_ID) view.id = View.generateViewId()
    if (!BuildConfig.DEBUG || parent == null) return
    // The measured crash was ConstraintSet.clone() refusing a child with NO_ID. The assignment above
    // prevents it; this detector reports the remaining unsafe case (a duplicate id in the same parent)
    // without changing the injected hierarchy.
    if (view.id == View.NO_ID) {
        L.w("injected view has NO_ID in ${parent.javaClass.simpleName}")
        return
    }
    for (i in 0 until parent.childCount) {
        val sibling = parent.getChildAt(i)
        if (sibling !== view && sibling.id == view.id) {
            L.w("injected view shares id ${view.id} in ${parent.javaClass.simpleName}")
            return
        }
    }
}

/** The module's own package: it owns `R.styleable.RiveAnimationView_*` and the `res/raw` drawings. */
internal const val MODULE_PACKAGE = "io.github.kvmy666.duostatusbar"

/** The raw drawing for [designStyle]; an unknown value keeps the classic drawing. Pure and testable. */
internal fun rawResourceFor(designStyle: String?): Int =
    if (DuoPrefs.normalizeDesignStyle(designStyle) == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo

/**
 * Reads the selected drawing from the module APK through the module's own resource table.
 *
 * R8/resource shrinking renames `res/raw/duo.riv` to a short name (`res/zy.riv` on 1.0.1), so reading
 * by path silently fails and the element quietly falls back to Canvas. `openRawResource` resolves the
 * id, not the name, so the rename cannot break it (M8/M16). Shared by the SystemUI view and the
 * offscreen renderer, so both load the same bytes the same way; returns null on any failure.
 */
internal fun moduleRiveBytes(context: Context, designStyle: String): ByteArray? {
    val resource = rawResourceFor(designStyle)
    return try {
        val moduleContext = context.createPackageContext(MODULE_PACKAGE, 0)
        moduleContext.resources.openRawResource(resource).use { it.readBytes() }
    } catch (t: Throwable) {
        L.e("Rive asset $designStyle unreadable: ${t.javaClass.simpleName}: ${t.message}")
        null
    }
}

/**
 * The module's `createPackageContext` result, with a non-null application context.
 *
 * In the SystemUI process the module package's `Application` is never created, so the package context's
 * `getApplicationContext()` is null. The Rive builder dereferences it (`Builder(application ?: context)`),
 * which threw `getApplicationContext(...) must not be null` on every boot. Returning this wrapper keeps
 * the module's resources (the `R.styleable.RiveAnimationView_*` ids and `res/raw`) while satisfying the
 * library's non-null expectation.
 */
internal class ModuleContext(base: Context) : ContextWrapper(base) {
    override fun getApplicationContext(): Context = this
}

/**
 * The Duo element (the real one), drawn by Rive inside the SystemUI process.
 *
 * `RiveAnimationView` is embedded in a `FrameLayout` so the status-bar side owns the bounds while Rive
 * owns the drawing. The builder is used instead of `setRiveBytes` for one non-negotiable reason: the
 * **renderer type must be explicit**. `RiveAnimationView` is a `TextureView`-based surface, and leaving
 * the type unset makes the runtime read `Rive.defaultRendererType` — the static that `Rive.init` fails
 * to assign inside SystemUI, and the null that segfaulted the first Phase 3 attempt (see [RiveInit]).
 * Passing `RendererType.Canvas` means the type cannot be null whatever that static holds.
 *
 * `Fit.CONTAIN` keeps the element square whatever shape the ROM's slot is: the measured slot is 83x61 px,
 * so the ring scales to the 61 px height and centres, instead of being stretched into an oval.
 *
 * Every step is guarded: if anything here fails the stock status bar stays exactly as it was (FR-21).
 */
internal class DuoRiveView(
    context: Context,
    part: DuoPart = DuoPart.ALL,
    designStyle: String = DuoPrefs.DESIGN_OLD
) : FrameLayout(context), DuoElement {

    internal val designStyle: String = DuoPrefs.normalizeDesignStyle(designStyle)

    /**
     * The stage this view was created for, supplied by the host. Used only to label the diagnostic
     * failure line; it never changes behaviour. Avoids a provider read from inside the view.
     */
    internal var diagnosticStage: Int = DuoGuard.RIVE

    private var rive: RiveAnimationView? = null
    private var viewModelInstance: ViewModelInstance? = null

    /**
     * The view model paired with Rive's file lock, so every write serializes with the renderer's advance
     * (see [DuoBinder] for the `ConcurrentModificationException` this prevents).
     */
    private var binding: DuoBinding? = null
    private var started = false
    private var polls = 0
    private var lateRetryTried = false
    private var pendingVisual: DuoVisual? = null
    private var assetLogged = false

    /** One-shot: only the first structured failure writes the full device/surface log line. */
    private val failureLogged = AtomicBoolean(false)

    /** The newest snapshot. The fill animation draws intermediates of this, not a second source. */
    private var targetVisual: DuoVisual? = null

    /** Grows a gray signal dot into the white Do Not Disturb crescent. See [DotMoonMotion]. */
    private val motion = DotMoonMotion()
    private var ticking = false
    private val tick = Runnable {
        ticking = false
        val target = binding ?: return@Runnable
        pump(target)
    }

    /** The last snapshot asked for, so an identical one is skipped. Fill frames are not stored here. */
    private var lastVisual: DuoVisual? = null
    private var lastPart: DuoPart = part

    /**
     * Which group this view draws. Changing it replays the last snapshot, so turning the split
     * layout on hides the inner icons in the ring's view without waiting for the next status tick.
     */
    override var part: DuoPart = part
        set(value) {
            if (field == value) return
            field = value
            val current = lastVisual ?: return
            lastVisual = null
            render(current)
        }
    private val readyActions = ArrayList<() -> Unit>()
    private val failedActions = ArrayList<() -> Unit>()

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Whether the renderer should be advancing at all. False while the element is off screen, so the
     * looping state machine cannot keep drawing into a hidden view.
     */
    private var renderActive = true

    /**
     * Stops the renderer once a burst of changes has settled.
     *
     * The state machine's idle animations loop forever, so the renderer never goes idle on its own and
     * advances/draws at frame rate for the life of the SystemUI process — the reported 130 mAh drain
     * (vs the ~15 mAh baseline) that had nothing to do with the screen being on. Every snapshot and
     * reveal restarts it; a short quiet period after the last one stops it again, so animation still
     * plays but a static element costs nothing.
     */
    private val idleStop = Runnable {
        try {
            val renderer = rive?.artboardRenderer
            if (renderer?.isPlaying == true) {
                renderer.stop()
                L.i("Rive renderer paused (idle)")
            }
        } catch (t: Throwable) {
            L.w("renderer idle stop: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    override val ui: View get() = this

    override val rendererName: String get() = "Rive"

    /** True once the drawing is live; the host uses this to decide whether it may hide stock icons. */
    override val isReady: Boolean get() = viewModelInstance != null

    /**
     * Both `duo.riv` and `duo_old.riv` contain the middle airplane, so a live Rive view can draw it.
     * The host still checks [part]: a RING-only split view does not draw the middle.
     */
    override val drawsMiddleAirplane: Boolean get() = true

    /**
     * Builds the view and returns true when the *runtime* is usable. It deliberately does **not** require
     * the view model instance yet: Rive binds the state machine's instance only after the view has been
     * attached to a window, and at this point the element has not been added to the status bar. Reading it
     * here is what made the module fall back to Canvas on every attempt - the instance was always null,
     * not because the asset was wrong. [onReady] reports the real, later readiness.
     */
    override fun start(): Boolean {
        if (started) return true
        started = true
        return try {
            // False means the runtime is not usable here; the host falls back to the no-native view.
            if (!RiveInit.ensure(context)) {
                L.e("Rive runtime unavailable - not creating a Rive view")
                noteFailure("runtime", "RiveInit.ensure=false")
                return false
            }
            val bytes = loadRiveBytes() ?: return false

            // The builder and the view it creates are their own failure boundary: the Rive
            // XML-attribute constructor resolves the module's styleable ids against whichever theme it
            // is given, so a failure here is a builder problem, not a start/render problem.
            val view = try {
                // A foreign styleable resource id must be resolved against the package that defines it.
                // `RiveAnimationView.Builder(context)` with the host SystemUI context makes the Rive
                // constructor resolve `R.styleable.RiveAnimationView_riveFit` against SystemUI's
                // resources, where it can read an arbitrary value (measured 0xE6FFFFFF, a translucent
                // white ARGB colour, as a fit index) before `.setFit(Fit.CONTAIN)` below can run. The
                // module package context is the one that owns the id, exactly like `loadRiveBytes()`.
                val module = moduleContext()
                if (module == null) {
                    L.w("rive module context unavailable - building with the host context")
                    RiveBindReport.record(
                        "builder-context",
                        "createPackageContext($MODULE_PACKAGE) failed"
                    )
                }
                val builder = RiveAnimationView.Builder(module ?: context)
                    .setRendererType(RendererType.Canvas)
                    .setResource(bytes)
                    .setArtboardName(ARTBOARD)
                    .setStateMachineName(STATE_MACHINE)
                    .setFit(Fit.CONTAIN)
                    .setAlignment(Alignment.CENTER)
                    .setAutoplay(true)
                    .setAutoBind(true)
                    .setShouldLoadCDNAssets(false)
                    // Touch feedback is not needed from Rive: any gesture the user asks for is handled one
                    // level up and handed to Auto Expand. Letting Rive consume touches would swallow it.
                    .setTouchPassThrough(true)
                GuardedRiveView(builder)
            } catch (t: Throwable) {
                L.e("rive builder failed: ${t.javaClass.simpleName}: ${t.message}")
                noteFailure(
                    classifyStartFailure(t, duringBuild = true),
                    "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
                )
                return false
            }
            ensureInjectedViewId(view, this)
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            rive = view

            pollForInstance()
            true
        } catch (t: Throwable) {
            L.e("start failed: ${t.javaClass.simpleName}: ${t.message}")
            noteFailure(
                classifyStartFailure(t),
                "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
            )
            false
        }
    }

    override fun onReady(action: () -> Unit) {
        if (isReady) action() else readyActions.add(action)
    }

    override fun onFailed(action: () -> Unit) {
        failedActions.add(action)
    }

    /**
     * The state machine appears some time after the view is attached to a window, so it is polled rather
     * than assumed. On success every waiter runs once; on exhaustion the host is told, so it can fall back
     * to Canvas instead of leaving an empty slot.
     */
    private fun pollForInstance(delayMs: Long = POLL_MS) {
        postDelayed({
            // teardown() clears both fields; a disposed view must not keep polling (or bind late).
            if (!started || rive == null) return@postDelayed
            if (viewModelInstance != null) return@postDelayed
            try {
                val machine = rive?.stateMachines?.firstOrNull()
                val found = machine?.viewModelInstance
                if (found != null) {
                    viewModelInstance = found
                    binding = DuoBinder.bind(found, rive?.file?.lock)
                    // The state machine must actually be running: a data bind only applies while one is,
                    // and the render loop only runs while the renderer is playing. With `autoplay` alone
                    // the machine sat idle (`playingStateMachines=0`), so live changes were written but
                    // never drawn - the element only ever showed its bind-time frame. Start it explicitly.
                    rive?.play(STATE_MACHINE, Loop.LOOP, Direction.AUTO, true, true)
                    // The bind and the state machine are live; any earlier failure belongs to a previous
                    // attempt and must not be reported as the current Rive state.
                    RiveBindReport.clear()
                    renderActive = true
                    scheduleIdleStop()
                    L.i("Duo view ready (machines=${rive?.stateMachines?.size}, " +
                            "playing=${rive?.playingStateMachines?.size}, inputs=${machine.inputNames}" +
                            (if (lateRetryTried) ", lateRetry=true" else "") + ")")
                    pendingVisual?.let { render(it) }
                    pendingVisual = null
                    readyActions.toList().forEach { it() }
                    readyActions.clear()
                    failedActions.clear()
                } else if (++polls < MAX_POLLS) {
                    pollForInstance()
                } else if (lateRetryDue(polls, MAX_POLLS, lateRetryTried)) {
                    lateRetryTried = true
                    L.w("no view model instance after $MAX_POLLS polls - one late retry in ${LATE_RETRY_MS}ms")
                    pollForInstance(LATE_RETRY_MS)
                } else {
                    val late = if (lateRetryTried) " + one late retry" else ""
                    L.w("no view model instance after $MAX_POLLS polls$late - Rive element did not bind")
                    noteFailure("poll", "no view model instance after $MAX_POLLS polls$late")
                    failedActions.toList().forEach { it() }
                    readyActions.clear()
                    failedActions.clear()
                }
            } catch (t: Throwable) {
                L.w("instance poll: ${t.javaClass.simpleName}: ${t.message}")
                if (++polls < MAX_POLLS) {
                    pollForInstance()
                } else if (lateRetryDue(polls, MAX_POLLS, lateRetryTried)) {
                    lateRetryTried = true
                    L.i("instance poll failed after $MAX_POLLS polls - one late retry in ${LATE_RETRY_MS}ms")
                    pollForInstance(LATE_RETRY_MS)
                } else {
                    val late = if (lateRetryTried) " + one late retry" else ""
                    noteFailure("poll", "instance poll: ${t.javaClass.simpleName}: ${t.message.orEmpty()} after $MAX_POLLS polls$late")
                    failedActions.toList().forEach { it() }
                }
            }
        }, delayMs)
    }

    /** Pushes a full state snapshot into the drawing. Never throws. */
    override fun render(v: DuoVisual) {
        // Before the instance binds there is nothing to write to. Remember the newest state and replay
        // it once the machine is live. That replay must not count as already drawn: the file's own first
        // frame is a full ring reading "100", and marking this snapshot done would leave that frame up
        // until the next status change. A new icon-cluster view hits this every time split mode turns on.
        val target = binding ?: run { pendingVisual = v; return }
        // An identical snapshot changes nothing on screen, and each real write also re-wakes the Rive
        // renderer (`artboardRenderer.start()` below). Skipping repeats is what keeps the element from
        // re-rendering on every status-bar layout pass, which was a steady battery drain.
        if (v == lastVisual && part == lastPart) return
        lastVisual = v
        lastPart = part
        // R36 P0: one timing line per real ring-content change, never per frame (default off).
        DuoProbe.snapshot(rive as? TextureView)
        targetVisual = v
        pump(target)
    }

    /**
     * Writes the current fill frame. While a gray dot is still becoming a moon, arms the next frame
     * so the renderer stays awake until the fill finishes — an idle pause mid-way would freeze it.
     */
    private fun pump(target: DuoBinding) {
        val next = targetVisual ?: return
        val shown = part.apply(motion.push(next, SystemClock.uptimeMillis()))
        val failures = try {
            target.apply(shown)
        } catch (t: Throwable) {
            L.e("render failed: ${t.javaClass.simpleName}: ${t.message}")
            noteFailure("render", "${t.javaClass.simpleName}: ${t.message.orEmpty()}")
            return
        }
        if (failures > 0) {
            L.w("$failures of ${DuoBinder.PROPERTY_COUNT} properties did not bind")
            noteFailure("bind", "$failures of ${DuoBinder.PROPERTY_COUNT} properties did not bind")
        }
        // The writes land in the view model, but the drawing only follows if the renderer is running -
        // and the renderer's loop stops once the state machine settles into a hold state (measured:
        // `isPlaying=false` after the first frame, so every later change was written and never drawn).
        // `start()` is the renderer's own "run the loop" call and is idempotent (`if (isPlaying) return`),
        // so asking for it on every snapshot is cheap and keeps the element live (FR-16/FR-06). It is
        // then paused again after a quiet period, so a looping idle animation cannot drain the battery.
        if (renderActive) {
            startRenderer()
            scheduleIdleStop()
            if (motion.running && !ticking) {
                ticking = true
                handler.postDelayed(tick, FRAME_MS)
            }
        }
    }

    /** Starts or stops the renderer; see the field and [idleStop]. */
    override fun setRenderActive(active: Boolean) {
        renderActive = active
        if (active) {
            startRenderer()
            val target = binding
            if (target != null && motion.running) pump(target) else scheduleIdleStop()
        } else {
            handler.removeCallbacks(idleStop)
            handler.removeCallbacks(tick)
            ticking = false
            try {
                rive?.artboardRenderer?.stop()
            } catch (t: Throwable) {
                L.w("renderer stop: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun startRenderer() {
        try {
            rive?.artboardRenderer?.start()
        } catch (t: Throwable) {
            L.w("renderer start: ${t.javaClass.simpleName}: ${t.message}")
            noteFailure("renderer", "start: ${t.javaClass.simpleName}: ${t.message.orEmpty()}")
        }
    }

    /**
     * B3: remembers the newest failure and writes one structured line the first time, carrying the
     * facts a HyperOS/Vector report needs. Never throws; the Canvas fallback is unchanged.
     */
    private fun noteFailure(reason: String, detail: String) {
        try {
            RiveBindReport.record(reason, detail)
            if (!failureLogged.compareAndSet(false, true)) return
            val failure = RiveBindReport.last() ?: return
            val stage = diagnosticStage
            L.w(
                riveFailureLogLine(
                    failure,
                    polls = polls,
                    attached = isAttachedToWindow,
                    hardware = isHardwareAccelerated,
                    width = width,
                    height = height,
                    fallbackRenderer = "Canvas",
                    selinux = DeviceFacts.selinux(),
                    stage = stage
                )
            )
        } catch (_: Throwable) {
            // A diagnostic must never be the reason the bar dies.
        }
    }

    /** (Re)arms the idle pause. No-op while the element is off screen. */
    private fun scheduleIdleStop() {
        handler.removeCallbacks(idleStop)
        if (!renderActive) return
        handler.postDelayed(idleStop, IDLE_MS)
    }

    /** Re-fires the reveal (screen on, unlock, first attach). Never throws. */
    override fun reveal(ms: Int) {
        val target = binding ?: run {
            L.w("reveal skipped - no view model instance yet")
            return
        }
        L.i("reveal fired (${ms}ms)")
        try {
            // One number is both the trigger and the duration: the machine fires on a non-zero value, so
            // it has to be cleared or it re-fires the moment the arrival ends. Clearing early is what
            // makes it fire once - the machine has already latched the state by then.
            target.requestReveal(ms)
            postDelayed({ target.requestReveal(0) }, DuoBinder.REVEAL_CLEAR_MS)
            if (renderActive) {
                startRenderer()
                scheduleIdleStop()
            }
        } catch (t: Throwable) {
            L.e("reveal failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** R41-B1: last-draw evidence for the facts collector; super first, then one timestamp write. */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        SurfaceFacts.noteDraw(this)
    }

    override fun teardown() {
        try {
            handler.removeCallbacks(idleStop)
            handler.removeCallbacks(tick)
            rive?.stop()
            removeAllViews()
        } catch (_: Throwable) {
        }
        rive = null
        viewModelInstance = null
        binding = null
        pendingVisual = null
        targetVisual = null
        ticking = false
        lastVisual = null
        lastPart = DuoPart.ALL
        readyActions.clear()
        failedActions.clear()
        renderActive = false
        started = false
        polls = 0
        lateRetryTried = false
        failureLogged.set(false)
    }

    // ------------------------------------------------------------------------------------ binding
    // Property names and writes live in DuoBinder, shared with the in-app preview so the two surfaces
    // cannot disagree about what they are showing.

    // ---------------------------------------------------------------------- asset loading

    /**
     * The module's own context, which owns `R.styleable.RiveAnimationView_*` and the `res/raw` resources.
     *
     * Never throws: a missing module context leaves the caller on the host context (the old path)
     * instead of aborting the element.
     */
    private fun moduleContext(): Context? = try {
        ModuleContext(context.createPackageContext(MODULE_PACKAGE, 0))
    } catch (t: Throwable) {
        L.w("rive module context: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    /**
     * Reads the selected drawing from the module APK through the module's own resource table.
     *
     * R8/resource shrinking renames `res/raw/duo.riv` to a short name (`res/zy.riv` on 1.0.1), so
     * reading by path silently fails and the element quietly falls back to Canvas. `openRawResource`
     * resolves the id, not the name, so the rename cannot break it.
     */
    private fun loadRiveBytes(): ByteArray? {
        val resource = rawResourceFor(designStyle)
        if (!assetLogged) {
            assetLogged = true
            L.i("Rive asset: $designStyle (res 0x${resource.toString(16)})")
        }
        val bytes = moduleRiveBytes(context, designStyle)
        if (bytes == null) noteFailure("asset", "$designStyle: unreadable")
        return bytes
    }

    companion object {
        private const val TAG = "DuoSB"
        private const val ARTBOARD = "Duo"
        private const val STATE_MACHINE = "Duo"

        // The instance binds a few frames after the view is attached; 25 x 100 ms mirrors the app preview,
        // which is where this timing was first measured.
        private const val POLL_MS = 100L
        private const val MAX_POLLS = 25

        /** One late poll after the normal budget, for a cold SystemUI that binds just past it. */
        private const val LATE_RETRY_MS = 1_000L

        /** Whether the single late poll is still available: normal budget spent and not yet tried. */
        internal fun lateRetryDue(polls: Int, maxPolls: Int, lateTried: Boolean): Boolean =
            polls >= maxPolls && !lateTried

        /**
         * A closed set of start-failure reasons, so a report names the failing step instead of the
         * generic `start`.
         *
         * The measured fit failure is a `IndexOutOfBoundsException` whose message carries the value the
         * Rive builder read from the wrong resource table (`Invalid Fit index value -419430401`); that is
         * always the builder's styleable lookup, so it gets its own token. Everything else thrown while
         * the builder or its view is created is `builder`; anything thrown later (attach, poll kick-off)
         * stays `start`.
         */
        internal fun classifyStartFailure(t: Throwable, duringBuild: Boolean = false): String =
            when {
                t is IndexOutOfBoundsException &&
                    t.message?.contains("Invalid Fit index") == true -> "builder-fit"
                duringBuild -> "builder"
                else -> "start"
            }

        /** Idle time after the last change before the renderer is paused (see [idleStop]). */
        private const val IDLE_MS = 3_000L

        /** How often a dot-to-moon fill writes the next frame. */
        private const val FRAME_MS = 16L
    }
}


/**
 * A [RiveAnimationView] that waits for Rive's canvas worker before the Surface is released.
 *
 * rive-android 10.2.0 releases the Java [android.view.Surface] on the UI thread as soon as the
 * texture is lost or resized (`onSurfaceTextureDestroyed`, and `onSurfaceTextureSizeChanged`,
 * which calls `onSurfaceTextureAvailable`). The draw runs on a shared worker thread and calls
 * `Surface.lockCanvas`. If that call is still in flight, the Surface throws
 * `IllegalStateException: Surface has already been released`, and the native code does not clear
 * the exception, so ART aborts SystemUI.
 *
 * [Renderer.stop] only queues the halt. On 10.2.0, deleting a throwaway Canvas renderer waited on
 * that same worker until every job queued ahead of it — including an in-flight frame — had finished.
 * The real renderer stays alive; [isAttached][Renderer.isAttached] is cleared so a status tick cannot
 * start another frame until the next surface is installed.
 *
 * UNVERIFIED ON 11.17.1: `Renderer.delete()` is now a two-phase asynchronous disposal — `cppDelete`
 * schedules the C++ teardown on the render thread and Kotlin nullifies the pointer immediately
 * (`Renderer.kt` in 11.17.1). The "delete waits for the Canvas worker" guarantee is not documented
 * in 11, so this gate is retained as-is (behaviour-frozen for this upgrade) rather than assumed
 * equivalent. The S1 offscreen-renderer path does not depend on it.
 */
private class GuardedRiveView(builder: RiveAnimationView.Builder) : RiveAnimationView(builder) {

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        awaitCanvasWorker()
        super.onSurfaceTextureAvailable(surface, width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        awaitCanvasWorker()
        return super.onSurfaceTextureDestroyed(surface)
    }

    private fun awaitCanvasWorker() {
        val current = renderer ?: return
        if (!current.hasCppObject) return
        if (!current.isAttached && !current.isPlaying) return
        current.isAttached = false
        try {
            current.stop()
        } catch (t: Throwable) {
            L.w("rive stop before surface release: ${t.javaClass.simpleName}: ${t.message}")
        }
        val gate = CanvasWorkerGate()
        try {
            gate.make()
            gate.delete()
            L.i("Rive worker drained before surface release")
        } catch (t: Throwable) {
            L.w("rive worker drain: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}

/**
 * Exists only so its [delete][Renderer.delete] can wait on the shared Canvas worker.
 *
 * Every Canvas [Renderer] in this process draws on one worker. On 10.2.0 [Renderer.delete] posted a
 * job and blocked until that job, and everything queued before it, had finished. 11.17.1 makes
 * `delete()` asynchronous (two-phase), so the blocking-drain guarantee is unverified there; the code
 * is kept unchanged for this upgrade and the S1 offscreen path does not use it. This renderer is
 * never given a surface and never touches the file controller, so deleting it does not dispose the
 * animation that is on screen.
 */
private class CanvasWorkerGate : Renderer(RendererType.Canvas, false) {
    override fun draw() {}
    override fun advance(elapsed: Float) {}
}


// ------------------------------------------------------------------------------------ B3 evidence
// The last structured bind failure. It is process-wide so the Diag dump and the app status can name
// the reason after the Rive view has been torn down and replaced by the Canvas fallback.

internal data class RiveBindFailure(val reason: String, val detail: String)

internal object RiveBindReport {

    private val lock = Any()

    /**
     * Which Rive attempt the current failure belongs to.
     *
     * The report is process-wide (the dump and the app status read it after the view is torn down), but
     * a failure must not vanish merely because another bar starts its own attempt: the keyguard bar's
     * Rive attempt used to hide the main bar's failure, so `fallbackReportText` lost the reason. A new
     * attempt therefore carries the live failure into its generation; a new failure overwrites it, a
     * successful bind calls [clear], and the runtime teardown drops it when it stops. The
     * stage gate ([lastForStage]) still hides it below `DuoGuard.RIVE`, so the DNY-NX9 stage=0 dump
     * stays clean.
     */
    private var generation: Long = 0L
    private var failureGeneration: Long = -1L
    private var failure: RiveBindFailure? = null

    /**
     * Starts a new attempt generation. A failure that still describes the runtime is carried into the
     * new generation instead of being erased by an unrelated bar's attempt. Called only when Rive is
     * actually attempted, never on a Canvas-only pass, so the fallback cannot invent a failure.
     */
    fun beginAttempt(): Long = synchronized(lock) {
        generation += 1
        // Re-tag a live failure for this generation. A new failure still overwrites it below; a new
        // record is always tagged with the current generation, so a late old-generation record cannot
        // become visible through this re-tag.
        if (failure != null) failureGeneration = generation
        generation
    }

    /** Records the newest failure for the current generation; the one-shot log is emitted by the view. */
    fun record(reason: String, detail: String) {
        synchronized(lock) {
            failure = RiveBindFailure(token(reason, 40), detail)
            failureGeneration = generation
        }
    }

    /** Records only when nothing failed yet (the host's generic fallback must not mask a real reason). */
    fun recordIfAbsent(reason: String, detail: String) {
        synchronized(lock) {
            if (currentLocked() == null) {
                failure = RiveBindFailure(token(reason, 40), detail)
                failureGeneration = generation
            }
        }
    }

    /** The current generation's failure; an older attempt's failure is invisible. */
    fun last(): RiveBindFailure? = synchronized(lock) { currentLocked() }

    /** Drops an older failure once a later bind/state-machine start succeeded or the runtime stopped. */
    fun clear() {
        synchronized(lock) {
            failure = null
            failureGeneration = -1L
        }
    }

    /** Alias for [clear]: the failure no longer describes the current runtime. */
    fun invalidate() = clear()

    fun reason(): String? = last()?.reason

    /**
     * The failure only while the runtime is at Rive stage. A stage 0/1 (off / icons-only) dump must not
     * print a Rive failure at all; stage 2 keeps it, so a failed attempt that fell back to Canvas still
     * shows the reason it did.
     */
    fun lastForStage(stage: Int): RiveBindFailure? =
        if (stage < DuoGuard.RIVE) null else last()

    fun reasonForStage(stage: Int): String? = lastForStage(stage)?.reason

    private fun currentLocked(): RiveBindFailure? =
        if (failureGeneration == generation) failure else null

    internal fun resetForTest() {
        synchronized(lock) {
            generation = 0L
            failure = null
            failureGeneration = -1L
        }
    }

    /** One line token: no newlines and a bounded length, so a report stays parseable. */
    internal fun token(text: String, max: Int): String {
        val flat = text.replace(Regex("\\s+"), "_").trim('_')
        return if (flat.isEmpty()) "none" else flat.take(max)
    }
}

/** The dump line: one line, absent when Rive is healthy. */
internal fun riveBindDiagLine(failure: RiveBindFailure): String =
    "rive bind: reason=${RiveBindReport.token(failure.reason, 40)} " +
        "detail=${RiveBindReport.token(failure.detail, 120)}"

/** The one-shot log line: reason, poll progress, surface and device state, SELinux stage. */
internal fun riveFailureLogLine(
    failure: RiveBindFailure,
    polls: Int,
    attached: Boolean,
    hardware: Boolean,
    width: Int,
    height: Int,
    fallbackRenderer: String,
    selinux: String,
    stage: Int
): String = "rive bind failed: reason=${RiveBindReport.token(failure.reason, 40)} " +
    "detail=${RiveBindReport.token(failure.detail, 120)} polls=$polls attached=$attached " +
    "hardware=$hardware size=${width}x$height fallbackRenderer=$fallbackRenderer " +
    "selinux=$selinux stage=$stage"
