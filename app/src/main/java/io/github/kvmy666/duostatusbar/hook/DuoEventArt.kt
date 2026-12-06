package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType

/**
 * The Compact painter's live-event artwork, moved verbatim out of [DuoCanvasRing] (R37) so the event
 * geometry has one owner file. [DuoCanvasRing] decides *whether* an event is drawn; this draws it in
 * the event slot at the ring centre [cx],[cy] with the artboard scale k.
 */
internal class DuoEventArt {

    private val eventPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eventStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // Event artwork: these paths are only built when a live event is actually drawn (drawEvent).
    private fun drawScreenshot(canvas: Canvas, color: Int) {
        eventStrokePaint.color = color
        eventStrokePaint.strokeWidth = 4f
        // Four corner brackets.
        canvas.drawLine(-14f, -21f, -23f, -21f, eventStrokePaint)
        canvas.drawLine(-23f, -21f, -23f, -12f, eventStrokePaint)
        canvas.drawLine(14f, -21f, 23f, -21f, eventStrokePaint)
        canvas.drawLine(23f, -21f, 23f, -12f, eventStrokePaint)
        canvas.drawLine(-23f, 12f, -23f, 21f, eventStrokePaint)
        canvas.drawLine(-23f, 21f, -14f, 21f, eventStrokePaint)
        canvas.drawLine(23f, 12f, 23f, 21f, eventStrokePaint)
        canvas.drawLine(23f, 21f, 14f, 21f, eventStrokePaint)
        eventStrokePaint.strokeWidth = 3.5f
        // Camera body with the small top hump.
        val body = Path().apply {
            moveTo(-13f, -3f); lineTo(-6f, -3f); lineTo(-3f, -7f); lineTo(3f, -7f)
            lineTo(6f, -3f); lineTo(13f, -3f); lineTo(13f, 15f); lineTo(-13f, 15f)
            close()
        }
        canvas.drawPath(body, eventStrokePaint)
        canvas.drawCircle(0f, 6f, 6.5f, eventStrokePaint)
        eventPaint.color = color
        canvas.drawCircle(0f, 6f, 2f, eventPaint)
    }

    private fun drawAlarm(canvas: Canvas, color: Int) {
        eventStrokePaint.color = color
        eventStrokePaint.strokeWidth = 4f
        canvas.drawLine(-7f, 16f, -12f, 24f, eventStrokePaint)
        canvas.drawLine(7f, 16f, 12f, 24f, eventStrokePaint)
        eventPaint.color = color
        canvas.drawCircle(-12f, -20f, 7f, eventPaint)
        canvas.drawCircle(12f, -20f, 7f, eventPaint)
        eventStrokePaint.strokeWidth = 4.5f
        canvas.drawCircle(0f, 0f, 18f, eventStrokePaint)
        eventStrokePaint.strokeWidth = 3f
        canvas.drawLine(0f, 0f, 0f, -10f, eventStrokePaint)
        canvas.drawLine(0f, 0f, 9f, 0f, eventStrokePaint)
        eventPaint.color = color
        canvas.drawCircle(0f, 0f, 2f, eventPaint)
    }

