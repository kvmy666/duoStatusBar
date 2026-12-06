package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas
import android.graphics.Paint
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer

/**
 * The host-facing renderer for the Animated mode: it draws the one offscreen Rive frame for this row's
 * tint at the row's lock/burn-in seat, and falls back to the row's Canvas painter whenever there is no
 * usable frame (not rendered yet, wrong size, recycled, or the sink is gone).
 *
 * [draw] is allocation-free and does no reflection or state reads: the sink lookup is a lambda field,
 * [DuoRiveSink.frameFor] is a map read, and the bitmap is drawn at the cached translation. While the
 * sink is live, the Canvas fallback keeps the ring and indicators painted but yields the event slot to
 * the Rive sink, so the element is never blank and never draws a stale or wrong-sized frame.
 *
 * R37: one painter owns each slot. While the sink is present the Canvas fallback never paints the
 * live-event artwork, and it leaves the middle slot empty while an event is visible but the Rive
 * frame is not ready yet. A frame that vanished from the sink's cache is never reused, so the host
 * cannot alternate a stale Rive pose with the Canvas pose mid-animation.
 */
internal class DuoRiveRing(
    private val inner: DuoHostRenderer,
    private val sink: () -> DuoRiveSink?
) : HostRenderer {

    // Fractional dx/dy placement (lock/burn-in offsets) would alias a nearest-neighbour bitmap draw
    // relative to the vector Canvas painter; filter so the two paths look the same. Created once.
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        // D1-A (panel) and F6 (keyguard hidden) are the host's own skip state; the Rive frame path
        // must obey exactly the same predicate as the Canvas painter, or a hidden host would leak ink.
        if (inner.skipsDrawForHostState()) return
        // A split row paints the ring and the indicators as two passes; one Rive frame is a single
        // group, so a future split-enabled path must never silently drop the indicators.
        if (inner.splitForDraw) {
            inner.draw(canvas, width, height)
            return
        }
        val s = sink()
        if (s == null) {
            // No Animated renderer at all: the Canvas painter owns the row, event art included.
            inner.draw(canvas, width, height)
            return
        }
        val frame = s.frameFor(inner.tint)
        if (frame != null &&
            !frame.isRecycled &&
            frame.width == width &&
            frame.height == height
        ) {
            canvas.drawBitmap(frame, inner.drawDx, inner.drawDy, paint)
            return
        }
        // The sink has no frame for this draw. The Canvas painter keeps the ring and indicators alive,
        // but it never paints the event art while the sink owns the slot, and it leaves the middle
        // empty while a live event is visible (no second, static event pose).
        inner.drawWithoutEventSlot(canvas, width, height)
    }
}
