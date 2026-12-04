package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.RectF
import io.github.kvmy666.duostatusbar.hook.IosCellMode
import io.github.kvmy666.duostatusbar.hook.IosCellRole
import io.github.kvmy666.duostatusbar.hook.IosDigits
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.IosGlyphRenderer
import io.github.kvmy666.duostatusbar.hook.IosIconKind
import io.github.kvmy666.duostatusbar.hook.IosVisual
import io.github.kvmy666.duostatusbar.hook.IosWifiSlot
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Per-piece advanced layout: a dp offset and a scale relative to the piece's own ink height.
 *
 * The offset is converted with the display density and rounded to whole px, so a slider step cannot
 * leave a fractional margin on the bar. [scale] multiplies only that piece's ink height (contract
 * `IosV3PieceConfig`); the gaps stay the measured [IosGeometry.Strip] values.
 */
internal data class IosV3PieceConfig(
    val dxDp: Float = 0f,
    val dyDp: Float = 0f,
    val scale: Float = 1f
)

/**
 * The block layout mode (`.pm/out-r29/contract.md` §Rendering).
 *
 * Simple mode scales the whole block with [blockScale]; advanced mode keeps [blockScale] out of the
 * maths and applies [pieces] per piece (an absent piece is identity). The wire format is the owner's
 * existing iOS sliders (`simple`/advanced), so no new setting is introduced.
 */
internal data class IosV3LayoutConfig(
    val simple: Boolean = true,
    val blockScale: Float = 1f,
    val pieces: Map<IosV3Piece, IosV3PieceConfig> = emptyMap()
)

/**
 * One composed piece. [drawRect] is the glyph artboard box in canvas pixels (the rectangle
 * [io.github.kvmy666.duostatusbar.hook.IosGlyphRenderer.draw] is translated to); [inkRect] is the tight
 * drawn-ink box used for placement and tests. Both share the block's one vertical centre line.
 */
internal data class IosV3PieceDraw(
    val piece: IosV3Piece,
    val kind: IosIconKind,
    val visual: IosVisual,
    val drawRect: RectF,
    val inkRect: RectF
)

/**
 * The measured block. [percentRect] is non-null only when the percentage is drawn outside the battery;
 * [percentText] is then the 0..100 text. Inside the battery both are null.
 */
internal data class IosV3Metrics(
    val pieces: List<IosV3PieceDraw>,
    val drawWidth: Int,
    val drawHeight: Int,
    val batteryBodyPx: Float,
    val percentRect: RectF?,
    val percentText: String?
)

/**
 * Pure geometry for the v3 iOS block: CELL, then WIFI or a data label, then BATTERY.
 *
 * The order and ratios are the contract's (`.pm/out-r29/contract.md` §Rendering): battery ink = the
 * supplied `inkPx`, cell = `1.033 x`, the Wi-Fi glyph = `0.944 x`; a data-type label keeps the
 * historical V2 measurement instead ([IosGeometry.DataLabel.CAP_HEIGHT] / [IosGeometry.Battery.BODY_H]
 * = `0.714 x`, the `IosSlotLayout.kt:451-455` label ink) so it is not 32 % larger than V2. Every ink
 * shares one centre line. The gaps are the measured [IosGeometry.Strip] ink gaps scaled by
 * `batteryBodyPx / Battery.BODY_H`, so a comfortable 63 px row / 44.4 px ink at 1272 keeps the
 * historical reference proportion (`IosSlotLayout.kt:60-71`, a historical measurement).
 *
 * Each [IosV3PieceDraw.drawRect] is the real artboard
 * ([IosGlyphRenderer.artboardWidth/Height]) fitted so its `IosGeometry.inkBox` lands on the computed
 * ink rectangle. A Wi-Fi slot is used only when [IosV3BlockState.usesWifi]; otherwise a label is used
 * only when it is a glyph the artboard can draw ([IosGeometry.DataLabel.supports]); otherwise the
 * middle piece is omitted with no hole.
 *
 * Percentage outside reserves a digit box left of the battery: cap `0.5 H`, gap `0.25 H`, text
 * [IosDigits] (contract §Rendering). Inside, nothing is reserved and the renderer knocks the digits out.
 *
 * The canvas origin comes from the **nominal** (offset-free) block, so an advanced dx/dy moves only
 * that piece; every other piece keeps its pixel. A left-to-right pass clamps any overlap back to a 1 px
 * gap (pure, no logging). UNVERIFIED: iPhone pixel parity of the composed block (no v3 device capture).
 */
