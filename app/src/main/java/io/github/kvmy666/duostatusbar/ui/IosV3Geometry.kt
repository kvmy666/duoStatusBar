package io.github.kvmy666.duostatusbar.ui

/**
 * Pure, Android-free geometry model for the per-surface iOS live preview (R29 lane 2).
 *
 * It turns the module's stored diagnostic dump into SLOT geometry, models the advanced-mode gap in
 * dp, and maps preview coordinates to/from screen dp. No Compose, no Android imports: wave 2 builds
 * the preview UI on top of these values.
 */

/** The four status-bar surfaces the live preview can show. */
enum class IosV3PreviewSurface(val key: String) {
    HOME("home"),
    KEYGUARD("keyguard"),
    SHADE("shade"),
    QS("qs");

    companion object {
        /**
         * The surfaces the editor shows as tabs, in order. [SHADE] is deliberately absent: it stays in
         * the enum only so dumps and saved slot keys still parse.
         */
        val uiSurfaces: List<IosV3PreviewSurface> = listOf(HOME, KEYGUARD, QS)

        /** Lowercase key match; the retired "shade" key resolves to [QS]; unknown falls back to [HOME]. */
        fun fromKey(raw: String?): IosV3PreviewSurface {
            val key = raw?.lowercase() ?: return HOME
            if (key == SHADE.key) return QS
            return entries.firstOrNull { it.key == key } ?: HOME
        }
    }
}

/** The three occupants of the iOS strip, left to right: cell, wifi, battery. */
enum class IosV3PreviewPiece { CELL, WIFI, BATTERY }

/** One piece's placement in the preview: a horizontal offset and a scale, both user controls. */
data class IosV3PiecePlacement(
    val piece: IosV3PreviewPiece,
    val xDp: Int = 0,
    val yDp: Int = 0,
    val scalePercent: Int = 100
)

/**
 * A measured slot. The outer slot is `ink + gap` wide; the leaf is the drawn glyph box, so the
 * module's own equal gap is `outer - leaf`.
 */
data class IosV3SlotGeometry(val outerWidthPx: Int, val leafWidthPx: Int) {
    val gapPx: Int get() = (outerWidthPx - leafWidthPx).coerceAtLeast(0)
}

/** Where a gap number came from. [NONE] renders the "measured on device" placeholder. */
enum class IosV3GapSource { MODULE, NONE }

/** One gap between two neighbouring pieces, in dp. [gapDp] is null when no module geometry exists. */
data class IosV3Gap(
    val left: IosV3PreviewPiece,
    val right: IosV3PreviewPiece,
    val gapDp: Float?,
    val source: IosV3GapSource
)

