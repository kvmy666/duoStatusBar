package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType

/**
 * The Compact painter's live-event artwork. [DuoCanvasRing] decides *whether* an event is drawn; this
 * draws it in the event slot at the ring centre [cx],[cy] with the artboard scale k.
 *
 * **One geometry, two renderers (AGENTS C9).** Every number below is the Rive scene's own
 * (`rive/duo/scene_old.rml` and `scene.rml` share the event nodes verbatim): the slot is the
 * `eventGroup` rest pose the state machine keys (`EventIdle`, `EventScreenshot`, `EventFlashlight`:
 * x -0.5, y 1, scale 1), i.e. the Wi-Fi glyph's visual centre, and every icon is drawn at the size it
 * is authored at, with no extra scale. `DuoEventParityRasterTest` parses the scene and fails when the
 * two drift. The Rive scene owns the motion (alarm bounce, flashlight press, unlock shackle); this
 * fallback draws each icon's final pose, so an event never leaves the middle slot blank when the
 * native renderer is unavailable.
 *
 * **Allocation.** All paths and rects are built once with the class; a frame allocates nothing.
 */
internal class DuoEventArt {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val screenshotBody = polyline(SCREENSHOT_BODY, closed = true)
    private val screenshotBrackets = Array(SCREENSHOT_BRACKETS.size) {
        polyline(SCREENSHOT_BRACKETS[it], closed = false)
    }
    private val unlockShackle = polyline(UNLOCK_SHACKLE, closed = false)
    private val unlockBody = RectF(
        -UNLOCK_BODY_W / 2f, UNLOCK_BODY_Y - UNLOCK_BODY_H / 2f,
        UNLOCK_BODY_W / 2f, UNLOCK_BODY_Y + UNLOCK_BODY_H / 2f
    )
    private val callHandset = polyline(CALL_HANDSET, closed = false)
    private val flashlightBody = polyline(FLASHLIGHT_BODY, closed = true)
    private val flashlightBeams = Array(FLASHLIGHT_BEAMS.size) {
        polyline(FLASHLIGHT_BEAMS[it], closed = true)
    }
    private val flashlightTrack = RectF(
        -FLASHLIGHT_TRACK_W / 2f, FLASHLIGHT_TRACK_Y - FLASHLIGHT_TRACK_H / 2f,
        FLASHLIGHT_TRACK_W / 2f, FLASHLIGHT_TRACK_Y + FLASHLIGHT_TRACK_H / 2f
    )

    /**
     * Draws the live-event artwork in the event slot. The slot follows the middle slot exactly as
     * Rive's `eventSlot` does (y = middleY, scale = middleScale), and the icon sits at the
     * `eventGroup` rest offset inside it.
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
        val type = visual.eventType
        if (!hasArt(type)) return
        val s = visual.middleScale
        canvas.save()
        canvas.translate(
            cx + EVENT_SLOT_X * s * k,
            cy + (visual.middleY + EVENT_SLOT_Y * s) * k
        )
        canvas.scale(k * s, k * s)
        when (type) {
            LiveEventType.ALARM.riveId -> drawAlarm(canvas, color)
            LiveEventType.SCREENSHOT.riveId -> drawScreenshot(canvas, color)
            LiveEventType.FLASHLIGHT.riveId -> drawFlashlight(canvas, color, flashElapsedMs)
            LiveEventType.UNLOCK.riveId -> drawUnlock(canvas, color)
            LiveEventType.CALL.riveId -> drawCall(canvas, color)
        }
        canvas.restore()
    }

    private fun drawAlarm(canvas: Canvas, color: Int) {
        stroke.color = color
        fill.color = color
        // Z-order follows the scene (`scene.rml:233-234`): the ring is declared last, and in this Rive
        // file earlier siblings paint on top, so the body is painted first (under every detail) and the
        // legs/bells/hands/pin land above it. Hands are above the pin; the body is `scene.rml:303-310`.
        stroke.strokeWidth = ALARM_BODY_STROKE
        canvas.drawCircle(0f, 0f, ALARM_BODY_R, stroke)
        canvas.drawCircle(0f, 0f, ALARM_PIN_R, fill)
        stroke.strokeWidth = ALARM_HAND_STROKE
        canvas.drawLine(0f, 0f, ALARM_HOUR_X, 0f, stroke)
        canvas.drawLine(0f, 0f, 0f, ALARM_MINUTE_Y, stroke)
        canvas.drawCircle(-ALARM_BELL_X, ALARM_BELL_Y, ALARM_BELL_R, fill)
        canvas.drawCircle(ALARM_BELL_X, ALARM_BELL_Y, ALARM_BELL_R, fill)
        stroke.strokeWidth = ALARM_LEG_STROKE
        for (leg in ALARM_LEGS) canvas.drawLine(leg[0], leg[1], leg[2], leg[3], stroke)
    }

    private fun drawScreenshot(canvas: Canvas, color: Int) {
        stroke.color = color
        fill.color = color
        stroke.strokeWidth = SCREENSHOT_BRACKET_STROKE
        for (bracket in screenshotBrackets) canvas.drawPath(bracket, stroke)
        stroke.strokeWidth = SCREENSHOT_BODY_STROKE
        canvas.drawPath(screenshotBody, stroke)
        canvas.drawCircle(0f, SCREENSHOT_LENS_Y, SCREENSHOT_LENS_R, stroke)
        canvas.drawCircle(0f, SCREENSHOT_LENS_Y, SCREENSHOT_DOT_R, fill)
    }

    /** The unlock timeline's last pose: the shackle lifted open (EventUnlock frame 54). */
    private fun drawUnlock(canvas: Canvas, color: Int) {
        stroke.color = color
        fill.color = color
        canvas.save()
        canvas.translate(UNLOCK_OPEN_DX, UNLOCK_OPEN_DY)
        stroke.strokeWidth = UNLOCK_SHACKLE_STROKE
        canvas.drawPath(unlockShackle, stroke)
        canvas.restore()
        canvas.drawRoundRect(unlockBody, UNLOCK_BODY_RADIUS, UNLOCK_BODY_RADIUS, fill)
    }