internal object IosBlockGeometry {

    private data class Item(
        val piece: IosV3Piece,
        val kind: IosIconKind,
        val visual: IosVisual,
        val inkHeight: Float,
        val inkWidth: Float,
        val inkBox: IosGeometry.InkBox,
        val fit: Float,
        val artboardWidth: Float,
        val artboardHeight: Float,
        val nominalLeft: Float
    )

    fun measure(
        state: IosV3BlockState,
        inkPx: Float,
        density: Float,
        config: IosV3LayoutConfig,
        percentInside: Boolean = false
    ): IosV3Metrics {
        val ink = inkPx.coerceAtLeast(0f)
        val densityPx = density.takeIf { it.isFinite() && it > 0f } ?: 1f

        fun scaleOf(piece: IosV3Piece): Float =
            if (config.simple) {
                config.blockScale.takeIf { it.isFinite() } ?: 1f
            } else {
                config.pieces[piece]?.scale?.takeIf { it.isFinite() } ?: 1f
            }

        fun inkHeight(piece: IosV3Piece): Float = ink * ratio(piece) * scaleOf(piece)

        fun offsetOf(piece: IosV3Piece): Pair<Float, Float> {
            if (config.simple) return 0f to 0f
            val p = config.pieces[piece] ?: return 0f to 0f
            val dx = if (p.dxDp.isFinite()) p.dxDp * densityPx else 0f
            val dy = if (p.dyDp.isFinite()) p.dyDp * densityPx else 0f
            return dx.roundToInt().toFloat() to dy.roundToInt().toFloat()
        }

        val sim1 = state.sims.getOrNull(0)
        val sim2 = state.sims.getOrNull(1)
        val dual = sim2 != null
        val cellVisual = IosVisual(
            tint = state.tint,
            cellMode = if (dual) IosCellMode.DUAL else IosCellMode.SINGLE,
            cellRole = if (dual) IosCellRole.BOTH else IosCellRole.DATA,
            cellBars = (sim1?.level ?: 0).toFloat(),
            cellDots = (sim2?.level ?: 0).toFloat()
        )
        val batteryVisual = IosVisual(
            tint = state.tint,
            batteryLevel = (state.battery.level.coerceIn(0, 100)) / 100f,
            percentInside = percentInside
        )

        val middle: IosVisual? = when {
            state.usesWifi -> IosVisual(
                tint = state.tint,
                wifiLevel = state.wifi.level.toFloat(),
                wifiSlot = IosWifiSlot.Wifi
            )
            state.dataLabel != null && IosGeometry.DataLabel.supports(state.dataLabel) -> IosVisual(
                tint = state.tint,
                wifiSlot = IosWifiSlot.DataType(state.dataLabel)
            )
            else -> null
        }
        val middleIsLabel = middle?.wifiSlot is IosWifiSlot.DataType
        // Historical V2 data-label measurement: the label cap is CAP_HEIGHT / Battery.BODY_H of the
        // base ink, not the Wi-Fi glyph's 0.944 (IosSlotLayout.kt:451-455). Wi-Fi keeps its own ratio.
        val middleInkH = if (middleIsLabel) {
            ink * dataLabelRatio() * scaleOf(IosV3Piece.WIFI)
        } else {
            inkHeight(IosV3Piece.WIFI)
        }

        val batteryBodyPx = inkHeight(IosV3Piece.BATTERY)
        val gapUnit = if (IosGeometry.Battery.BODY_H > 0f) {
            batteryBodyPx / IosGeometry.Battery.BODY_H
        } else {
            0f
        }

        val items = ArrayList<Item>(3)
        val cellInkH = inkHeight(IosV3Piece.CELL)
        val cellItem = item(IosV3Piece.CELL, IosIconKind.CELL, cellVisual, cellInkH, 0f)
        items += cellItem

        var cursor = cellItem.inkWidth
        if (middle != null) {
            cursor += contentGap(middleIsLabel) * gapUnit
            val wifiItem = item(IosV3Piece.WIFI, IosIconKind.WIFI, middle, middleInkH, cursor)
            items += wifiItem
            cursor += wifiItem.inkWidth
        }
        cursor += when {
            middle == null -> IosGeometry.Strip.CELL_WIFI_GAP * gapUnit
            middleIsLabel -> IosGeometry.Strip.LABEL_BATTERY_GAP * gapUnit
            else -> IosGeometry.Strip.WIFI_BATTERY_GAP * gapUnit
        }

        val batteryInkH = inkHeight(IosV3Piece.BATTERY)
        val percentText = if (percentInside) null else state.battery.level.coerceIn(0, 100).toString()
        val percentCap = 0.5f * batteryBodyPx
        val percentGap = 0.25f * batteryBodyPx
        val percentWidth = if (percentText != null) digitWidth(percentText, percentCap) else 0f
        if (percentText != null) cursor += percentWidth + percentGap
        val batteryItem = item(IosV3Piece.BATTERY, IosIconKind.BATTERY, batteryVisual, batteryInkH, cursor)
        items += batteryItem

        // Nominal frame: every rect at its un-offset position on one centre line (y = 0). Its bounds set
        // the canvas origin once, so a later per-piece dx/dy cannot move the other pieces.
        val nominal = items.map { buildDraw(it, it.nominalLeft, 0f) }
        val nominalPercent = if (percentText != null) {
            val battery = nominal.last()
            RectF(
                battery.inkRect.left - percentGap - percentWidth,
                -percentCap / 2f,
                battery.inkRect.left - percentGap,
                percentCap / 2f
            )
        } else {
            null
        }
        val nominalBounds = unionBounds(nominal, nominalPercent)
        val shiftX = if (nominalBounds.left.isFinite()) -nominalBounds.left else 0f
        val shiftY = if (nominalBounds.top.isFinite()) -nominalBounds.top else 0f

        val centred = ArrayList<IosV3PieceDraw>(items.size)
        var previousRight = Float.NEGATIVE_INFINITY
        for (item in items) {
            val (dx, dy) = offsetOf(item.piece)
            val reserve = if (item.piece == IosV3Piece.BATTERY && percentText != null) {
                percentWidth + percentGap
            } else {
                0f
            }
            val minLeft = if (previousRight == Float.NEGATIVE_INFINITY) {
                Float.NEGATIVE_INFINITY
            } else {
                previousRight + 1f + reserve
            }
            val left = max(item.nominalLeft + shiftX + dx, minLeft)
            val draw = buildDraw(item, left, shiftY + dy)
            centred += draw
            previousRight = draw.inkRect.right
        }

        val battery = centred.last()
        val percentRect = if (percentText != null) {
            val percentTop = battery.inkRect.centerY() - percentCap / 2f
            RectF(
                battery.inkRect.left - percentGap - percentWidth,
                percentTop,
                battery.inkRect.left - percentGap,
                percentTop + percentCap
            )
        } else {
            null
        }

        // An advanced negative dx/dy can push a piece past the nominal origin, so the final frame is
        // translated by one positive shift that contains every draw/ink/percent rect (design §8).
        val allRects = ArrayList<RectF>(centred.size * 2 + 1)
        for (draw in centred) {
            allRects += draw.drawRect
            allRects += draw.inkRect
        }
        percentRect?.let { allRects += it }
        var minLeft = Float.POSITIVE_INFINITY
        var minTop = Float.POSITIVE_INFINITY
        for (rect in allRects) {
            minLeft = min(minLeft, rect.left)
            minTop = min(minTop, rect.top)
        }
        val clampX = if (minLeft < 0f) -minLeft else 0f
        val clampY = if (minTop < 0f) -minTop else 0f
        if (clampX > 0f || clampY > 0f) {
            for (rect in allRects) rect.offset(clampX, clampY)
        }

        var maxRight = 0f
        var maxBottom = 0f
        for (rect in allRects) {
            maxRight = max(maxRight, rect.right)
            maxBottom = max(maxBottom, rect.bottom)
        }
        val width = ceil(maxRight).toInt().coerceAtLeast(0)
        val height = ceil(maxBottom).toInt().coerceAtLeast(0)
        return IosV3Metrics(centred, width, height, batteryBodyPx, percentRect, percentText)
    }

