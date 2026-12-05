package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer

/**
 * One row's renderer: it holds the latest [DuoVisual] and the row's tint, and paints them with the
 * shared [DuoCanvasRing]. It is the per-row half of design §2; wiring it into a host is the integration
 * job, not this lane.
 *
 * [draw] is O(1) and does exactly one [DuoCanvasRing.draw] with cached values: no allocation, no
 * reflection, no [BarTint] call, no state read, no logging. A real state change arrives through
 * [onState], and the row tint through [onTint] (M17: an intensity int is not a colour). A raw hook
 * callback is only ever *resolved* by [resolveTint]; it never commits on its own.
 */
internal class DuoHostRenderer(
    private val ring: DuoCanvasRing,
    private val state: DuoState,
    initialTint: Int = BarTint.WHITE,
    private val tintPicker: (Array<Any?>) -> Int = BarTint::pickTint,
) : HostRenderer, DuoState.Subscriber, AutoCloseable {

    @Volatile
    private var cachedVisual: DuoVisual = state.currentVisual()

    @Volatile
    private var cachedTint: Int = initialTint

    private val subscription: AutoCloseable = state.subscribe(this)

    @Volatile
    private var closed = false

    /** The row colour currently used for drawing; diagnostics/tests read it. */
    val tint: Int get() = cachedTint

    override fun onState(visual: DuoVisual) {
        cachedVisual = visual
    }

    /**
     * Resolves a raw hook callback's arguments to the monochrome tint a row would commit, without
     * touching [cachedTint]. This is the M17 selection only: [BarTint.pickTint] ignores an intensity
     * int, 0 means "no opaque colour" and stays 0 so the caller keeps the previous tint, and an
     * opaque theme ARGB is reduced by [BarTint.monochrome] exactly as [onTint] will store it.
     *
     * A raw `onDarkChanged` burst must never be committed directly: the archive stores the
     * stabiliser's black/white (`DuoRuntime.kt:622-623,650-653,1018`), not each callback. Keeping the
     * selection pure makes an accidental raw commit impossible.
     */
    fun resolveTint(arguments: Array<Any?>): Int {
        val picked = tintPicker(arguments)
        return if (picked == 0) 0 else BarTint.monochrome(picked)
    }

    /**
     * Commits [color] as the row tint. This is the only path that changes [cachedTint]; a raw hook
     * callback must be resolved first and passed through the stabiliser. Callers pass the stabilised
     * value the archive stores: `BarTint.fgColor(context, host)` (`DuoRuntime.kt:622-623`) or the
     * colour [BarTint.update] actually committed (`:650-653`); the ring is then drawn with
     * `visual.copy(fgColor = duoRow.tint)` (`:1018`). 0 keeps the previous tint.
     */
    fun onTint(color: Int) {
        if (color != 0) cachedTint = BarTint.monochrome(color)
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        ring.draw(canvas, width, height, cachedVisual, cachedTint)
    }

    override fun close() {
        if (closed) return
        closed = true
        subscription.close()
    }
}
