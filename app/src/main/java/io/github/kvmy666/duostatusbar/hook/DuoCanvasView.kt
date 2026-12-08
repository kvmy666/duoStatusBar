package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts
import io.github.kvmy666.duostatusbar.settings.DuoPrefs

/**
 * A thin [View] adapter over [DuoCanvasRing] — no Rive, no native code, nothing that can fault.
 *
 * It exists for two reasons:
 *
 *  1. **Stage 1** of the on-device test: inserting into `system_icons` and hiding the stock icons can
 *     be verified with zero native risk, separately from Rive.
 *  2. **Fallback**: if Rive fails to come up, the status bar still shows a right-looking element
 *     instead of a hole (FR-21).
 *
 * The drawing itself lives in [DuoCanvasRing] so the same pixels can be painted into any host canvas;
 * this class only owns the view lifecycle (invalidation, the animation tick, active gating).
 */
internal class DuoCanvasView(
    context: Context,
    part: DuoPart = DuoPart.ALL,
    designStyle: String = DuoPrefs.DESIGN_OLD,
    contain: Boolean = false
) : View(context), DuoElement {

    private val ring = DuoCanvasRing(
        classic = DuoPrefs.normalizeDesignStyle(designStyle) == DuoPrefs.DESIGN_OLD,
        contain = contain
    )

    private var incoming: DuoVisual? = null

    /**
     * Whether this view is on screen. A hidden Canvas copy still receives snapshots (so it is current
     * when revealed), but it must not invalidate or run the dot-fill tick while nobody can see it.
     */
    private var renderActive = true

    private var visual: DuoVisual = part.apply(
        DuoMapping.visual(
            level = 100, charging = false, saver = false, showPercent = true,
            wifiLevel = 3, cellLevel = 4, airplane = false
        )
    )

    private var ticking = false
    private val tick = Runnable {
        ticking = false
        step()
    }

    override var part: DuoPart = part
        set(value) {
            if (field == value) return
            field = value
            val current = incoming ?: return
            incoming = null
            render(current)
        }

    override val ui: View get() = this
    override val rendererName: String get() = "Canvas"
    override val isReady: Boolean get() = true

    override fun start(): Boolean = true

    /** Canvas draws from the first frame, so readiness is never deferred. */
    override fun onReady(action: () -> Unit) = action()

    override fun onFailed(action: () -> Unit) = Unit

    override fun render(v: DuoVisual) {
        try {
            if (v == incoming) return
            incoming = v
            if (renderActive) step()
        } catch (t: Throwable) {
            L.w("canvas render: ${t.message}")
        }
    }

    override fun setRenderActive(active: Boolean) {
        if (renderActive == active) return
        renderActive = active
        if (active) {
            step()
        } else {
            removeCallbacks(tick)
            ticking = false
        }
    }

    /** Draws the current fill frame and keeps invalidating until a dot has finished becoming a moon. */
    private fun step() {
        val next = incoming ?: return
        visual = ring.step(next, part, SystemClock.uptimeMillis())
        invalidate()
        if (ring.isAnimating() && !ticking) {
            ticking = true
            postOnAnimation(tick)
        }
    }

    /** The arrival itself is Rive's to run. The dot fill above is the only motion this view owns. */
    override fun reveal(ms: Int) = Unit

    override fun teardown() {
        removeCallbacks(tick)
        ticking = false
        renderActive = false
        ring.reset()
    }

    override fun onDraw(canvas: Canvas) {
        // R41-B1: last-draw evidence; additive and never throws.
        SurfaceFacts.noteDraw(this)
        try {
            ring.draw(
                canvas,
                width,
                height,
                visual,
                visual.fgColor,
                part,
                SystemClock.uptimeMillis()
            )
        } catch (t: Throwable) {
            // A drawing failure must never repeat: draw nothing rather than throw every frame.
            L.w("canvas onDraw: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
