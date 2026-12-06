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
 * The process-wide "the offscreen renderer failed once - stop trying" latch.
 *
 * A failure falls back to the Canvas painter for the rest of the process instead of rebuilding the
 * native runtime on every settings change. Reset only by tests.
 */
internal object DuoRiveState {

    val failedThisProcess = AtomicBoolean(false)

    @Volatile
    var reason: String = ""
        private set

    fun fail(reason: String) {
        this.reason = reason
        failedThisProcess.set(true)
    }

    fun resetForTest() {
        failedThisProcess.set(false)
        reason = ""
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

/**
 * Renders the unchanged `duo.riv`/`duo_old.riv` into an offscreen [ImageReader] surface and hands
 * software bitmaps to the runtime through [DuoRiveSink]. The size is the runtime's DuoSeat px size,
 * never a hard-coded one; there is no `TextureView` anywhere.
 *
 * The renderer is only started for a real state change. While frames are flowing the burst is paused
 * [QUIET_MS] after the last *change*; frames never extend that window. [NO_FRAME_MS] is the hard
 * deadline that fails a frame-less burst or closes a late-starting one, so a looping idle state machine
 * cannot render forever (C8). The `ImageReader` is a single instance for the whole sink; the hosts
 * draw the resulting bitmap.
 *
 * Tint: the visual's `tint` is the battery-state colour (green/yellow/red) and is never overwritten.
 * The per-row bar colour is `fgColor`; when more than one row tint is active the sink rotates that one
 * property before each subsequent frame, so every active tint gets frames of the same animation clock.
 * The newest bitmap is cached per tint.
 *
 * Ported from the archived S1 spike (`af1b013`; race fixes `76c9b5f`/`f60d2ee`; final `6743474`),
 * re-fitted to this architecture: the size is the runtime's DuoSeat px instead of 107x121, the output
 * is one frame per active row tint instead of one bitmap, and the engine setting replaces the spike's
 * developer switch. The C1 init route, burst timing, breaker ordering and teardown order are unchanged.
 *
 * The probes (all through [L]) are exactly four formats:
 * - `DuoRiveOff init ms=<elapsed> ok=<true|false> reason=<none|token>`
 * - `DuoRiveOff frame ms=<ms> n=<frames> settle=<false|true>`
 * - `DuoRiveOff idle frames=<frames>`
 * - `DuoRiveOff fail reason=<token>` (once per process; `init ok=false` repeats per attempt)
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
    private val framesInWindow = AtomicInteger(0)
    private val publishLock = Any()

    @Volatile
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var file: File? = null
    /** True once [file]'s reference was handed to the renderer's dependency list. */
    private var fileOwnedByRenderer = false
    private var artboard: Artboard? = null
    private var machine: StateMachineInstance? = null
    @Volatile
    private var binding: DuoBinding? = null
    private var renderer: OffscreenRenderer? = null
    private var guard: DuoGuard? = null

    private var lastVisual: DuoVisual? = null
    private var lastTints: List<Int>? = null

    /** The newest frame per active row tint. Replaced atomically; hosts never lock on the draw path. */
    @Volatile
    private var frames: Map<Int, Bitmap> = emptyMap()

    @Volatile
    private var activeTints: List<Int> = emptyList()

    @Volatile
    private var tintIndex: Int = 0

    @Volatile
    private var currentTint: Int = BarTint.WHITE

    // Written on main (onState/settle) and read/written on the ImageReader thread (frame timing and
    // the per-burst log gate); volatile keeps them coherent across the two without extra locking.
    @Volatile
    private var lastFrameAtMs = 0L
    @Volatile
    private var lastFrameDurationMs = 0L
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
            val g = DuoGuard(context)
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
            val offRenderer = OffscreenRenderer(ab, sm)
            offRenderer.make()
            // Transfer our single File reference to the renderer. Its async disposeDependencies() on the
            // render thread releases the File, which owns the artboard, state machine and view model.
            // Never release the File ourselves after this point.
            offRenderer.dependencies.add(riveFile)
            fileOwnedByRenderer = true
            renderer = offRenderer
            artboard = ab
            machine = sm
            binding = bind
            // 11.17.1 setSurface starts the loop; stop immediately so the init frame is not drawn.
            offRenderer.setSurface(rd.surface)
            offRenderer.stop()

            rd.setOnImageAvailableListener({ onImageAvailable() }, Handler(ht.looper))
            mainHandler.postDelayed(survivalRunnable, SURVIVAL_MS)
            mainHandler.postDelayed(idleTicker, IDLE_LOG_MS)
            L.i(
                "DuoRiveOff init ms=${SystemClock.elapsedRealtime() - startMs} " +
                    "ok=true reason=none"
            )
            null
        } catch (t: Throwable) {
            // The process survived a caught failure, so this must not count toward the crash breaker.
            clearAttemptsAfterCaughtFailure()
            val reason = token(t)
            initFailed(reason, startMs)
            releaseInternal()
            reason
        }
    }

    override fun onState(v: DuoVisual, tints: Set<Int>) {
        if (released) return
        val active = tints.asSequence()
            .filter { it != 0 }
            .distinct()
            .toList()
            .ifEmpty { listOf(BarTint.WHITE) }
        if (v == lastVisual && active == lastTints) return
        lastVisual = v
        lastTints = active
        val bind = binding ?: return
        try {
            // The same file lock the renderer's advance takes, so the write cannot race iteration.
            bind.apply(v)
        } catch (t: Throwable) {
            fail(token(t))
            onDead(token(t))
            return
        }
        // The visual's `tint` stays the battery-state colour. Only the row colour rotates, and every
        // real change starts again from the first active tint (a previous burst may have left the VM
        // holding the other one).
        activeTints = active
        tintIndex = 0
        currentTint = active[0]
        try {
            bind.setFgColor(currentTint)
        } catch (t: Throwable) {
            fail(token(t))
            onDead(token(t))
            return
        }
        val now = SystemClock.uptimeMillis()
        burst.onChange(now)
        // The window is bounded by the last *real change*, never by frames: an idle state machine loops
        // and would otherwise keep re-arming settle forever (C8).
        lastFrameAtMs = now
        lastFrameDurationMs = 0L
        loggedThisBurst = false
        mainHandler.removeCallbacks(settleRunnable)
        mainHandler.postDelayed(settleRunnable, QUIET_MS)
        mainHandler.removeCallbacks(noFrameRunnable)
        mainHandler.postDelayed(noFrameRunnable, NO_FRAME_MS)
        if (renderer?.isPlaying == false) {
            try {
                renderer?.start()
            } catch (t: Throwable) {
                fail(token(t))
                onDead(token(t))
            }
        }
    }

    override fun frameFor(tint: Int): Bitmap? = frames[tint]

    override fun release() {
        releaseInternal()
    }

    /**
     * Every teardown step is individually guarded, and the flag is set first so the reader and the
     * settle/no-frame callbacks see a dead sink. Never throws.
     */
    private fun releaseInternal() {
        released = true
        mainHandler.removeCallbacks(settleRunnable)
        mainHandler.removeCallbacks(noFrameRunnable)
        mainHandler.removeCallbacks(survivalRunnable)
        mainHandler.removeCallbacks(idleTicker)

        val rd = reader
        reader = null
        try {
            rd?.setOnImageAvailableListener(null, null)
        } catch (_: Throwable) {
        }
        val ht = thread
        thread = null
        try {
            ht?.quitSafely()
        } catch (_: Throwable) {
        }
        try {
            rd?.close()
        } catch (_: Throwable) {
        }

        val r = renderer
        renderer = null
        try {
            r?.stop()
        } catch (_: Throwable) {
        }
        try {
            // 11.17.1 delete() is two-phase asynchronous; disposeDependencies() on the render thread
            // releases the File graph we handed it, so the file is not freed under the worker here.
            r?.delete()
        } catch (_: Throwable) {
        }

        // If the File never reached the renderer, we still own its reference and must release it.
        // Once transferred, the renderer's async disposal releases it; do not double-release.
        val f = file
        file = null
        if (!fileOwnedByRenderer) {
            try {
                f?.release()
            } catch (_: Throwable) {
            }
        }
        fileOwnedByRenderer = false

        synchronized(publishLock) { frames = emptyMap() }
        binding = null
        artboard = null
        machine = null
        lastVisual = null
        lastTints = null
        activeTints = emptyList()
        tintIndex = 0
        burst.stop()
    }

    // ------------------------------------------------------------------------------- settle window

    /**
     * Quiet pass, [QUIET_MS] after the last real change. Frames never extend it; only [onState] does.
     * With no frames yet it leaves the burst open and the hard no-frame deadline owns the decision.
     */
    private val settleRunnable: Runnable = Runnable {
        if (released || !burst.active) return@Runnable
        if (burst.frames == 0) return@Runnable
        try {
            renderer?.stop()
        } catch (_: Throwable) {
        }
        L.i("DuoRiveOff frame ms=$lastFrameDurationMs n=${burst.frames} settle=true")
        burst.stop()
        mainHandler.removeCallbacks(noFrameRunnable)
    }

    /**
     * Hard deadline, [NO_FRAME_MS] after the last real change. A frame-less burst fails; a burst whose
     * first frame arrived after the quiet pass is closed here instead.
     */
    private val noFrameRunnable: Runnable = Runnable {
        if (released || !burst.active) return@Runnable
        if (burst.frames == 0) {
            fail("no_frame")
            onDead("no_frame")
            return@Runnable
        }
        try {
            renderer?.stop()
        } catch (_: Throwable) {
        }
        L.i("DuoRiveOff frame ms=$lastFrameDurationMs n=${burst.frames} settle=true")
        burst.stop()
        mainHandler.removeCallbacks(settleRunnable)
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
            L.i("DuoRiveOff idle frames=$frames")
            mainHandler.postDelayed(this, IDLE_LOG_MS)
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
        try {
            // Release nulls `reader` and closes it; never touch a closed or replaced reader.
            if (released || reader !== rd) return
            image = rd.acquireLatestImage() ?: return
            if (released || reader !== rd) return
            if (!burst.active) return
            val buffer = image.hardwareBuffer ?: return
            val wrapped = Bitmap.wrapHardwareBuffer(buffer, null) ?: return
            val copy = wrapped.copy(Bitmap.Config.ARGB_8888, false) ?: return
            val now = SystemClock.uptimeMillis()
            val n = burst.onFrame()
            // 0 means the burst stopped under us (settle/release); drop this frame.
            if (n == 0) return
            framesInWindow.incrementAndGet()
            val tint = currentTint
            // Publish only if this is still the live sink: a late frame must not repaint a released
            // sink or outlive its generation.
            if (released || reader !== rd) return
            synchronized(publishLock) {
                if (released) return
                frames = frames + (tint to copy)
            }
            lastFrameDurationMs = if (lastFrameAtMs > 0L) now - lastFrameAtMs else 0L
            lastFrameAtMs = now
            val firstOfBurst = !loggedThisBurst
            if (firstOfBurst || now - lastFrameLogAtMs >= FRAME_LOG_MIN_MS) {
                loggedThisBurst = true
                lastFrameLogAtMs = now
                L.i("DuoRiveOff frame ms=$lastFrameDurationMs n=$n settle=false")
            }
            onFrame(tint, copy)
            // Rotate the row colour only, so the next frame is rendered for the next active tint at
            // the same animation clock. A single tint needs no write.
            val actives = activeTints
            if (actives.size > 1) {
                val next = (tintIndex + 1) % actives.size
                tintIndex = next
                currentTint = actives[next]
                try {
                    binding?.setFgColor(currentTint)
                } catch (t: Throwable) {
                    fail(token(t))
                    onDead(token(t))
                }
            }
            // Frames never schedule timers: the burst is bounded by the last real change, so a looping
            // idle state machine cannot keep the renderer alive (C8).
        } catch (t: Throwable) {
            // An intentional close during release raises IllegalStateException; that is not a failure.
            if (!released) {
                fail(token(t))
                onDead(token(t))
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
    private fun fail(reason: String) {
        synchronized(publishLock) { frames = emptyMap() }
        if (failLogged.compareAndSet(false, true)) {
            L.w("DuoRiveOff fail reason=${token(reason)}")
        }
    }

    /**
     * One failed init outcome: the per-attempt `init ok=false` probe plus the existing once-per-process
     * `fail` line. Returns the reason token so the runtime can latch it.
     */
    private fun initFailed(reason: String, startMs: Long): String {
        fail(reason)
        val tk = token(reason)
        L.w(
            "DuoRiveOff init ms=${SystemClock.elapsedRealtime() - startMs} " +
                "ok=false reason=$tk"
        )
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
        private val machine: StateMachineInstance
    ) : Renderer(RendererType.Canvas, false) {

        override fun advance(elapsed: Float) {
            if (hasCppObject) machine.advance(elapsed)
        }

        override fun draw() {
            // Mirror RiveArtboardRenderer.draw: the frameLock makes the pointer check and the native
            // draw one unit, so delete() on the UI thread cannot null the pointer mid-draw.
            synchronized(frameLock) {
                if (hasCppObject) artboard.draw(cppPointer, Fit.CONTAIN, Alignment.CENTER, 1f)
            }
        }
    }

    // ------------------------------------------------------------------------------- tokens

    private fun token(t: Throwable): String =
        token(t.javaClass.simpleName + "_" + t.message.orEmpty())

    /** One line token: whitespace collapsed, bounded under 40 characters. */
    private fun token(text: String): String {
        val flat = text.replace(Regex("\\s+"), "_").trim('_')
        return if (flat.isEmpty()) "none" else flat.take(39)
    }
}