    private fun drawCall(canvas: Canvas, color: Int) {
        stroke.color = color
        stroke.strokeWidth = CALL_HANDSET_STROKE
        canvas.drawPath(callHandset, stroke)
        stroke.strokeWidth = CALL_WAVE_STROKE
        for (wave in CALL_WAVES) canvas.drawLine(wave[0], wave[1], wave[2], wave[3], stroke)
    }

    /**
     * The torch at `eventFlashlightIcon` (y -2, scale 2.321 inside the slot). Paint order follows
     * Rive (its first sibling is on top): body, toggle track, beads, head line, then the light.
     */
    private fun drawFlashlight(canvas: Canvas, color: Int, flashElapsedMs: Long) {
        val progress = (flashElapsedMs.toFloat() / FLASHLIGHT_RAMP_MS).coerceIn(0f, 1f)
        canvas.save()
        canvas.translate(0f, FLASHLIGHT_ICON_Y)
        canvas.scale(FLASHLIGHT_ICON_SCALE, FLASHLIGHT_ICON_SCALE)
        fill.color = color
        canvas.drawPath(flashlightBody, fill)
        fill.color = FLASHLIGHT_DARK
        canvas.drawOval(flashlightTrack, fill)
        fill.color = scaleAlpha(FLASHLIGHT_BEAD_ON, progress)
        canvas.drawCircle(0f, FLASHLIGHT_BEAD_ON_Y, FLASHLIGHT_BEAD_R, fill)
        fill.color = scaleAlpha(FLASHLIGHT_BEAD_OFF, 1f - progress)
        canvas.drawCircle(0f, FLASHLIGHT_BEAD_OFF_Y, FLASHLIGHT_BEAD_R, fill)
        stroke.color = FLASHLIGHT_DARK
        stroke.strokeWidth = FLASHLIGHT_HEAD_LINE_STROKE
        canvas.drawLine(
            -FLASHLIGHT_HEAD_LINE_X, FLASHLIGHT_HEAD_LINE_Y,
            FLASHLIGHT_HEAD_LINE_X, FLASHLIGHT_HEAD_LINE_Y, stroke
        )
        // Outer, mid, inner: the inner cone is the scene's first sibling, so it paints last. A cached
        // descending index keeps the frame allocation-free (no IntProgression per draw).
        var beam = flashlightBeams.size - 1
        while (beam >= 0) {
            fill.color = scaleAlpha(FLASHLIGHT_BEAM_COLORS[beam], progress)
            canvas.drawPath(flashlightBeams[beam], fill)
            beam--
        }
        canvas.restore()
    }