    private fun item(
        piece: IosV3Piece,
        kind: IosIconKind,
        visual: IosVisual,
        inkHeight: Float,
        nominalLeft: Float
    ): Item {
        val inkBox = IosGeometry.inkBox(kind, visual)
        val fit = fitScale(inkHeight, inkBox.height)
        return Item(
            piece = piece,
            kind = kind,
            visual = visual,
            inkHeight = inkHeight,
            inkWidth = inkBox.width * fit,
            inkBox = inkBox,
            fit = fit,
            artboardWidth = IosGlyphRenderer.artboardWidth(kind, visual),
            artboardHeight = IosGlyphRenderer.artboardHeight(kind, visual),
            nominalLeft = nominalLeft
        )
    }

    /** One piece at [left] with its ink centre line at [centreY]. */
    private fun buildDraw(item: Item, left: Float, centreY: Float): IosV3PieceDraw {
        val inkRect = RectF(
            left,
            centreY - item.inkHeight / 2f,
            left + item.inkWidth,
            centreY + item.inkHeight / 2f
        )
        val drawLeft = inkRect.left - item.inkBox.left * item.fit
        val drawTop = inkRect.top - item.inkBox.top * item.fit
        val drawRect = RectF(
            drawLeft,
            drawTop,
            drawLeft + item.artboardWidth * item.fit,
            drawTop + item.artboardHeight * item.fit
        )
        return IosV3PieceDraw(item.piece, item.kind, item.visual, drawRect, inkRect)
    }

