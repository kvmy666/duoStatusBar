package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas
import android.os.SystemClock
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer

/**
 * One row's renderer: it holds the latest [DuoVisual] and the row's tint, and paints them with the
 * shared [DuoCanvasRing]. It is the per-row half of design §2.
 *
 * [draw] is O(1) and does at most two [DuoCanvasRing.draw] calls with cached values: no allocation, no
 * reflection, no [BarTint] call, no state read, no logging. A real state change arrives through
 * [onState], the row tint through [onTint] (M17: an intensity int is not a colour), and the row's
 * lock/burn-in/split/skip geometry through [configure]/[panelOpen]. A raw hook callback is only ever
 * *resolved* by [resolveTint]; it never commits on its own.
 */
internal class DuoHostRenderer(
    initialRing: DuoCanvasRing,
    private val state: DuoState,
    initialTint: Int = BarTint.WHITE,
    /** D1-A: only the home host skips while the panel moves. */
    private val skipWhilePanelOpen: Boolean = false,
    /**
     * R36b-F6: only the keyguard host skips while the keyguard is not showing. The keyguard host was
     * being repainted while it was invisible (`p151 keyguard draw=735`); the runtime owns the state and
     * flips it on transitions only, so [draw] never reads the platform.
     */
    private val skipWhileKeyguardHidden: Boolean = false,
    private val tintPicker: (Array<Any?>) -> Int = BarTint::pickTint,
) : HostRenderer, DuoState.Subscriber, AutoCloseable {

    /** The painter can be swapped when the design style changes; a volatile read per draw. */
    @Volatile
    private var ring: DuoCanvasRing = initialRing

    @Volatile
    private var cachedVisual: DuoVisual = state.currentVisual()

    @Volatile
    private var cachedTint: Int = initialTint

    /** D1-A: true while the panel is not fully closed; only a skip row stops drawing. */
    @Volatile
    var panelOpen: Boolean = false

    /** R36b-F6: true while the keyguard is not showing; only the keyguard skip row stops drawing. */
    @Volatile
    var keyguardHidden: Boolean = false

    /** The lock/burn-in drawing translation inside the host canvas. */
    @Volatile
    private var dx: Float = 0f

    @Volatile
    private var dy: Float = 0f

    /** Split drawing: RING + INDICATORS in the same canvas, the indicators shifted by [indicatorShift]. */
    @Volatile
    private var split: Boolean = false

    @Volatile
    private var indicatorShift: Float = 0f

    private val subscription: AutoCloseable = state.subscribe(this)

    @Volatile
    private var closed = false

    /** The row colour currently used for drawing; diagnostics/tests read it. */
    val tint: Int get() = cachedTint

    /** The lock/burn-in drawing translation, so the Rive layer paints the frame at the same seat. */
    internal val drawDx: Float get() = dx
    internal val drawDy: Float get() = dy

    /** The visual this renderer would draw; diagnostics/tests read it. */
    internal val visualForTest: DuoVisual get() = cachedVisual

    /** The shared state this renderer reads; a runtime test proves every row uses one instance. */
    internal val stateForTest: DuoState get() = state

    /** True when this row is the panel-skip host (home). */
    internal val skipsForPanelForTest: Boolean get() = skipWhilePanelOpen

    /** True when this row is the keyguard-skip host (keyguard). */
    internal val skipsForKeyguardForTest: Boolean get() = skipWhileKeyguardHidden

    /** True while this row draws the split ring + indicators; a Rive frame is a single group. */
    internal val splitForDraw: Boolean get() = split

    /**
     * The one host-state skip predicate: the home row stops while the panel is out (D1-A) and the
     * keyguard row stops while the lock screen is not showing (F6). The Rive frame path reads this too,
     * so both painters obey the same state.
     */
    internal fun skipsDrawForHostState(): Boolean =
        (panelOpen && skipWhilePanelOpen) || (keyguardHidden && skipWhileKeyguardHidden)

    /** Installs the per-row drawing geometry; called on adopt/settings/lock/burn-in changes only. */
    fun configure(dx: Float, dy: Float, split: Boolean, indicatorShift: Float) {
        this.dx = dx
        this.dy = dy
        this.split = split
        this.indicatorShift = indicatorShift
    }

    /** Swaps the painter after a design-style change. */
    fun setRing(next: DuoCanvasRing) {
        ring = next
    }

    override fun onState(visual: DuoVisual) {
        cachedVisual = visual
    }

    /**
     * Resolves a raw hook callback's arguments to the monochrome tint a row would commit, without
     * touching [cachedTint]. This is the M17 selection only: [BarTint.pickTint] ignores an intensity
     * int, 0 means "no opaque colour" and stays 0 so the caller keeps the previous tint, and an
     * opaque theme ARGB is reduced by [BarTint.monochrome] exactly as [onTint] will store it.
     */
    fun resolveTint(arguments: Array<Any?>): Int {
        val picked = tintPicker(arguments)
        return if (picked == 0) 0 else BarTint.monochrome(picked)
    }

    /**
     * Commits [color] as the row tint. This is the only path that changes [cachedTint]; a raw hook
     * callback must be resolved first and passed through the stabiliser. Callers pass the stabilised
     * value the archive stores: `BarTint.fgColor(context, host)`. 0 keeps the previous tint.
     */
    fun onTint(color: Int) {
        if (color != 0) cachedTint = BarTint.monochrome(color)
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        if (skipsDrawForHostState()) return
        val painter = ring
        val visual = cachedVisual
        val color = cachedTint
        val now = SystemClock.uptimeMillis()
        if (split) {
            painter.draw(canvas, width, height, visual, color, DuoPart.RING, now, dx, dy)
            painter.draw(
                canvas,
                width,
                height,
                visual,
                color,
                DuoPart.INDICATORS,
                now,
                dx + indicatorShift,
                dy
            )
        } else {
            painter.draw(canvas, width, height, visual, color, DuoPart.ALL, now, dx, dy)
        }
    }

    /**
     * The Animated fallback: paints the ring and indicators from the cached visual, but never the
     * Canvas event art. When a live event owns the slot and it has Canvas art and the Rive frame is
     * not ready yet, the middle is left empty instead of showing the idle occupant under it (R37 bug
     * 1). An event with no Canvas art (MIC/LOCATION/VOLUME) keeps the middle, so a rare frame gap
     * never drops the Wi-Fi/DND glyph.
     */
    fun drawWithoutEventSlot(canvas: Canvas, width: Int, height: Int) {
        if (skipsDrawForHostState()) return
        val painter = ring
        val visual = cachedVisual
        val color = cachedTint
        val now = SystemClock.uptimeMillis()
        val drawMiddle = !(visual.eventVisible && DuoEventArt.hasArt(visual.eventType))
        if (split) {
            painter.draw(
                canvas,
                width,
                height,
                visual,
                color,
                DuoPart.RING,
                now,
                dx,
                dy,
                drawEventArt = false,
                drawMiddle = drawMiddle
            )
            painter.draw(
                canvas,
                width,
                height,
                visual,
                color,
                DuoPart.INDICATORS,
                now,
                dx + indicatorShift,
                dy,
                drawEventArt = false,
                drawMiddle = drawMiddle
            )
        } else {
            painter.draw(
                canvas,
                width,
                height,
                visual,
                color,
                DuoPart.ALL,
                now,
                dx,
                dy,
                drawEventArt = false,
                drawMiddle = drawMiddle
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        subscription.close()
    }
}
