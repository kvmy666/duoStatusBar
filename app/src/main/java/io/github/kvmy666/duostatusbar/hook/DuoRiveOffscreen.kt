package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import app.rive.runtime.kotlin.core.Alignment
import app.rive.runtime.kotlin.core.Artboard
import app.rive.runtime.kotlin.core.File
import app.rive.runtime.kotlin.core.Fit
import app.rive.runtime.kotlin.core.RendererType
import app.rive.runtime.kotlin.core.StateMachineInstance
import app.rive.runtime.kotlin.renderers.Renderer
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.RiveInit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * The renderer-agnostic handle the Duo runtime holds for the Animated mode.
 *
 * [init] returns `null` on success or a one-line reason token on failure. [onState] is called for a
 * real state change only, with the target visual and the distinct row tints in use. [frameFor] gives
 * the host the newest offscreen frame for one row tint, and [release] tears everything down. The
 * runtime, not the sink, owns the process-wide fallback latch ([DuoRiveState]).
 */
internal interface DuoRiveSink {

    /** Builds the native runtime and the offscreen surface. `null` means ready. */
    fun init(): String?

    /** A real state change (identical snapshots are filtered before this is called). */
    fun onState(v: DuoVisual, tints: Set<Int>)

    /** The newest frame rendered for [tint], or null when that tint has not produced a frame yet. */
    fun frameFor(tint: Int): Bitmap?

    fun release()
}

/**
 * The process-wide "the offscreen renderer failed once - stop trying" latch and the per-process
 * frame-less burst budget.
 *
 * A failure falls back to the Canvas painter for the rest of the process instead of rebuilding the
 * native runtime on every settings change. The miss budget ([noFrame]) must survive sink recreation and
 * release: only the test reset clears it. Reset only by tests.
 */
internal object DuoRiveState {

    const val NO_FRAME_MISS_BUDGET = 3

    val failedThisProcess = AtomicBoolean(false)

    val noFrame = DuoRiveNoFramePolicy(NO_FRAME_MISS_BUDGET)

    @Volatile
    var reason: String = ""
        private set

    /**
     * The one [DuoGuard] for this process. The sink is recreated on a design/size change, but the
     * breaker is per *process* (C3/M14): a fresh `DuoGuard` per sink would carry a fresh
     * `notedThisProcess`, re-increment the global counter within the survival window and latch Canvas
     * falsely. Every sink therefore shares this instance.
     */
    @Volatile
    private var sharedGuard: DuoGuard? = null

    fun guard(context: Context): DuoGuard {
        sharedGuard?.let { return it }
        synchronized(this) {
            sharedGuard?.let { return it }
            return DuoGuard(context).also { sharedGuard = it }
        }
    }

    fun fail(reason: String) {
        this.reason = reason
        failedThisProcess.set(true)
    }

    fun resetForTest() {
        failedThisProcess.set(false)
        reason = ""
        noFrame.resetForTest()
        synchronized(this) { sharedGuard = null }
    }
}

/**
 * A burst of real state changes and the frames they produce, with one quiet-window rule.
 *
 * The renderer only runs while a change is settling: [onChange] opens a burst, [onFrame] counts the
 * frames it drew, and [settled] says when the quiet window has passed so the renderer can be paused.
 * Pure and synchronous, so the timing contract is unit-tested with no Android clock.
 */
internal class DuoRiveBurst(private val quietMs: Long) {

    // Opened on the main thread, read/counted on the ImageReader thread; volatile keeps the burst
    // edge visible across the two without changing the pure timing contract.
    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    var frames: Int = 0
        private set

    @Volatile
    private var lastChangeMs: Long = 0L

    fun onChange(nowMs: Long) {
        if (!active) frames = 0
        active = true
        lastChangeMs = nowMs
    }

    /** Counts one frame of the burst; returns the running count (0 when no burst is open). */
    fun onFrame(): Int {
        if (active) frames++
        return frames
    }

    fun settled(nowMs: Long): Boolean = active && nowMs - lastChangeMs >= quietMs

    fun stop() {
        active = false
        frames = 0
        lastChangeMs = 0L
    }
}

internal enum class NoFrameDecision { IGNORED, PENDING, RETRY, FALLBACK }

internal data class NoFrameFacts(
    val elapsedMs: Long,
    val frames: Int,
    val surfaceWidth: Int,
    val surfaceHeight: Int,
    val surfaceValid: Boolean,
    val surfaceDrawable: Boolean
)

/**
 * Drawability derived from the ring geometry, never a vendor literal: the smallest side whose
 * [RingGeometry.RING_STROKE] still covers one pixel is `ceil(ARTBOARD_SIZE / RING_STROKE)`, and its
 * element is [RingGeometry.elementHeightPx] tall.
 */
internal object DuoRiveSurface {