    private fun unionBounds(pieces: List<IosV3PieceDraw>, percentRect: RectF?): RectF {
        val bounds = RectF(
            Float.POSITIVE_INFINITY,
            Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY,
            Float.NEGATIVE_INFINITY
        )
        for (draw in pieces) {
            bounds.union(draw.drawRect)
            bounds.union(draw.inkRect)
        }
        percentRect?.let { bounds.union(it) }
        return bounds
    }

    /** Contract ink ratios relative to the battery body height. */
    private fun ratio(piece: IosV3Piece): Float = when (piece) {
        IosV3Piece.CELL -> 1.033f
        IosV3Piece.WIFI -> 0.944f
        IosV3Piece.BATTERY -> 1f
    }

    /**
     * Historical V2 data-label ink height as a fraction of the base ink: the label cap over the battery
     * body (`IosSlotLayout.kt:451-455`, 71.4 / 100 = 0.714). Uses only the existing geometry constants.
     */
    private fun dataLabelRatio(): Float =
        if (IosGeometry.Battery.BODY_H > 0f) {
            IosGeometry.DataLabel.CAP_HEIGHT / IosGeometry.Battery.BODY_H
        } else {
            0f
        }

    private fun contentGap(label: Boolean): Float =
        if (label) IosGeometry.Strip.CELL_LABEL_GAP else IosGeometry.Strip.CELL_WIFI_GAP

    private fun fitScale(inkHeight: Float, inkBoxHeight: Float): Float =
        if (inkHeight > 0f && inkBoxHeight > 0f) inkHeight / inkBoxHeight else 0f

    private fun digitWidth(text: String, capPx: Float): Float {
        if (text.isEmpty() || capPx <= 0f) return 0f
        val scale = capPx / IosDigits.CAP_HEIGHT
        return IosDigits.textInkWidth(text) * scale
    }
}