private val SLOT_TOKEN =
    Regex("""(cell|wifi|battery)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)
private val OUTER_SIZE = Regex("""outer\s*=\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
private val LEAF_SIZE = Regex("""leaf\s*=\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)

/**
 * Parses the module's `slots ...` diagnostic line for [surface] into piece -> slot geometry.
 *
 * The dump (see `app/src/test/resources/replay/oxygenos-217-ios-full.txt:4393`) looks like:
 * `slots home: battery(outer=89x63 leaf=72x35) wifi(outer=63x63 leaf=46x35) ...`.
 * Each surface line is selected by a case-insensitive substring ("home", "keyguard", "shade",
 * "qs"); the first token of each kind wins and later duplicates are ignored. Malformed tokens are
 * skipped and never throw; a missing line returns an empty map.
 */
fun parseIosSlotGeometry(
    dump: String,
    surface: IosV3PreviewSurface
): Map<IosV3PreviewPiece, IosV3SlotGeometry> {
    val result = LinkedHashMap<IosV3PreviewPiece, IosV3SlotGeometry>()
    for (line in dump.lineSequence()) {
        if (!line.contains("slots ", ignoreCase = true)) continue
        if (!matchesSurface(line.lowercase(), surface)) continue
        for (match in SLOT_TOKEN.findAll(line)) {
            val piece = when (match.groupValues[1].lowercase()) {
                "cell" -> IosV3PreviewPiece.CELL
                "wifi" -> IosV3PreviewPiece.WIFI
                "battery" -> IosV3PreviewPiece.BATTERY
                else -> null
            } ?: continue
            val inner = match.groupValues[2]
            val outer = OUTER_SIZE.find(inner) ?: continue
            val leaf = LEAF_SIZE.find(inner) ?: continue
            if (piece in result) continue
            result[piece] = IosV3SlotGeometry(
                outerWidthPx = outer.groupValues[1].toInt(),
                leafWidthPx = leaf.groupValues[1].toInt()
            )
        }
        break
    }
    return result
}

private fun matchesSurface(lowerLine: String, surface: IosV3PreviewSurface): Boolean =
    when (surface) {
        IosV3PreviewSurface.HOME -> lowerLine.contains("home")
        IosV3PreviewSurface.KEYGUARD -> lowerLine.contains("keyguard")
        IosV3PreviewSurface.SHADE -> lowerLine.contains("shade")
        IosV3PreviewSurface.QS -> lowerLine.contains("qs")
    }

/**
 * The two strip gaps, always in the order CELL->WIFI then WIFI->BATTERY.
 *
 * A gap is [IosV3GapSource.MODULE] only when both pieces have measured geometry; otherwise it is
 * [IosV3GapSource.NONE] and carries a null [IosV3Gap.gapDp] so the UI can render "measured on
 * device". Missing placements are treated the same way.
 */
fun iosV3Gaps(
    placements: List<IosV3PiecePlacement>,
    geometry: Map<IosV3PreviewPiece, IosV3SlotGeometry>,
    density: Float
): List<IosV3Gap> {
    val byPiece = LinkedHashMap<IosV3PreviewPiece, IosV3PiecePlacement>()
    for (placement in placements) byPiece.putIfAbsent(placement.piece, placement)

    return listOf(
        IosV3PreviewPiece.CELL to IosV3PreviewPiece.WIFI,
        IosV3PreviewPiece.WIFI to IosV3PreviewPiece.BATTERY
    ).map { (leftPiece, rightPiece) ->
        val left = byPiece[leftPiece]
        val right = byPiece[rightPiece]
        val gapDp = if (left == null || right == null) {
            null
        } else {
            iosV3GapDp(
                left = left,
                right = right,
                leftGeometry = geometry[leftPiece],
                rightGeometry = geometry[rightPiece],
                density = density
            )
        }
        IosV3Gap(
            left = leftPiece,
            right = rightPiece,
            gapDp = gapDp,
            source = if (gapDp == null) IosV3GapSource.NONE else IosV3GapSource.MODULE
        )
    }
}

/**
 * The advanced-mode gap between two neighbouring pieces, in dp; null when either slot geometry is
 * missing or the density is not positive.
 *
 * The module reports a slot as `outer = ink + gap` and a drawn `leaf`. The resting gap is the mean
 * of the two slots' own gaps:
 *
 *     basePx = (leftGeometry.gapPx + rightGeometry.gapPx) / 2
 *
 * Each piece's scale grows its drawn width symmetrically about its centre, so the extent that eats
 * into the gap on each side is `leaf * (scalePercent - 100) / 200`. Horizontal offsets move the
 * pieces before the gap is measured, and Y offsets do not affect horizontal gaps. Positive X is
 * physically right, so moving the right piece +X grows the gap by +X, while moving the left piece
 * +X shrinks it by the same amount; the gap is the directional `right.leftEdge - left.rightEdge`:
 *
 *     gapPx = basePx + (right.xDp - left.xDp) * density - leftExtent - rightExtent
 *     result = gapPx / density
 */
fun iosV3GapDp(
    left: IosV3PiecePlacement,
    right: IosV3PiecePlacement,
    leftGeometry: IosV3SlotGeometry?,
    rightGeometry: IosV3SlotGeometry?,
    density: Float
): Float? {
    if (leftGeometry == null || rightGeometry == null || density <= 0f) return null
    val basePx = (leftGeometry.gapPx + rightGeometry.gapPx) / 2f
    val leftExtent = leftGeometry.leafWidthPx * (left.scalePercent - 100) / 200f
    val rightExtent = rightGeometry.leafWidthPx * (right.scalePercent - 100) / 200f
    val gapPx = basePx + (right.xDp - left.xDp) * density - leftExtent - rightExtent
    return gapPx / density
}

/**
 * Maps screen dp into preview dp and a drag delta in device px into screen dp.
 *
 * `scale = previewWidthDp / screenWidthDp` (0 when either side is non-positive, so callers never
 * divide by zero). [dragPxToDp] undoes both the density and the preview scale.
 */
data class IosV3PreviewTransform(val previewWidthDp: Float, val screenWidthDp: Float) {
    val scale: Float
        get() = if (previewWidthDp > 0f && screenWidthDp > 0f) previewWidthDp / screenWidthDp else 0f

    fun dpToPreview(valueDp: Float): Float = valueDp * scale

    fun dragPxToDp(deltaPx: Float, density: Float): Float {
        val previewScale = scale
        return if (previewScale > 0f && density > 0f) deltaPx / (density * previewScale) else 0f
    }
}

/** Inclusive clamp of a dp offset; an inverted range is normalised so it never throws. */
fun clampIosV3Offset(valueDp: Int, minDp: Int, maxDp: Int): Int {
    val lo = minOf(minDp, maxDp)
    val hi = maxOf(minDp, maxDp)
    return valueDp.coerceIn(lo, hi)
}

/** Inclusive clamp of a scale percent; an inverted range is normalised so it never throws. */
fun clampIosV3Scale(valuePercent: Int, min: Int, max: Int): Int {
    val lo = minOf(min, max)
    val hi = maxOf(min, max)
    return valuePercent.coerceIn(lo, hi)
}
