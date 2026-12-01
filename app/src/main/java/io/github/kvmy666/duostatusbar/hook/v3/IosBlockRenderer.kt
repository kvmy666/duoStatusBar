package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.BatteryManager
import io.github.kvmy666.duostatusbar.hook.IosDigits
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.IosGlyphRenderer
import io.github.kvmy666.duostatusbar.hook.IosMapping
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Draws one [IosV3Metrics] block with the existing [IosGlyphRenderer] (design §10: Canvas, one row per
 * surface, no Rive). Each glyph is translated to its [IosV3PieceDraw.drawRect] and fitted by the shared
 * renderer, so the composed block cannot drift from the single-glyph canvas/drawable path (C9/M13).
 *
 * The battery visual is [IosMapping.battery] on every draw: charging green, power-save yellow, low red
 * and the bolt are the measured states, not a second colour table. Cell and Wi-Fi keep [state]`tint`.
 *
 * A SIM that is [IosV3Service.NO_SERVICE] gets a bold two-stroke X inside the cell ink: SIM 1 on the
 * bar row, SIM 2 on the dot row, a single SIM on the whole cell. In-service and unknown rows never get
 * one. Outside the battery, the percentage is drawn from the traced [IosDigits] paths, left-aligned in
 * the reserved box; inside, [IosGlyphRenderer] owns the knockout.
 *
 * No frame loop, no font, no bitmap: one pass per explicit draw call. UNVERIFIED: iPhone pixel parity of
 * the composed block (no v3 device capture yet).
 */
internal object IosBlockRenderer {

    fun draw(
        canvas: Canvas,
        state: IosV3BlockState,
        metrics: IosV3Metrics,
        lowThreshold: Int,
        percentInside: Boolean,
        alpha: Float = 1f
    ) {
        val drawAlpha = alpha.coerceIn(0f, 1f)
        if (drawAlpha <= 0f) return

        for (piece in metrics.pieces) {
            val visual = if (piece.piece == IosV3Piece.BATTERY) {
                batteryVisual(state, lowThreshold, percentInside)
            } else {
                piece.visual.copy(tint = state.tint)
            }
            val width = piece.drawRect.width().roundToInt()
            val height = piece.drawRect.height().roundToInt()
            if (width <= 0 || height <= 0) continue
            val saved = canvas.save()
            try {
                canvas.translate(piece.drawRect.left, piece.drawRect.top)
                IosGlyphRenderer.draw(canvas, piece.kind, visual, width, height, drawAlpha)
            } finally {
                canvas.restoreToCount(saved)
            }
        }

        if (!percentInside) drawPercent(canvas, metrics, state.tint, drawAlpha)
        drawNoServiceMarks(canvas, state, metrics, drawAlpha)
    }

    /**
     * The battery visual, with the design §1 rule that a full battery never draws a bolt.
     *
     * The effective plugged value suppresses the charging states at 100 % (a full/plugged bundle would
     * otherwise reach [IosMapping.batteryState] as `CHARGING`). `NOT_CHARGING` is deliberately kept:
     * it is the measured grey + bolt state below 100 %, and [IosMapping.batteryState] needs it.
     */
    fun batteryVisual(
        state: IosV3BlockState,
        lowThreshold: Int,
        percentInside: Boolean
    ) = IosMapping.battery(
        level = state.battery.level,
        lowThreshold = lowThreshold,
        saver = state.battery.powerSave,
        plugged = effectivePlugged(state),
        status = state.battery.status,
        tint = state.tint,
        percentInside = percentInside
    )

    private fun effectivePlugged(state: IosV3BlockState): Boolean {
        val battery = state.battery
        return battery.plugged &&
            battery.level < 100 &&
            battery.status != BatteryManager.BATTERY_STATUS_FULL
    }

    private fun drawPercent(canvas: Canvas, metrics: IosV3Metrics, tint: Int, alpha: Float) {
        val rect = metrics.percentRect ?: return
        val text = metrics.percentText ?: return
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val scale = rect.height() / IosDigits.CAP_HEIGHT
        if (scale <= 0f) return
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = tint
            this.alpha = (Color.alpha(tint) * alpha).roundToInt().coerceIn(0, 255)
        }
        val saved = canvas.save()
        try {
            canvas.translate(rect.left, rect.top)
            canvas.scale(scale, scale)
            var pen = 0f
            for (ch in text) {
                val glyph = IosDigits.glyph(ch)
                canvas.drawPath(IosDigits.buildPath(glyph, pen, 0f), fill)
                pen += glyph.advance
            }
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    private fun drawNoServiceMarks(
        canvas: Canvas,
        state: IosV3BlockState,
        metrics: IosV3Metrics,
        alpha: Float
    ) {
        val cell = metrics.pieces.firstOrNull { it.piece == IosV3Piece.CELL } ?: return
        val inkRect = cell.inkRect
        if (inkRect.width() <= 0f || inkRect.height() <= 0f) return
        val dual = state.sims.size >= 2
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = state.tint
            this.alpha = (Color.alpha(state.tint) * alpha).roundToInt().coerceIn(0, 255)
        }
        for ((index, sim) in state.sims.withIndex()) {
            if (sim.service != IosV3Service.NO_SERVICE) continue
            if (index > 1) continue
            val row = if (!dual) {
                inkRect
            } else {
                val unit = inkRect.height() / IosGeometry.Cell.DUAL_BLOCK_H
                if (index == 0) {
                    RectF(
                        inkRect.left,
                        inkRect.top,
                        inkRect.right,
                        inkRect.top + IosGeometry.Cell.DUAL_ROW_H * unit
                    )
                } else {
                    val dotTop = inkRect.top +
                        (IosGeometry.Cell.DOT_TOP - IosGeometry.Cell.TOP) * unit
                    RectF(inkRect.left, dotTop, inkRect.right, inkRect.bottom)
                }
            }
            drawX(canvas, row, paint)
        }
    }

    private fun drawX(canvas: Canvas, row: RectF, paint: Paint) {
        val size = 0.55f * row.height()
        if (size <= 0f) return
        paint.strokeWidth = max(1.5f, 0.16f * size)
        val cx = row.centerX()
        val cy = row.centerY()
        val half = size / 2f
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, paint)
        canvas.drawLine(cx - half, cy + half, cx + half, cy - half, paint)
    }
}
