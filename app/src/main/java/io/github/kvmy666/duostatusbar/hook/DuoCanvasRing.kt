package io.github.kvmy666.duostatusbar.hook

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType

/**
 * The pure Canvas painter for the Duo element — no `View`, no clipping, no native code.
 *
 * This is the drawing [DuoCanvasView] used to own, moved out so any host canvas can paint the same
 * pixels: the R1 Compatible renderer (design §2) paints it into the adopted stock battery. It keeps
 * the exact constants, paths and paint order of the old view, so the R35 raster tests stay the gate.
 *
 * It covers only the two real designs: classic/single (the app logo) and dual. `classic` is the
 * normalized `designStyle` decision; nothing else invents a third drawing.
 *
 * The painter also owns the only motion the Canvas path has: [DotMoonMotion] filling a gray dot into
 * the DND crescent, and the charge settle / flashlight ramp clocks. [step] advances those clocks and
 * returns the visual to draw; [draw] paints the supplied visual.
 *
 * Allocation rule: the normal draw path allocates nothing. The dot/moon tables are preallocated and
 * the side signs are a companion array. A [LinearGradient] is built only while a download wash is
 * actually active, and the screenshot/flashlight artwork may build its [Path]/[RectF] only while that
 * live event is actually visible — never on an ordinary frame.
 */