    val minSidePx: Int = ceil(RingGeometry.ARTBOARD_SIZE / RingGeometry.RING_STROKE).toInt()
    val minHeightPx: Int = RingGeometry.elementHeightPx(minSidePx)

    fun canDraw(width: Int, height: Int, surfaceValid: Boolean): Boolean =
        surfaceValid && width >= minSidePx && height >= minHeightPx
}

/**
 * A frame-less burst is a miss, not death: keep the sink, stop the renderer, and retry only on the next
 * real state change ([onBurstStart] is called from [DuoRiveOffscreen.startNextBurst]). The budget is
 * per process, so recreating the sink never refunds it; the final miss falls back to Canvas. A
 * hidden/missing/zero-size surface is [NoFrameDecision.PENDING], never failure: it spends no budget,
 * sets no facts and logs nothing, because there is nothing to draw on.
 */
internal class DuoRiveNoFramePolicy(private val budget: Int) {

    init {
        require(budget >= 1)
    }

    private val misses = AtomicInteger(0)
    private val reported = AtomicBoolean(false)

    @Volatile
    private var burstOpen = false

    @Volatile
    private var lastFacts: NoFrameFacts? = null

    val missCount: Int get() = misses.get()
    val maxMisses: Int get() = budget

    /** A real change opened a new burst; only then may a miss be counted (no timer retry). */
    fun onBurstStart() {
        burstOpen = true
    }

    /**
     * A burst hit NO_FRAME_MS with zero frames. IGNORED when no burst is open (a stale/late deadline,
     * e.g. hidden host with no real change) and spends no budget. PENDING when the surface could not
     * draw at all (hidden/missing/zero-size): no budget, no facts, no log. Closes the burst in all
     * counted cases.
     */
    fun onMiss(facts: NoFrameFacts): NoFrameDecision {
        if (!burstOpen) return NoFrameDecision.IGNORED
        burstOpen = false
        if (!facts.surfaceDrawable) return NoFrameDecision.PENDING
        lastFacts = facts
        return if (misses.incrementAndGet() < budget) NoFrameDecision.RETRY else NoFrameDecision.FALLBACK
    }

    /** A frame was actually published after at least one miss: the retry is proven. */
    fun onFramePublished(): String? {
        if (misses.get() == 0) return null
        return report("recovered")
    }

    fun onFallback(): String? = report("canvas")

    private fun report(outcome: String): String? {
        if (!reported.compareAndSet(false, true)) return null
        val f = lastFacts
        if (f == null) {
            reported.set(false)
            return null
        }
        return "DuoRiveOff no_frame ms=${f.elapsedMs} frames=${f.frames} " +
            "surface=${f.surfaceWidth}x${f.surfaceHeight} valid=${f.surfaceValid} " +
            "retry=${misses.get()}/$budget outcome=$outcome"
    }

    fun resetForTest() {
        misses.set(0)
        reported.set(false)
        burstOpen = false
        lastFacts = null
    }
}

/**
 * Renders the unchanged `duo.riv`/`duo_old.riv` into an offscreen [ImageReader] surface and hands
 * software bitmaps to the runtime through [DuoRiveSink]. The size is the runtime's DuoSeat px size,
 * never a hard-coded one; there is no `TextureView` anywhere.
 *
 * The renderer is only started for a real state change. While frames are flowing the burst is paused
 * [QUIET_MS] after the last *change*; frames never extend that window. [NO_FRAME_MS] is the hard miss
 * deadline for a frame-less burst, independent of how long the started animation is. On a drawable
 * surface a miss keeps the sink, stops the renderer (C8), and retries only on the next real state
 * change, up to a per-process budget before Canvas. A non-drawable surface (hidden/missing/zero-size) is
 * pending instead: no budget, no log, no fallback. It also settles a burst whose first frame arrived after
 * the animation-aware settle already passed, so a looping idle state machine cannot render forever (C8).
 * The `ImageReader` is a single instance for the whole sink; the hosts draw the resulting bitmap.
 *
 * Tint: the visual's `tint` is the battery-state colour (green/yellow/red) and is never overwritten.
 * The per-row bar colour is `fgColor`, and every view-model write happens on the main thread only. A
 * real state change binds the full visual for the first active tint and runs one bounded burst; when
 * that burst settles, each remaining tint with no frame for the current visual gets its own burst at
 * the settled state (`bind.apply(v.copy(fgColor = tint))`). The newest bitmap is cached per tint and is
 * only exposed while it belongs to the current visual. A secondary tint may therefore show the Canvas
 * painter briefly instead of a wrong colour, then gets its Rive frame. The reader thread never writes
 * the view model.
 *
 * Ported from the archived S1 spike (`af1b013`; race fixes `76c9b5f`/`f60d2ee`; final `6743474`),
 * re-fitted to this architecture: the size is the runtime's DuoSeat px instead of 107x121, the output
 * is one frame per active row tint instead of one bitmap, and the engine setting replaces the spike's
 * developer switch. The C1 init route, burst timing, breaker ordering and teardown order are unchanged.
 *
 * The probes go through [DuoRiveProbe] -> [DuoProbe.riveOff], so they exist only while the probe is on
 * and the process/pull budgets apply. The formats are:
 * - `DuoRiveOff init ms=<elapsed> ok=<true|false> reason=<none|token>`
 * - `DuoRiveOff frame ms=<per-render cost> n=<frames> settle=<false|true>`
 * - `DuoRiveOff idle frames=<frames>` (the 10 s window, plus one `frames=0` confirmation after a
 *   burst has fully settled)
 * - `DuoRiveOff no_frame ms=<elapsed> frames=<n> surface=<w>x<h> valid=<bool>
 *   retry=<n>/<budget> outcome=<recovered|canvas>` (once per process via [L])
 * - `DuoRiveOff fail reason=<token>` (once per process via [L]; a failure diagnostic, not a probe,
 *   written only when the final fallback did not already emit the `no_frame` facts line)
 *
 * `frame ms=` is the native advance+draw cost of that frame, measured by the renderer itself, not the
 * copy and not the gap between frames.
 */