    /**
     * Draws the live-event artwork in the event slot. The Rive scene owns the motion (alarm bounce,
     * flashlight press); this fallback owns only the same final geometry, so an event never leaves
     * the middle slot blank when the native renderer is unavailable.
     */
    fun draw(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        k: Float,
        visual: DuoVisual,
        color: Int,
        flashElapsedMs: Long,
    ) {
        canvas.save()
        canvas.translate(
            cx + EVENT_SLOT_X * k,
            cy + (visual.middleY + EVENT_SLOT_Y * visual.middleScale) * k
        )
        val eventScale = if (visual.eventType == LiveEventType.ALARM.riveId) {
            EVENT_ICON_SCALE
        } else {
            1f
        }
        canvas.scale(
            k * visual.middleScale * eventScale,
            k * visual.middleScale * eventScale
        )
        val isFlashlight = visual.eventType == LiveEventType.FLASHLIGHT.riveId
        if (isFlashlight) {
            canvas.save()
            canvas.scale(2.321f, 2.321f)
            val progress = (flashElapsedMs.toFloat() /
                FLASHLIGHT_RAMP_MS).coerceIn(0f, 1f)
            eventPaint.color = android.graphics.Color.argb(
                (0x66 * progress).toInt(), 255, 255, 255
            )
            canvas.drawPath(flashlightBeamPath, eventPaint)
        }
        if (visual.eventType == LiveEventType.ALARM.riveId) {
            drawAlarm(canvas, color)
            canvas.restore()
            return
        }
        if (visual.eventType == LiveEventType.SCREENSHOT.riveId) {
            drawScreenshot(canvas, color)
            canvas.restore()
            return
        }
        val path = when (visual.eventType) {
            LiveEventType.FLASHLIGHT.riveId -> flashlightPath
            else -> {
                canvas.restore()
                return
            }
        }
        eventPaint.color = color
        canvas.drawPath(path, eventPaint)
        if (isFlashlight) {
            val progress = (flashElapsedMs.toFloat() /
                FLASHLIGHT_RAMP_MS).coerceIn(0f, 1f)
            eventPaint.color = 0xFF121A2A.toInt()
            eventStrokePaint.color = 0xFF121A2A.toInt()
            eventStrokePaint.strokeWidth = 1.2f
            canvas.drawLine(-5.7f, -7.3f, 5.7f, -7.3f, eventStrokePaint)
            eventStrokePaint.strokeWidth = 3f
            // Built only while the flashlight event is visible (see drawEvent).
            val track = RectF(-1.6f, -2.1f, 1.6f, 3.5f)
            canvas.drawRoundRect(track, 1.6f, 1.6f, eventPaint)
            eventPaint.color = android.graphics.Color.argb(
                ((1f - progress) * 255).toInt(), 255, 184, 107
            )
            canvas.drawCircle(0f, 2.2f - 3.0f * progress, 0.9f, eventPaint)
            eventPaint.color = android.graphics.Color.argb(
                (progress * 255).toInt(), 255, 255, 255
            )
            canvas.drawCircle(0f, 2.2f - 3.0f * progress, 0.9f, eventPaint)
            canvas.restore()
        }
        canvas.restore()
    }

    companion object {
        const val FLASHLIGHT_RAMP_MS = 500L

        /** Event types this painter has artwork for; any other type leaves the middle slot intact. */
        fun hasArt(type: Int): Boolean =
            type == LiveEventType.ALARM.riveId ||
                type == LiveEventType.FLASHLIGHT.riveId ||
                type == LiveEventType.SCREENSHOT.riveId

        /** The live-event slot, relative to the ring centre, matching Rive's eventGroup. */
        const val EVENT_SLOT_X = -0.5f
        /** Matches Rive's eventGroup local Y, inside the scaled middle/event slot. */
        const val EVENT_SLOT_Y = 17f

        /** Alarm artwork is authored at 2x; screenshot/flashlight paths are already final-size. */
        const val EVENT_ICON_SCALE = 2.0f

        /** Owned vertical torch matching the QS affordance: cap bar, shoulders, handle, switch. */
        val flashlightPath = Path().apply {
            moveTo(-4.6f, -11f); lineTo(4.6f, -11f); lineTo(4.6f, -7.3f); lineTo(5.7f, -7.3f)
            lineTo(3.2f, -3.1f); lineTo(3.2f, 9f)
            cubicTo(3.2f, 10.1f, 2.5f, 11f, 1.4f, 11f)
            cubicTo(0.5f, 11f, 0f, 11f, -1.4f, 11f)
            cubicTo(-2.5f, 11f, -3.2f, 10.1f, -3.2f, 9f)
            lineTo(-3.2f, -3.1f); lineTo(-5.7f, -7.3f); lineTo(-4.6f, -7.3f)
            close()
        }
        /** Cone of light from the cap: narrow at the mouth, wider at the top. */
        val flashlightBeamPath = Path().apply {
            moveTo(-3f, -11f); lineTo(3f, -11f); lineTo(12f, -17f); lineTo(-12f, -17f)
            close()
        }

    }
}