internal class DuoCanvasRing(
    private val classic: Boolean,
    private val contain: Boolean = false,
) {

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val moonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val wifiPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val eventPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eventStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arcBounds = RectF()

    /** Preallocated dot/moon tables; refilled each frame so the draw path makes no arrays. */
    private val cells = FloatArray(4)
    private val moons = FloatArray(4)

    /**
     * The foreground colour for this frame. [draw] sets it from its `tint` argument, which lets a host
     * paint the same geometry in its row tint without copying the whole [DuoVisual].
     */
    private var fgColor = 0

    /** Grows a gray signal dot into the white Do Not Disturb crescent. See [DotMoonMotion]. */
    private var motion = DotMoonMotion()
    /** When the bolt first appeared, so the Canvas clone can pulse when ChargeIn settles (1.6 s). */
    private var chargeStartedAt = 0L
    private var wasCharging = false
    private var flashlightStartedAt = 0L
    private var wasFlashlightVisible = false
    private var animating = false

    /**
     * Advances the motion clocks for [next] at [nowMs] and returns the visual to draw, with [part]
     * forcing the group opacities. [isAnimating] reports whether a frame is still needed.
     */
    fun step(
        next: DuoVisual,
        part: DuoPart,
        nowMs: Long = SystemClock.uptimeMillis()
    ): DuoVisual {
        if (next.charging && !wasCharging) chargeStartedAt = nowMs
        wasCharging = next.charging
        val flashVisible = next.eventVisible && next.eventType == LiveEventType.FLASHLIGHT.riveId
        if (flashVisible && !wasFlashlightVisible) flashlightStartedAt = nowMs
        wasFlashlightVisible = flashVisible
        // visualForDraw keeps the normal ALL frame copy-free: when both groups are already 1 it
        // returns the motion visual itself. A split part (or a faded group) still copies.
        val visual = visualForDraw(motion.push(next, nowMs), part)
        val pulseRunning = visual.charging &&
            (nowMs - chargeStartedAt) in ChargeMotion.SETTLE_START_MS..ChargeMotion.SETTLE_END_MS
        val flashRampRunning = flashVisible && (nowMs - flashlightStartedAt) < FLASHLIGHT_RAMP_MS
        animating = motion.running || pulseRunning || flashRampRunning
        return visual
    }

    /** True while the dot fill, the charge settle pulse or the flashlight ramp still needs frames. */
    fun isAnimating(): Boolean = animating

    /** Drops all motion so the next [step] snaps instead of continuing a fill. */
    fun reset() {
        motion = DotMoonMotion()
        chargeStartedAt = 0L
        wasCharging = false
        flashlightStartedAt = 0L
        wasFlashlightVisible = false
        animating = false
    }

    /**
     * Draws the element for [visual] at [width] × [height] pixels, translated by [dx],[dy] (split/lock
     * placement). [tint] replaces [DuoVisual.fgColor] for the track, labels, dots and Wi-Fi/event
     * glyphs; the level fill and the bolt keep [DuoVisual.tint]. [nowMs] drives the charge pulse and
     * the flashlight ramp.
     */
    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        visual: DuoVisual,
        tint: Int = visual.fgColor,
        part: DuoPart = DuoPart.ALL,
        nowMs: Long = SystemClock.uptimeMillis(),
        dx: Float = 0f,
        dy: Float = 0f,
    ) {
        if (width <= 0 || height <= 0) return
        fgColor = tint
        // Re-applying is intentional for direct-draw callers that skip step(); visualForDraw returns the
        // same instance on the normal ALL path, so an ordinary frame allocates nothing.
        val v = visualForDraw(visual, part)
        val translated = dx != 0f || dy != 0f
        if (translated) {
            canvas.save()
            canvas.translate(dx, dy)
        }
        try {
            drawElement(canvas, width, height, v, nowMs)
        } finally {
            if (translated) canvas.restore()
        }
    }

    /** The artboard scale this painter uses for a [width] × [height] box; pins the host's mapping. */
    internal fun scaleForTest(width: Int, height: Int): Float = ringScale(width, height, contain)

    private fun drawElement(canvas: Canvas, width: Int, height: Int, visual: DuoVisual, nowMs: Long) {
        // The status-bar host keeps the historical width-only mapping: its height comes from
        // RingGeometry.elementHeightPx, which truncates (89 -> 100), so a Fit.CONTAIN scale would
        // shrink the element by up to ~1% from the pixels the bar has always drawn (AGENTS rule 6).
        // The app previews opt into `contain` so the 120:136 artboard fits their square/wide boxes
        // instead of drawing past the bottom edge and being clipped (F2).
        val scale = ringScale(width, height, contain)
        val drawW = RingGeometry.ARTBOARD_SIZE * scale
        val drawH = RingGeometry.ARTBOARD_HEIGHT * scale
        val side = if (contain) drawW else width.toFloat()
        val cx = if (contain) (width - drawW) / 2f + drawW / 2f else width / 2f
        val cy = if (contain) {
            (height - drawH) / 2f + RingGeometry.RING_CENTER_Y * scale
        } else {
            height * RingGeometry.RING_CENTER_Y / RingGeometry.ARTBOARD_HEIGHT
        }
        val drawRing = visual.ringOpacity > 0.5f
        val drawIndicators = visual.indicatorsOpacity > 0.5f
        // A live event owns the middle slot for its lifetime. The ring and the signal dots stay;
        // only the normal middle occupant gives way, matching the Rive middleFadeGroup. An event type
        // without Canvas artwork leaves the middle intact instead of showing an empty slot.
        val hasEventArt = visual.eventType == LiveEventType.ALARM.riveId ||
            visual.eventType == LiveEventType.FLASHLIGHT.riveId ||
            visual.eventType == LiveEventType.SCREENSHOT.riveId
        val drawEvent = drawIndicators && visual.eventVisible && hasEventArt
        val drawMiddle = drawIndicators && !drawEvent

        // The ring itself differs by design. Classic is two trimmed half-arcs (track then fill) from
        // `scene_old.rml:178-227`; dual is the battery line from `scene.rml:176-196`. Drawing the
        // dual line for classic (or dropping one side of its dots) invents a design that does not
        // exist. Download wash stays common and is painted after the ring either way.
        if (drawRing) {
            val lineRadius = RingGeometry.RING_RADIUS * scale
            arcBounds.set(cx - lineRadius, cy - lineRadius, cx + lineRadius, cy + lineRadius)
            if (classic) {
                // Track halves: left 0.6631, right 0.0990, each 0.2379 long with the percentage gap
                // open; the gap-close/length rules come from RingGeometry.leftArc/rightArc.
                ring.strokeWidth = RingGeometry.RING_STROKE * scale
                ring.color = withAlpha(fgColor, visual.trackOpacity)
                ring.shader = null
                // Keep withAlpha()'s track alpha; ring.alpha = 255 would make the track opaque.
                canvas.drawArc(
                    arcBounds,
                    TRIM_ORIGIN + 360f * RingGeometry.LEFT_START,
                    visual.leftArc * 360f,
                    false,
                    ring
                )
                canvas.drawArc(
                    arcBounds,
                    TRIM_ORIGIN + 360f * RingGeometry.RIGHT_START,
                    visual.rightArc * 360f,
                    false,
                    ring
                )
                // Fill halves, same starts, sized by the level trims, in the tint colour.
                ring.color = visual.tint
                val leftFill = visual.trimLeftEnd * 360f
                if (leftFill > MIN_SWEEP) {
                    canvas.drawArc(
                        arcBounds,
                        TRIM_ORIGIN + 360f * RingGeometry.LEFT_START,
                        leftFill,
                        false,
                        ring
                    )
                }
                val rightFill = visual.trimRightEnd * 360f
                if (rightFill > MIN_SWEEP) {
                    canvas.drawArc(
                        arcBounds,
                        TRIM_ORIGIN + 360f * RingGeometry.RIGHT_START,
                        rightFill,
                        false,
                        ring
                    )
                }
            } else {
                // Gray track first: full span BATTERY_LINE_START..BATTERY_LINE_END at trackOpacity.
                ring.strokeWidth = RingGeometry.BATTERY_LINE_STROKE * scale
                ring.color = withAlpha(fgColor, visual.trackOpacity)
                ring.shader = null
                // Keep withAlpha()'s track alpha; ring.alpha = 255 would make the track opaque.
                canvas.drawArc(
                    arcBounds,
                    TRIM_ORIGIN + 360f * RingGeometry.BATTERY_LINE_START,
                    RingGeometry.BATTERY_LINE_SWEEP_DEG,
                    false,
                    ring
                )
                // White level line on top, from the level-derived start to the fixed end.
                ring.strokeWidth = RingGeometry.BATTERY_LINE_STROKE * scale
                ring.color = visual.tint
                ring.shader = null
                ring.alpha = 255
                // The battery line's start follows the level (see RingGeometry.batteryLineStart): it
                // runs from a moving start to the fixed end BATTERY_LINE_END (0.6193), growing from
                // left to right. At 0 % the sweep is zero (empty); at 100 % it is the full 86.2 deg.
                canvas.drawArc(
                    arcBounds,
                    TRIM_ORIGIN + 360f * visual.batteryLineStart,
                    (RingGeometry.BATTERY_LINE_END - visual.batteryLineStart) * 360f,
                    false,
                    ring
                )
            }
            // Download wash, on top of the ring, from the same caps. Opacity 0 draws nothing, and the
            // gradient object is only built while the wash is really active.
            if (visual.downloadOpacity > 0.01f) {
                ring.strokeWidth = RingGeometry.RING_STROKE * scale
                val gradient = visual.downloadGradient
                ring.shader =
                    gradient?.let {
                        val points = it.points(
                            arcBounds.left,
                            arcBounds.top,
                            arcBounds.right,
                            arcBounds.bottom,
                        )
                        LinearGradient(
                            points[0],
                            points[1],
                            points[2],
                            points[3],
                            it.colors.toIntArray(),
                            null,
                            Shader.TileMode.CLAMP,
                        )
                    }
                if (gradient == null) {
                    ring.color = withAlpha(visual.downloadColor, visual.downloadOpacity)
                } else {
                    ring.alpha = (visual.downloadOpacity * 255f).toInt().coerceIn(0, 255)
                }
                val downloadLeft = visual.downloadLeftEnd * 360f
                if (downloadLeft > MIN_SWEEP) {
                    canvas.drawArc(
                        arcBounds,
                        TRIM_ORIGIN + 360f * visual.downloadLeftOffset,
                        downloadLeft,
                        false,
                        ring
                    )
                }
                val downloadRight = visual.downloadRightEnd * 360f
                if (downloadRight > MIN_SWEEP) {
                    canvas.drawArc(
                        arcBounds,
                        TRIM_ORIGIN + 360f * visual.downloadRightOffset,
                        downloadRight,
                        false,
                        ring
                    )
                }
                ring.shader = null
                ring.alpha = 255
            }
        }

        // FR-06: the DND crescent takes the middle slot (0, 17 design units below the ring centre).
        if (drawMiddle && visual.middleMode == DuoMapping.MIDDLE_DND) {
            drawMoon(
                canvas,
                cx,
                cy + (visual.middleY + DND_SLOT_Y * visual.middleScale) * scale,
                scale * visual.middleScale,
                1f
            )
        }

        // FR-06: the Wi-Fi glyph takes the middle slot while the radio is connected. Drawn from the
        // same seats and opacities the Rive path binds, so the fallback shows the same thing.
        if (drawMiddle && visual.middleMode == DuoMapping.MIDDLE_WIFI) {
            drawWifi(canvas, cx, cy, scale, visual)
        }

        // Signal dots belong to the ring, so a split layout keeps them. The two designs use
        // different tables: classic has ONE bottom arc of four dots (`scene_old.rml:801-821`);
        // dual has four on the right plus their mirror (`scene.rml:783-804,1015-1035`). Gray circles
        // come first, then the white crescents that fill them; a strong bar's circle opacity falls
        // as its moon grows. Both designs use the Rive-bound moon scale, which DuoBinder writes as
        // DotMoonMotion.DOT_SCALE for either scene.
        if (drawRing) {
            cells[0] = visual.cell1Opacity
            cells[1] = visual.cell2Opacity
            cells[2] = visual.cell3Opacity
            cells[3] = visual.cell4Opacity
            moons[0] = visual.moon1Opacity
            moons[1] = visual.moon2Opacity
            moons[2] = visual.moon3Opacity
            moons[3] = visual.moon4Opacity
            if (classic) {
                for (i in cells.indices) {
                    if (cells[i] <= 0f) continue
                    moonPaint.color = withAlpha(fgColor, cells[i])
                    canvas.drawCircle(
                        cx + RingGeometry.CLASSIC_CELL_DOT_POSITIONS[i][0] * scale,
                        cy + RingGeometry.CLASSIC_CELL_DOT_POSITIONS[i][1] * scale,
                        RingGeometry.CLASSIC_DOT_RADIUS * scale,
                        moonPaint
                    )
                }
                for (i in moons.indices) {
                    if (moons[i] <= 0f) continue
                    drawMoon(
                        canvas,
                        cx + RingGeometry.CLASSIC_CELL_DOT_POSITIONS[i][0] * scale,
                        cy + RingGeometry.CLASSIC_CELL_DOT_POSITIONS[i][1] * scale,
                        scale * DotMoonMotion.DOT_SCALE * moons[i],
                        moons[i]
                    )
                }
            } else {
                for (sideSign in SIDES) {
                    for (i in cells.indices) {
                        if (cells[i] <= 0f) continue
                        moonPaint.color = withAlpha(fgColor, cells[i])
                        canvas.drawCircle(
                            cx + sideSign * RingGeometry.CELL_DOT_POSITIONS[i][0] * scale,
                            cy + RingGeometry.CELL_DOT_POSITIONS[i][1] * scale,
                            RingGeometry.DOT_RADIUS * scale,
                            moonPaint
                        )
                    }
                }
                for (sideSign in SIDES) {
                    for (i in moons.indices) {
                        if (moons[i] <= 0f) continue
                        drawMoon(
                            canvas,
                            cx + sideSign * RingGeometry.CELL_DOT_POSITIONS[i][0] * scale,
                            cy + RingGeometry.CELL_DOT_POSITIONS[i][1] * scale,
                            scale * DotMoonMotion.DOT_SCALE * moons[i],
                            moons[i]
                        )
                    }
                }
            }
            if (visual.centerMoonOpacity > 0f) {
                val centerX =
                    if (classic) RingGeometry.CLASSIC_CENTER_MOON_X else DotMoonMotion.CENTER_X
                val centerY =
                    if (classic) RingGeometry.CLASSIC_CENTER_MOON_Y else DotMoonMotion.CENTER_Y
                drawMoon(
                    canvas,
                    cx + centerX * scale,
                    cy + centerY * scale,
                    scale * DotMoonMotion.DOT_SCALE * visual.centerMoonOpacity,
                    visual.centerMoonOpacity
                )
            }
        }

        // The Canvas event clone. One shape per event type for now; the icon is drawn in the same
        // seat as the Rive eventGroup, and the event type selects the artwork, not the motion.
        if (drawEvent) {
            drawEventIcon(canvas, cx, cy, scale, visual, nowMs)
        }

        // FR-06: with Wi-Fi off the slot shows the cellular generation. Same face and weight as the
        // Rive label; the ring's percentage is drawn below and does not overlap it.
        if (drawMiddle && visual.middleMode == DuoMapping.MIDDLE_NETWORK && visual.networkText.isNotEmpty()) {
            label.color = fgColor
            // Same 80-unit box as the Rive `network` Text: "5G" keeps its 30-unit size, while a
            // longer clock such as "12:34 PM" shrinks just enough to stay on one line inside the ring.
            val baseSize = NETWORK_FONT_SIZE * scale * visual.middleScale
            label.textSize = baseSize
            val textWidth = label.measureText(visual.networkText)
            val maxWidth = NETWORK_MAX_WIDTH * scale * visual.middleScale
            if (textWidth > maxWidth && textWidth > 0f) {
                label.textSize = (baseSize * maxWidth / textWidth).coerceAtLeast(1f)
            }
            canvas.drawText(
                visual.networkText,
                cx,
                cy + (visual.middleY + NETWORK_SLOT_Y * visual.middleScale) * scale -
                    (label.descent() + label.ascent()) / 2f,
                label
            )
        }

        if (!drawRing) return
        if (visual.boltOpacity > 0f) {
            drawBolt(canvas, cx, cy, side, visual, nowMs)
            return
        }
        val text = visual.percentText.trim()
        if (text.isEmpty() || visual.percentOpacity <= 0f) return
        label.color = fgColor
        label.textSize = visual.percentFontSize * scale
        // The Rive node is placed by its top; the canvas centres the glyphs, so add half the box.
        // Drawing it at the ring centre put it straight on top of the 4G/5G label.
        val percentCenter = visual.percentY + RingGeometry.PERCENT_BOX_HALF
        canvas.drawText(
            text,
            cx,
            cy + percentCenter * scale - (label.descent() + label.ascent()) / 2f,
            label
        )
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

    private fun drawBolt(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        size: Float,
        visual: DuoVisual,
        nowMs: Long,
    ) {
        val path = boltPath
        val elapsed = nowMs - chargeStartedAt
        val pulse = if (visual.charging &&
            elapsed in ChargeMotion.SETTLE_START_MS..ChargeMotion.SETTLE_END_MS
        ) {
            val t = (elapsed - ChargeMotion.SETTLE_START_MS) /
                (ChargeMotion.SETTLE_END_MS - ChargeMotion.SETTLE_START_MS).toFloat()
            1f + ChargeMotion.SETTLE_SCALE * kotlin.math.sin(t * Math.PI).toFloat()
        } else {
            1f
        }
        val scale = size * BOLT_SCALE * pulse
        val seatY = (-49.5f + visual.boltY) * (size / RingGeometry.ARTBOARD_SIZE)
        boltPaint.color = visual.tint
        canvas.save()
        canvas.translate(cx - scale / 2f, cy + seatY - scale / 2f)
        canvas.scale(scale, scale)
        canvas.drawPath(path, boltPaint)
        canvas.restore()
    }

    /**
     * The Wi-Fi glyph in the middle slot: the dot plus the two arcs, from the same seats and opacities
     * the Rive path binds (outer ellipse r 31.1, mid r 18.15, both ±43.1° about 12 o'clock, dot 3.2
     * above the Wi-Fi centre). The dot is drawn while the radio is connected; the arcs fade in with
     * the signal exactly as Rive's `wifiMidOpacity` / `wifiOuterOpacity` do.
     */
    private fun drawWifi(canvas: Canvas, cx: Float, cy: Float, k: Float, visual: DuoVisual) {
        val m = visual.middleScale
        val wx = cx + WIFI_CENTER_X * k
        val wy = cy + (visual.middleY + WIFI_SLOT_Y * m) * k
        if (visual.wifiLevel > 0) {
            wifiPaint.style = Paint.Style.FILL
            wifiPaint.color = withAlpha(fgColor, 1f)
            canvas.drawCircle(wx, wy - WIFI_DOT_LIFT * k * m, WIFI_DOT_RADIUS * k * m, wifiPaint)
        }
        wifiPaint.style = Paint.Style.STROKE
        wifiPaint.strokeWidth = WIFI_STROKE * k * m
        wifiPaint.strokeCap = Paint.Cap.ROUND
        drawWifiArc(canvas, wx, wy, WIFI_MID_RADIUS * m, k, visual.wifiMidOpacity)
        drawWifiArc(canvas, wx, wy, WIFI_OUTER_RADIUS * m, k, visual.wifiOuterOpacity)
    }

    /**
     * Draws the live-event artwork in the event slot. The Rive scene owns the motion (alarm bounce,
     * flashlight press); this fallback owns only the same final geometry, so an event never leaves
     * the middle slot blank when the native renderer is unavailable.
     */
    private fun drawEventIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        k: Float,
        visual: DuoVisual,
        nowMs: Long,
    ) {
        val color = withAlpha(fgColor, 1f)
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
            val progress = ((nowMs - flashlightStartedAt).toFloat() /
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
            val progress = ((nowMs - flashlightStartedAt).toFloat() /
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

    private fun drawWifiArc(canvas: Canvas, x: Float, y: Float, radius: Float, k: Float, opacity: Float) {
        if (opacity <= 0f) return
        arcBounds.set(x - radius * k, y - radius * k, x + radius * k, y + radius * k)
        wifiPaint.color = withAlpha(fgColor, opacity)
        canvas.drawArc(arcBounds, WIFI_ARC_START, WIFI_ARC_SWEEP, false, wifiPaint)
    }

    /** The Do Not Disturb crescent, scaled by [scale] around [x], [y]. */
    private fun drawMoon(canvas: Canvas, x: Float, y: Float, scale: Float, opacity: Float) {
        moonPaint.color = withAlpha(fgColor, opacity)
        canvas.save()
        canvas.translate(x, y)
        canvas.scale(scale, scale)
        canvas.drawPath(moonPath, moonPaint)
        canvas.restore()
    }

    private fun withAlpha(color: Int, factor: Float): Int {
        val alpha = ((color ushr 24) and 0xFF) * factor
        return ((alpha.toInt().coerceIn(0, 255)) shl 24) or (color and 0x00FFFFFF)
    }

    private companion object {
        const val TRIM_ORIGIN = 270f  // Rive fraction 0 == 12 o'clock == canvas 270 degrees
        const val MIN_SWEEP = 0.5f
        const val BOLT_SCALE = 0.55f
        const val FLASHLIGHT_RAMP_MS = 500L

        /** The two mirrored dot rows; a companion array keeps intArrayOf out of the draw path. */
        val SIDES = intArrayOf(1, -1)

        val boltPath = Path().apply {
            moveTo(0.58f, 0.02f); lineTo(0.24f, 0.56f); lineTo(0.45f, 0.56f)
            lineTo(0.36f, 0.98f); lineTo(0.76f, 0.40f); lineTo(0.53f, 0.40f)
            close()
        }

        /** Middle slot, design units below the ring centre — the Wi-Fi centre the moon replaces. */
        const val DND_SLOT_Y = 17f

        /**
         * The Wi-Fi glyph, copied from `scene.rml` (`wifiLayer1`, `wifiLayer2`, `wifiDot`) so the
         * fallback and the live element occupy the same pixels. Trim 0.2394 of the circumference is
         * 86.2°, centred on 12 o'clock, which is canvas 226.9° clockwise.
         */
        const val WIFI_CENTER_X = -0.5f
        const val WIFI_SLOT_Y = 17f
        const val WIFI_OUTER_RADIUS = 31.1f
        const val WIFI_MID_RADIUS = 18.15f
        const val WIFI_STROKE = 7.1f
        const val WIFI_ARC_START = 226.9f
        const val WIFI_ARC_SWEEP = 86.2f
        const val WIFI_DOT_RADIUS = 5.5f
        const val WIFI_DOT_LIFT = 3.2f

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

        /** The cellular/clock label's centre, matching the Rive text node (group-relative y 1). */
        const val NETWORK_SLOT_Y = 1f
        const val NETWORK_FONT_SIZE = 30f
        /** The Rive `network` Text's width; a longer clock shrinks to this, "5G" does not. */
        const val NETWORK_MAX_WIDTH = 80f

        /**
         * The DND crescent, generated from the device's own `drawable/stat_sys_dnd` by
         * `tools/dnd-moon-to-rive.py --android`. Same geometry as the Rive path, so the fallback and
         * the real element cannot disagree (this project does not ship a second, hand-drawn moon).
         */
        val moonPath = Path().apply {
            moveTo(-1.839f, -16.341f)
            cubicTo(-1.539f, -16.791f, -1.509f, -17.361f, -1.809f, -17.841f)
            cubicTo(-2.109f, -18.291f, -2.649f, -18.531f, -3.189f, -18.441f)
            cubicTo(-11.859f, -16.881f, -18.459f, -9.291f, -18.459f, -0.141f)
            cubicTo(-18.459f, 10.119f, -10.119f, 18.459f, 0.141f, 18.459f)
            cubicTo(9.291f, 18.459f, 16.881f, 11.859f, 18.441f, 3.159f)
            cubicTo(18.531f, 2.649f, 18.291f, 2.079f, 17.841f, 1.809f)
            cubicTo(17.361f, 1.509f, 16.791f, 1.509f, 16.341f, 1.839f)
            cubicTo(14.211f, 3.369f, 11.601f, 4.239f, 8.751f, 4.239f)
            cubicTo(1.551f, 4.239f, -4.269f, -1.581f, -4.269f, -8.781f)
            cubicTo(-4.269f, -11.601f, -3.369f, -14.181f, -1.869f, -16.341f)
            cubicTo(-1.869f, -16.341f, -1.839f, -16.341f, -1.839f, -16.341f)
            close()
        }
    }
}

/**
 * The scale that lays the 120x136 artboard into a [width] × [height] box.
 *
 * `contain = false` is the status bar's historical width-only mapping and must not change: the bar
 * host's height is `RingGeometry.elementHeightPx`, which truncates, so Fit.CONTAIN would shrink its
 * ring by up to ~1% (e.g. 89 px -> scale 0.7353 instead of 0.7417). `contain = true` is the Rive
 * Fit.CONTAIN rule used by the app previews, which scale by the tighter axis and centre the art.
 */
internal fun ringScale(width: Int, height: Int, contain: Boolean): Float =
    if (contain) {
        minOf(width / RingGeometry.ARTBOARD_SIZE, height / RingGeometry.ARTBOARD_HEIGHT)
    } else {
        width / RingGeometry.ARTBOARD_SIZE
    }