internal class DuoRiveOffscreen(
    private val context: Context,
    private val designStyle: String,
    private val width: Int,
    private val height: Int,
    private val onFrame: (Int, Bitmap) -> Unit,
    private val onDead: (String) -> Unit
) : DuoRiveSink {

    companion object {
        const val QUIET_MS = 750L
        const val IDLE_LOG_MS = 10_000L

        /**
         * R37-A3: the idle ticker only feeds the probe's `idle frames=` line. With the probe off it
         * used to re-post itself every [IDLE_LOG_MS] for the whole SystemUI process lifetime, a
         * wake-up that produced nothing. The gate sets the probe before it restarts SystemUI, so a
         * probe run still sees the line from the renderer's birth.
         */
        internal fun idleTickWanted(released: Boolean, probeOn: Boolean): Boolean = !released && probeOn
        /** Delay before the one-shot "still zero frames" confirmation after a fully settled burst. */
        private const val IDLE_CONFIRM_MS = 1_000L
        private const val NO_FRAME_MS = 1_500L

        /**
         * How long the runtime must stay alive before a real attempt's breaker count is cleared.
         * A caught failure clears it explicitly; this covers a native fault that would not reach Kotlin.
         */
        const val SURVIVAL_MS = 2_000L
        private const val ARTBOARD = "Duo"
        private const val STATE_MACHINE = "Duo"
        private const val FRAME_LOG_MIN_MS = 250L

        /** Process-wide: only the first failure writes the failure line. */
        private val failLogged = AtomicBoolean(false)

        /** The tokens an init branch can return, kept short for the diagnostics line. */
        const val REASON_BREAKER = "breaker"
        const val REASON_RUNTIME = "runtime"
        const val REASON_ASSET = "asset"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val burst = DuoRiveBurst(QUIET_MS)
    /** When the animation a real change started ends; the settle waits for it (see [DuoRiveTiming]). */
    private val deadline = DuoRiveDeadline(QUIET_MS)
    /** When the current burst's settle is due ([startNextBurst]); the C8 backstop in [noFrameRunnable]. */
    private var settleAtMs = 0L
    /** When the current burst opened ([startNextBurst]); the no-frame facts line reports the elapsed. */
    private var burstStartedMs = 0L
    private val framesInWindow = AtomicInteger(0)
    private val publishLock = Any()

    /** Accumulated native advance+draw nanos; [OffscreenRenderer.draw] publishes and resets it. */
    private val renderNanos = AtomicLong(0L)

    @Volatile
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var file: File? = null
    private var artboard: Artboard? = null
    private var machine: StateMachineInstance? = null
    @Volatile
    private var binding: DuoBinding? = null
    private var renderer: OffscreenRenderer? = null
    private var guard: DuoGuard? = null

    /** The visual every cached frame must belong to; null before the first state. Main-thread owned. */
    private var lastVisual: DuoVisual? = null
    private var lastTints: List<Int>? = null

    /** Tints that still need a burst for [lastVisual]. Main-thread owned. */
    private val pendingTints = ArrayDeque<Int>()

    /** Bumped when the visual changes; a frame tagged with an older value is never published. */
    @Volatile
    private var visualGeneration = 0

    /**
     * The tint bound for the current burst, the visual generation it belongs to, and whether the next
     * image must still be dropped (it may have been drawn with the previous tint). Replaced atomically
     * under [publishLock] so the reader can never observe a half-updated bind.
     */
    private data class BindState(
        val serial: Int,
        val tint: Int,
        val visualGen: Int,
        val drop: Boolean
    )

    @Volatile
    private var bindState = BindState(serial = 0, tint = BarTint.WHITE, visualGen = 0, drop = false)

    /** The newest frame per active row tint. Replaced atomically; hosts never lock on the draw path. */
    @Volatile
    private var frames: Map<Int, Bitmap> = emptyMap()

    /** Tints that already have a frame for [lastVisual]; guarded by [publishLock]. */
    private val renderedTints = HashSet<Int>()

    @Volatile
    private var activeTints: List<Int> = emptyList()

    // Written on main (onState/settle) and read/written on the renderer/ImageReader threads (the
    // per-frame render cost and the per-burst log gate); volatile keeps them coherent.
    @Volatile
    private var lastFrameDurationMs = 0L
    /** The last frame's advance+draw cost in nanos, published by [OffscreenRenderer.draw]. */
    @Volatile
    private var lastRenderNanos = 0L
    @Volatile
    private var lastFrameLogAtMs = 0L
    @Volatile
    private var loggedThisBurst = false

    @Volatile
    private var released = false

    // ------------------------------------------------------------------------------- lifecycle

    override fun init(): String? {
        if (released) return "released"
        val startMs = SystemClock.elapsedRealtime()
        return try {
            val g = DuoRiveState.guard(context)
            guard = g
            if (!g.riveAllowed()) {
                return initFailed(REASON_BREAKER, startMs)
            }
            // C3/M14: the risky attempt is counted before the first native step, once per process.
            g.noteRiveAttempt()
            if (!RiveInit.ensure(context)) {
                // Clean handled failure: the process survived, so it must not count as a crash.
                clearAttemptsAfterCaughtFailure()
                return initFailed(REASON_RUNTIME, startMs)
            }
            val bytes = moduleRiveBytes(context, designStyle) ?: run {
                clearAttemptsAfterCaughtFailure()
                return initFailed(REASON_ASSET, startMs)
            }
            val riveFile = File(bytes, RendererType.Canvas)
            // Own the File as soon as it exists, so a failure anywhere below can release the graph.
            file = riveFile
            val ab = riveFile.artboard(ARTBOARD)
            val vm = riveFile.defaultViewModelForArtboard(ab).createDefaultInstance()
            // Exactly what RiveFileController's auto-bind does: the artboard is selected first, then the
            // default view model instance is attached to both the artboard and its state machine.
            ab.viewModelInstance = vm
            val sm = ab.stateMachine(STATE_MACHINE)
            sm.viewModelInstance = vm
            val bind = DuoBinder.bind(vm, riveFile.lock)

            val rd = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                2,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
            )
            reader = rd
            val ht = HandlerThread("DuoRiveOff").also { it.start() }
            thread = ht
            val offRenderer = OffscreenRenderer(
                ab,
                sm,
                riveFile.lock,
                renderNanos,
                onFrameCost = { nanos -> lastRenderNanos = nanos }
            )
            offRenderer.make()
            // The sink owns the File. 11.17.1 bytecode: Renderer.delete() = stop +
            // destroySurfaceLocked + cppDelete + setCppPointer(0) and does NOT call
            // disposeDependencies() or release the dependency list; a later renderer.release() sees a
            // zero pointer and skips disposal. File.release() is the only path that disposes the
            // artboard/state-machine graph, so releaseInternal() calls it after delete().
            renderer = offRenderer
            artboard = ab
            machine = sm
            binding = bind
            // 11.17.1 setSurface starts the loop; stop immediately so the init frame is not drawn.
            offRenderer.setSurface(rd.surface)
            offRenderer.stop()

            rd.setOnImageAvailableListener({ onImageAvailable() }, Handler(ht.looper))
            mainHandler.postDelayed(survivalRunnable, SURVIVAL_MS)
            // R37-A3: the 10 s idle line exists only for the probe; with the probe off nothing ticks.
            ensureIdleTicker()
            if (DuoProbe.enabled) {
                DuoRiveProbe.emit(
                    DuoRiveProbe.init(
                        SystemClock.elapsedRealtime() - startMs,
                        ok = true,
                        reason = "none"
                    )
                )
            }
            null
        } catch (t: Throwable) {
            // The process survived a caught failure, so this must not count toward the crash breaker.
            clearAttemptsAfterCaughtFailure()
            val reason = DuoRiveProbe.token(t)
            initFailed(reason, startMs)
            releaseInternal()
            reason
        }
    }

    override fun onState(v: DuoVisual, tints: Set<Int>) {
        if (released) return
        // A probe switched on live starts the idle line at the next real state change.
        ensureIdleTicker()
        val active = normalizeTints(tints)
        val visualChanged = v != lastVisual
        val tintsChanged = active != lastTints
        if (!visualChanged && !tintsChanged) return
        // The length of the timeline this change starts, computed before `lastVisual` moves so the
        // charge/event edges see the real previous state (null on the first state).
        val before = lastVisual
        val animationMs = DuoRiveTiming.animationMs(before, v)
        lastVisual = v
        lastTints = active
        activeTints = active
        val now = SystemClock.uptimeMillis()
        // An event that ends or is preempted owns the committed end: the ended timeline must not keep
        // the renderer alive. Every other edge (charge/event start, unrelated tick) only grows it, so a
        // running charge animation is never trimmed when an event starts.
        when {
            DuoRiveTiming.endsEvent(before, v) -> deadline.clear()
            DuoRiveTiming.replacesEvent(before, v) -> deadline.replace(now, animationMs)
            else -> deadline.onChange(now, animationMs)
        }
        if (visualChanged) {
            // Every cached frame belonged to the old visual; none may be shown for the new one.
            synchronized(publishLock) {
                visualGeneration++
                frames = emptyMap()
                renderedTints.clear()
            }
        }
        pendingTints.clear()
        for (tint in active) {
            if (!hasFrame(tint)) pendingTints.add(tint)
        }
        if (pendingTints.isEmpty()) return
        // A non-drawable surface cannot produce a frame; never open a burst on it. Pending spends no
        // miss budget and waits for a real change (C8: stop the renderer now).
        if (!surfaceCanDraw()) {
            stopAfterNoFrameMiss()
            return
        }
        // A real change restarts the window and binds the first pending tint. All view-model writes
        // below happen on this (main) thread; the reader thread never touches the view model.
        burst.stop()
        startNextBurst()
    }

    /**
     * Binds the next tint with no frame for the current visual and runs one bounded burst at the
     * settled state. This is the only place that writes `fgColor`; it runs on the main thread.
     */
    private fun startNextBurst() {
        if (released) return
        // The finishOrNextTint path also comes here; a non-drawable surface must not restart the
        // renderer (C8) or bind a tint it can never draw.
        if (!surfaceCanDraw()) {
            stopAfterNoFrameMiss()
            return
        }
        val v = lastVisual ?: return
        var tint = pendingTints.removeFirstOrNull() ?: return
        while (tint !in activeTints || hasFrame(tint)) {
            tint = pendingTints.removeFirstOrNull() ?: return
        }
        // Pause first: the tint write is then applied to a stopped scene, so no frame drawn with the
        // old tint can be produced after the bind. An image already in flight is dropped by the bind
        // snapshot below.
        try {
            renderer?.stop()
        } catch (_: Throwable) {
        }
        // One atomic bind snapshot: the reader sees either the old tint (label it) or the new bind
        // with `drop = true` (discard the first image, which may predate the write).
        synchronized(publishLock) {
            bindState = BindState(
                serial = bindState.serial + 1,
                tint = tint,
                visualGen = visualGeneration,
                drop = true
            )
        }
        val bind = binding
        if (bind == null) {
            fail("released")
            onDead("released")
            return
        }
        try {
            // Full snapshot for this tint, under the Rive lock. `v.tint` (the battery-state colour) is
            // preserved: only `fgColor` changes.
            bind.apply(v.copy(fgColor = tint))
        } catch (t: Throwable) {
            val reason = DuoRiveProbe.token(t)
            fail(reason)
            onDead(reason)
            return
        }
        val now = SystemClock.uptimeMillis()
        burst.onChange(now)
        // A real change opened this burst; only now may a frame-less deadline count as a miss.
        burstStartedMs = now
        DuoRiveState.noFrame.onBurstStart()
        // The window is bounded by the last *real change*, never by frames: an idle state machine loops
        // and would otherwise keep re-arming settle forever (C8).
        renderNanos.set(0L)
        lastRenderNanos = 0L
        lastFrameDurationMs = 0L
        loggedThisBurst = false
        mainHandler.removeCallbacks(idleZeroRunnable)
        mainHandler.removeCallbacks(settleRunnable)
        // Keep the renderer alive for the animation this change starts (e.g. EventCall 2500 ms) but
        // never longer than the quiet baseline for an unrelated change (C8).
        val settleMs = deadline.delayMs(now)
        settleAtMs = now + settleMs
        mainHandler.postDelayed(settleRunnable, settleMs)
        // The hard no-frame deadline is independent of the animation: a frame-less burst must fail at
        // NO_FRAME_MS even when a long timeline (settleMs > NO_FRAME_MS) is still ahead.
        mainHandler.removeCallbacks(noFrameRunnable)
        mainHandler.postDelayed(noFrameRunnable, NO_FRAME_MS)
        if (renderer?.isPlaying == false) {
            try {
                renderer?.start()
            } catch (t: Throwable) {
                val reason = DuoRiveProbe.token(t)
                fail(reason)
                onDead(reason)
            }
        }
    }

    private fun normalizeTints(tints: Set<Int>): List<Int> =
        tints.asSequence().filter { it != 0 }.distinct().toList().ifEmpty { listOf(BarTint.WHITE) }

    private fun hasFrame(tint: Int): Boolean = synchronized(publishLock) { tint in renderedTints }

    override fun frameFor(tint: Int): Bitmap? = frames[tint]

    override fun release() {
        releaseInternal()
    }

    /**
     * Every teardown step is individually guarded. The flag is set first so the reader and the
     * settle/no-frame callbacks see a dead sink; the reader is detached and [binding] is nulled before
     * the native teardown, so a reader already inside a frame can never reach a dying view model.
     */
    private fun releaseInternal() {
        released = true
        mainHandler.removeCallbacks(settleRunnable)
        mainHandler.removeCallbacks(noFrameRunnable)
        mainHandler.removeCallbacks(survivalRunnable)
        mainHandler.removeCallbacks(idleTicker)
        idleTicking = false
        mainHandler.removeCallbacks(idleZeroRunnable)

        // Detach and null the reader first, then drop the binding before stop()/delete().
        val rd = reader
        reader = null
        try {
            rd?.setOnImageAvailableListener(null, null)
        } catch (_: Throwable) {
        }
        binding = null

        val ht = thread
        thread = null
        try {
            ht?.quitSafely()
        } catch (_: Throwable) {
        }
        // The reader acquires/copies under publishLock; close under the same lock so a copy can never
        // run against a closed reader. `released` is already true, so the reader returns first.
        synchronized(publishLock) {
            try {
                rd?.close()
            } catch (_: Throwable) {
            }
        }

        val r = renderer
        renderer = null
        try {
            r?.stop()
        } catch (_: Throwable) {
        }
        try {
            r?.delete()
        } catch (_: Throwable) {
        }

        // Free the graph exactly once. 11.17.1 Renderer.delete() does not release its dependencies and
        // its pointer is 0 afterwards, so only File.release() disposes the artboards/state machine and
        // cppDeletes the File. Called for both a normal teardown and an init failure; `file` is null
        // after the first call, so this never double-releases.
        val f = file
        file = null
        try {
            f?.release()
        } catch (_: Throwable) {
        }
        renderNanos.set(0L)
        lastRenderNanos = 0L

        synchronized(publishLock) {
            frames = emptyMap()
            renderedTints.clear()
        }
        artboard = null
        machine = null
        lastVisual = null
        lastTints = null
        activeTints = emptyList()
        pendingTints.clear()
        bindState = BindState(serial = 0, tint = BarTint.WHITE, visualGen = 0, drop = false)
        burst.stop()
        settleAtMs = 0L
        deadline.reset()
    }

    // ------------------------------------------------------------------------------- settle window

    /**
     * Quiet pass, [QUIET_MS] after the last real change or at the end of the animation that change
     * started, whichever is later. Frames never extend it; only [onState] does. With no frames yet it
     * leaves the burst open and the hard no-frame deadline owns the decision.
     */
    private val settleRunnable: Runnable = Runnable {
        if (released || !burst.active) return@Runnable
        if (burst.frames == 0) return@Runnable
        val frames = burst.frames
        if (DuoProbe.enabled) {
            DuoRiveProbe.emit(DuoRiveProbe.frame(lastFrameDurationMs, frames, settle = true))
        }
        burst.stop()
        mainHandler.removeCallbacks(noFrameRunnable)
        finishOrNextTint()
    }

    /**
     * Hard deadline, [NO_FRAME_MS] after the last real change, independent of [settleMs]: a frame-less
     * burst misses here even while a longer timeline is still ahead. The animation-aware [settleRunnable]
     * owns the normal stop; if its instant already passed with 0 frames (a late first frame) this
     * settles the burst here at the hard deadline instead, so idle frames stay 0 (C8).
     */
    private val noFrameRunnable: Runnable = Runnable {
        if (released || !burst.active) return@Runnable
        if (burst.frames == 0) {
            val now = SystemClock.uptimeMillis()
            val facts = NoFrameFacts(
                elapsedMs = now - burstStartedMs,
                frames = burst.frames,
                surfaceWidth = width,
                surfaceHeight = height,
                surfaceValid = surfaceIsValid(),
                surfaceDrawable = surfaceCanDraw()
            )
            when (DuoRiveState.noFrame.onMiss(facts)) {
                NoFrameDecision.IGNORED -> {
                    stopAfterNoFrameMiss()
                    return@Runnable
                }
                NoFrameDecision.PENDING -> {
                    stopAfterNoFrameMiss()
                    return@Runnable
                }
                NoFrameDecision.RETRY -> {
                    stopAfterNoFrameMiss()
                    return@Runnable
                }
                NoFrameDecision.FALLBACK -> {
                    stopAfterNoFrameMiss()
                    val line = DuoRiveState.noFrame.onFallback()
                    if (line != null) {
                        L.w(line)
                        fail("no_frame", logLine = false)
                    } else {
                        fail("no_frame")
                    }
                    onDead("no_frame")
                    return@Runnable
                }
            }
        }
        // Frames are flowing: keep rendering while the animation-aware settle is still ahead.
        if (SystemClock.uptimeMillis() < settleAtMs) return@Runnable
        val frames = burst.frames
        if (DuoProbe.enabled) {
            DuoRiveProbe.emit(DuoRiveProbe.frame(lastFrameDurationMs, frames, settle = true))
        }
        burst.stop()
        finishOrNextTint()
    }

    /**
     * C8 after a miss or while the surface is pending: no renderer and no timers may keep drawing
     * while waiting for a real change.
     */
    private fun stopAfterNoFrameMiss() {
        mainHandler.removeCallbacks(settleRunnable)
        mainHandler.removeCallbacks(noFrameRunnable)
        try {
            renderer?.stop()
        } catch (_: Throwable) {
        }
        burst.stop()
        settleAtMs = 0L
        framesInWindow.set(0)
    }

    private fun surfaceIsValid(): Boolean = try {
        reader?.surface?.isValid == true
    } catch (_: Throwable) {
        false
    }

    private fun surfaceCanDraw(): Boolean = try {
        DuoRiveSurface.canDraw(width, height, reader?.surface?.isValid == true)
    } catch (_: Throwable) {
        false
    }

    /**
     * At a settled burst: keep the already-playing renderer for the next tint that has no frame yet,
     * or stop it when every active tint is covered (C8: idle = zero frames). Stopping and immediately
     * restarting between passes would race the queued halt and can starve the second tint.
     */
    private fun finishOrNextTint() {
        if (released) return
        pendingTints.removeAll { it !in activeTints || hasFrame(it) }
        if (pendingTints.isEmpty()) {
            try {
                renderer?.stop()
            } catch (_: Throwable) {
            }
            // One delayed confirmation that the scene is genuinely idle (frames=0 after settle).
            framesInWindow.set(0)
            mainHandler.removeCallbacks(idleZeroRunnable)
            mainHandler.postDelayed(idleZeroRunnable, IDLE_CONFIRM_MS)
            return
        }
        startNextBurst()
    }

    /** Survived [SURVIVAL_MS] alive: the attempt did not crash the process, so clear the breaker. */
    private val survivalRunnable = Runnable {
        if (released) return@Runnable
        try {
            guard?.clearRiveAttempts()
        } catch (_: Throwable) {
        }
    }

    private val idleTicker = object : Runnable {
        override fun run() {
            if (released) return
            val frames = framesInWindow.getAndSet(0)
            if (DuoProbe.enabled) DuoRiveProbe.emit(DuoRiveProbe.idle(frames))
            idleTicking = false
            ensureIdleTicker()
        }
    }

    /** True while [idleTicker] is posted; main thread only. */
    private var idleTicking = false

    /** Posts [idleTicker] once when the probe wants it; a probe-off process never ticks (R37-A3). */
    private fun ensureIdleTicker() {
        if (idleTicking || !idleTickWanted(released, DuoProbe.enabled)) return
        idleTicking = true
        mainHandler.postDelayed(idleTicker, IDLE_LOG_MS)
    }

    /**
     * One-shot confirmation after a fully settled burst: if nothing was drawn in the meantime, emit
     * the idle-zero line. A new burst or a release cancels it.
     */
    private val idleZeroRunnable = Runnable {
        if (released || burst.active || pendingTints.isNotEmpty()) return@Runnable
        if (framesInWindow.getAndSet(0) == 0) {
            if (DuoProbe.enabled) DuoRiveProbe.emit(DuoRiveProbe.idle(0))
        }
    }

    // ------------------------------------------------------------------------------- reader

    /**
     * Runs on the `DuoRiveOff` thread. Copies each hardware-backed frame into a software ARGB bitmap so
     * any host canvas can draw it. A frame that arrives while no burst is open (the init frame, or one
     * after settle) is dropped.
     */
    private fun onImageAvailable() {
        val rd = reader ?: return
        if (released) return
        var image: android.media.Image? = null
        var publishTint = 0
        var publishCopy: Bitmap? = null
        var frameNumber = 0
        try {
            // Acquire, copy and publish under one lock: release() closes the reader under the same
            // lock and only after setting `released`, so a frame is never copied from a closed reader.
            synchronized(publishLock) {
                if (released || reader !== rd) return
                image = rd.acquireLatestImage() ?: return
                if (!burst.active) return
                // One image after a tint bind may have been drawn with the previous tint. Drop it
                // (never label it as the new tint), but count it so a one-frame burst settles instead
                // of failing. No view-model write happens on this thread.
                val bind = bindState
                if (bind.drop) {
                    if (bindState.serial == bind.serial) bindState = bindState.copy(drop = false)
                    if (burst.onFrame() == 0) return
                    framesInWindow.incrementAndGet()
                    // The renderer publishes advance+draw per frame; this is that render cost.
                    lastFrameDurationMs = lastRenderNanos / 1_000_000L
                    return
                }
                val buffer = image?.hardwareBuffer ?: return
                val wrapped = Bitmap.wrapHardwareBuffer(buffer, null) ?: return
                val copy = wrapped.copy(Bitmap.Config.ARGB_8888, false) ?: return
                val n = burst.onFrame()
                // 0 means the burst stopped under us (settle/release); drop this frame.
                if (n == 0) return
                framesInWindow.incrementAndGet()
                // Publish only if this is still the live sink and the bind is still current.
                if (bindState.serial != bind.serial || bind.visualGen != visualGeneration) return
                frames = frames + (bind.tint to copy)
                renderedTints += bind.tint
                publishTint = bind.tint
                publishCopy = copy
                frameNumber = n
                // Per-frame render cost (advance+draw), not the copy and not the inter-frame gap.
                lastFrameDurationMs = lastRenderNanos / 1_000_000L
            }
            val copy = publishCopy ?: return
            // No view-model access below; the callback only posts a repaint.
            if (released) return
            val now = SystemClock.uptimeMillis()
            val firstOfBurst = !loggedThisBurst
            if (DuoProbe.enabled && (firstOfBurst || now - lastFrameLogAtMs >= FRAME_LOG_MIN_MS)) {
                loggedThisBurst = true
                lastFrameLogAtMs = now
                DuoRiveProbe.emit(
                    DuoRiveProbe.frame(lastFrameDurationMs, frameNumber, settle = false)
                )
            }
            DuoRiveState.noFrame.onFramePublished()?.let { L.w(it) }
            onFrame(publishTint, copy)
            // Frames never schedule timers: the burst is bounded by the last real change, so a looping
            // idle state machine cannot keep the renderer alive (C8).
        } catch (t: Throwable) {
            // An intentional close during release raises IllegalStateException; that is not a failure.
            if (!released) {
                val reason = DuoRiveProbe.token(t)
                fail(reason)
                onDead(reason)
            }
        } finally {
            try {
                image?.close()
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------------------------- failure

    /** Drops the frames and writes the one process-wide failure line; never throws. */
    private fun fail(reason: String, logLine: Boolean = true) {
        synchronized(publishLock) {
            frames = emptyMap()
            renderedTints.clear()
        }
        if (logLine && failLogged.compareAndSet(false, true)) {
            L.w("DuoRiveOff fail reason=${DuoRiveProbe.token(reason)}")
        }
    }

    /**
     * One failed init outcome: the per-attempt `init ok=false` probe plus the existing once-per-process
     * `fail` line. Returns the reason token so the runtime can latch it.
     */
    private fun initFailed(reason: String, startMs: Long): String {
        fail(reason)
        val tk = DuoRiveProbe.token(reason)
        if (DuoProbe.enabled) {
            DuoRiveProbe.emit(
                DuoRiveProbe.init(
                    SystemClock.elapsedRealtime() - startMs,
                    ok = false,
                    reason = reason
                )
            )
        }
        return tk
    }

    /**
     * A caught init failure did not kill the process, so it must not count toward the crash breaker.
     * A real native death never reaches Kotlin and leaves the count in place.
     */
    private fun clearAttemptsAfterCaughtFailure() {
        try {
            guard?.clearRiveAttempts()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------------------- renderer

    /**
     * The 11.17.1 Canvas renderer bound to the offscreen surface. `cppPointer` here is the renderer's
     * own native pointer (NativeObject), which is what [Artboard.draw] expects as `rendererAddress`.
     */
    private class OffscreenRenderer(
        private val artboard: Artboard,
        private val machine: StateMachineInstance,
        /** The Rive file's own lock, the same object [DuoBinding.apply] synchronises on. */
        private val fileLock: Any,
        /** Accumulates the native advance+draw cost of the frame being built. */
        private val renderNanos: AtomicLong,
        /** Called at the end of [draw] with this frame's total render cost; resets the accumulator. */
        private val onFrameCost: (Long) -> Unit
    ) : Renderer(RendererType.Canvas, false) {

        override fun advance(elapsed: Float) {
            // The binder writes under this lock; the native advance must not iterate the view model
            // while a snapshot write is in flight (DuoBinder's ConcurrentModificationException crash).
            synchronized(fileLock) {
                val start = System.nanoTime()
                if (hasCppObject) machine.advance(elapsed)
                renderNanos.addAndGet(System.nanoTime() - start)
            }
        }

        override fun draw() {
            // Mirror RiveArtboardRenderer.draw: the frameLock makes the pointer check and the native
            // draw one unit, so delete() on the UI thread cannot null the pointer mid-draw. The file
            // lock keeps the draw on the same side of every view-model write as advance.
            synchronized(fileLock) {
                synchronized(frameLock) {
                    val start = System.nanoTime()
                    if (hasCppObject) artboard.draw(cppPointer, Fit.CONTAIN, Alignment.CENTER, 1f)
                    renderNanos.addAndGet(System.nanoTime() - start)
                    // One draw closes a frame: report advance+draw together, then reset for the next.
                    onFrameCost(renderNanos.getAndSet(0L))
                }
            }
        }
    }
}