    companion object {
        const val FLASHLIGHT_RAMP_MS = 500L

        /** Event types this painter has artwork for; any other type leaves the middle slot intact. */
        fun hasArt(type: Int): Boolean =
            type == LiveEventType.ALARM.riveId ||
                type == LiveEventType.FLASHLIGHT.riveId ||
                type == LiveEventType.SCREENSHOT.riveId ||
                type == LiveEventType.UNLOCK.riveId ||
                type == LiveEventType.CALL.riveId

        /**
         * The live-event slot inside the middle slot: Rive's `eventGroup` rest pose as the state
         * machine keys it (`EventIdle` x -0.5, y 1), the Wi-Fi glyph's visual centre.
         */
        const val EVENT_SLOT_X = -0.5f
        const val EVENT_SLOT_Y = 1f

        // ------------------------------------------------------------- alarm (eventAlarmIcon)
        val ALARM_LEGS = arrayOf(floatArrayOf(-7f, 16f, -12f, 24f), floatArrayOf(7f, 16f, 12f, 24f))
        const val ALARM_LEG_STROKE = 4f
        const val ALARM_BELL_X = 12f
        const val ALARM_BELL_Y = -20f
        const val ALARM_BELL_R = 7f
        const val ALARM_BODY_R = 18f
        const val ALARM_BODY_STROKE = 4.5f
        const val ALARM_MINUTE_Y = -10f
        const val ALARM_HOUR_X = 9f
        const val ALARM_HAND_STROKE = 3f
        const val ALARM_PIN_R = 2f

        // ---------------------------------------------------- screenshot (eventScreenshotIcon)
        val SCREENSHOT_BRACKETS = arrayOf(
            floatArrayOf(-14f, -21f, -23f, -21f, -23f, -12f),
            floatArrayOf(14f, -21f, 23f, -21f, 23f, -12f),
            floatArrayOf(-23f, 12f, -23f, 21f, -14f, 21f),
            floatArrayOf(23f, 12f, 23f, 21f, 14f, 21f),
        )
        const val SCREENSHOT_BRACKET_STROKE = 4f
        val SCREENSHOT_BODY = floatArrayOf(
            -13f, -3f, -6f, -3f, -3f, -7f, 3f, -7f, 6f, -3f, 13f, -3f, 13f, 15f, -13f, 15f
        )
        const val SCREENSHOT_BODY_STROKE = 3.5f
        const val SCREENSHOT_LENS_Y = 6f
        const val SCREENSHOT_LENS_R = 6.5f
        const val SCREENSHOT_DOT_R = 2f

        // ------------------------------------------------------------ unlock (eventUnlockIcon)
        const val UNLOCK_BODY_W = 26f
        const val UNLOCK_BODY_H = 20f
        const val UNLOCK_BODY_Y = 7f
        const val UNLOCK_BODY_RADIUS = 4f
        val UNLOCK_SHACKLE = floatArrayOf(
            -7f, -1f, -7f, -8f, -6f, -12f, -3f, -15f, 3f, -15f, 6f, -12f, 7f, -8f, 7f, -1f
        )
        const val UNLOCK_SHACKLE_STROKE = 4.5f
        /** `EventUnlock` keys the shackle node to (9, -2) at frame 54: the open pose it ends on. */
        const val UNLOCK_OPEN_DX = 9f
        const val UNLOCK_OPEN_DY = -2f

        // ---------------------------------------------------------------- call (eventCallIcon)
        val CALL_HANDSET = floatArrayOf(-13f, -9f, -9f, 6f, 0f, 11f, 9f, 6f, 13f, -9f)
        const val CALL_HANDSET_STROKE = 5f
        val CALL_WAVES = arrayOf(floatArrayOf(13f, -2f, 20f, 3f), floatArrayOf(17f, -8f, 23f, -3f))
        const val CALL_WAVE_STROKE = 3f

        // ---------------------------------------------------- flashlight (eventFlashlightIcon)
        const val FLASHLIGHT_ICON_Y = -2f
        const val FLASHLIGHT_ICON_SCALE = 2.321f
        val FLASHLIGHT_BODY = floatArrayOf(
            -4.6f, -11f, 4.6f, -11f, 4.6f, -7.3f, 5.7f, -7.3f, 3.2f, -3.1f, 3.2f, 9f,
            2.2f, 11f, -2.2f, 11f, -3.2f, 9f, -3.2f, -3.1f, -5.7f, -7.3f, -4.6f, -7.3f
        )
        /** Beam fill (inner), mid and outer cones, in scene order. */
        val FLASHLIGHT_BEAMS = arrayOf(
            floatArrayOf(-3f, -11f, 3f, -11f, 12f, -17f, -12f, -17f),
            floatArrayOf(-3f, -11f, 3f, -11f, 14f, -17f, -14f, -17f),
            floatArrayOf(-3f, -11f, 3f, -11f, 17f, -18f, -17f, -18f),
        )
        val FLASHLIGHT_BEAM_COLORS = intArrayOf(0x66FFFFFF, 0x22FFFFFF, 0x11FFFFFF)
        const val FLASHLIGHT_DARK = 0xFF121A2A.toInt()
        const val FLASHLIGHT_HEAD_LINE_X = 5.7f
        const val FLASHLIGHT_HEAD_LINE_Y = -7.3f
        const val FLASHLIGHT_HEAD_LINE_STROKE = 1.2f
        const val FLASHLIGHT_TRACK_W = 3.2f
        const val FLASHLIGHT_TRACK_H = 5.6f
        const val FLASHLIGHT_TRACK_Y = 0.7f
        const val FLASHLIGHT_BEAD_R = 0.9f
        const val FLASHLIGHT_BEAD_OFF_Y = 2.2f
        const val FLASHLIGHT_BEAD_ON_Y = -0.8f
        const val FLASHLIGHT_BEAD_OFF = 0xFFFFB86B.toInt()
        const val FLASHLIGHT_BEAD_ON = 0xFFFFFFFF.toInt()

        private fun polyline(xy: FloatArray, closed: Boolean): Path = Path().apply {
            moveTo(xy[0], xy[1])
            var i = 2
            while (i < xy.size) {
                lineTo(xy[i], xy[i + 1])
                i += 2
            }
            if (closed) close()
        }

        /** [argb] with its own alpha multiplied by [factor] (Rive's nested opacity). */
        private fun scaleAlpha(argb: Int, factor: Float): Int {
            val a = ((argb ushr 24) * factor.coerceIn(0f, 1f) + 0.5f).toInt()
            return (a shl 24) or (argb and 0x00FFFFFF)
        }
    }
}
