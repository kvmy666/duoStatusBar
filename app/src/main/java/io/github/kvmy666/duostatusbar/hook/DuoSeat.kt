package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.settings.DuoPrefs

/**
 * The optical scale for [designStyle]. The classic drawing is 112 px where the new one is 104 px, so
 * it is drawn at [DuoPrefs.OLD_OPTICAL_SCALE] to keep the same on-screen ring size. An unknown value
 * keeps the classic scale, matching [DuoPrefs.normalizeDesignStyle].
 */
internal fun opticalScaleFor(designStyle: String?): Float =
    if (DuoPrefs.normalizeDesignStyle(designStyle) == DuoPrefs.DESIGN_OLD) {
        DuoPrefs.OLD_OPTICAL_SCALE
    } else {
        1f
    }

/**
 * The pure seat/size maths design §4 and §11 fix for the Duo host, with the §12 clip consequence
 * documented but deliberately not applied here.
 *
 * **Size owner (§4, M15).** One side is computed from the home bar's captured slot base, the size
 * setting and the classic design's optical scale; every row reuses that same side. A row's own height
 * never shrinks the ring — §12 R-CLIP lets the host box overflow and the runtime clears the ancestor
 * clip flags. The only cap is the status-bar window height, passed explicitly as `barHeightCapPx`
 * (P2 inventory A1: 141 px on the owner's phone).
 *
 * **R-SEAT.** The host box is 140's strip slot: right edge at the row end plus `offsetX*density`,
 * vertically centred on the row ([hostBox]).
 *
 * **R-CENTRE.** `lockRing` does not move the host; the ring is drawn inside the host canvas at 140's
 * locked translation ([lockTranslation], design §11 R-CENTRE).
 *
 * **R-SPLIT.** `splitIndicators` shifts only the INDICATORS pass by `indicatorsOffsetX*density`; the
 * ring keeps its seat ([partShift]).
 *
 * All numbers are proven against the owner's report: base 86, size 135 %, OLD -> side 107, height 121
 * (`.pm/R36-P2-inventory.md` §C.1; `.pm/R36-P2-report.md` §4).
 */
internal object DuoSeat {

    /** A host box in the row's coordinate space. */
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        fun edges(): IntArray = intArrayOf(left, top, right, bottom)
    }

    /** The settings that move or size the host. Defaults are the product defaults. */
    data class Settings(
        val sizePercent: Int = 100,
        val designStyle: String = DuoPrefs.DESIGN_OLD,
        val offsetX: Int = 0,
        val splitIndicators: Boolean = false,
        val indicatorsOffsetX: Int = 0,
        val lockRing: Boolean = false,
        val burnInEnabled: Boolean = false
    ) {
        /** Burn-in shift with this snapshot's switch, the spec's intended default. */
        fun burnInShift(epochHour: Long): Float =
            DuoSeat.burnInShift(epochHour, burnInEnabled)
    }

    /**
     * The element's side in px: the slot base scaled by the setting and the design's optical scale,
     * capped only by the status-bar window height when one is given.
     *
     * Formula from the 140 size rule: `(base * pct / 100 * opticalScaleFor(style)).toInt()`,
     * floored at 1. `barHeightCapPx <= 0` means "no window cap" so a row's own height can never
     * shrink the ring (design §12 R-CLIP).
     */
    fun sidePx(
        slotBasePx: Int,
        sizePercent: Int,
        designStyle: String,
        barHeightCapPx: Int = 0
    ): Int {
        val scaled = (slotBasePx * sizePercent / 100f * opticalScaleFor(designStyle))
            .toInt().coerceAtLeast(1)
        return if (barHeightCapPx > 0) scaled.coerceAtMost(barHeightCapPx).coerceAtLeast(1) else scaled
    }

    /** The host height for a side: `RingGeometry.elementHeightPx` (the 120x136 artboard). */
    fun heightPx(sidePx: Int): Int = RingGeometry.elementHeightPx(sidePx)

    /**
     * The host top after the vertical-overflow guard (R36b-F1).
     *
     * The row is centred on the vendor's stock battery, not on the status-bar window, so a host taller
     * than its row overflows both ends. That is fine at the top, but on OOS the home window is only
     * 141 px high and the ring's bottom dots are cut by the window surface at large sizes (the p151
     * tree: host abs y 15..151). This clamps the top only when the host would cross the window
     * bottom, so the whole ring (the only ink that reaches the bottom) stays inside.
     *
     * The caller passes [centredTop] and the host [height] in the **host parent's** coordinates,
     * [parentYInRoot] as the host parent's y inside the topmost window root, and the [rootHeight] of
     * that root. Returning `maxTop = rootHeight - parentYInRoot - height` bottom-aligns the host; a
     * root height of 0 or a negative parent y means "unknown" and returns [centredTop] unchanged, as
     * does a host that already fits. The clamp is a no-op at default size and on full-screen roots.
     */
    fun clampTop(centredTop: Int, rootHeight: Int, parentYInRoot: Int, height: Int): Int {
        if (rootHeight <= 0 || parentYInRoot < 0) return centredTop
        val maxTop = rootHeight - parentYInRoot - height
        return if (centredTop > maxTop) maxTop else centredTop
    }

    /**
     * The host box at rest: right-anchored on the row by `offsetX*density`, vertically centred on the
     * row and overflowing the row when the element is taller (design §12 R-CLIP).
     */
    fun hostBox(
        rowWidth: Int,
        rowHeight: Int,
        slotBasePx: Int,
        settings: Settings,
        density: Float,
        rowTop: Int = 0
    ): Box {
        val side = sidePx(slotBasePx, settings.sizePercent, settings.designStyle)
        val height = heightPx(side)
        val end = rowWidth + (settings.offsetX * density).toInt()
        val top = rowTop + (rowHeight - height) / 2
        return Box(end - side, top, end, top + height)
    }

    /**
     * The locked drawing translation inside the host box. `hostLeft`/`hostTop` are the host's
     * coordinates in the bar; the result is relative to them, so adding it puts the ring on the bar
     * centre with 140's formula (design §11 R-CENTRE).
     */
    fun lockTranslation(
        barWidth: Int,
        barHeight: Int,
        hostLeft: Int,
        hostTop: Int,
        side: Int,
        settings: Settings,
        density: Float
    ): FloatArray {
        val height = heightPx(side)
        val ringFromTop = height - side / 2f
        val targetX = barWidth / 2f - side / 2f + settings.offsetX * density
        val targetY = barHeight / 2f - ringFromTop
        return floatArrayOf(targetX - hostLeft, targetY - hostTop)
    }

    /**
     * Horizontal shift of one drawing pass. The INDICATORS pass moves by `indicatorsOffsetX*density`;
     * the RING (and the combined ALL pass) keeps its seat (design §11 R-SPLIT).
     */
    fun partShift(part: DuoPart, settings: Settings, density: Float): Float = when (part) {
        DuoPart.INDICATORS -> settings.indicatorsOffsetX * density
        DuoPart.RING, DuoPart.ALL -> 0f
    }

    /**
     * Burn-in shift in px, straight from [burnInShiftPx] (`BurnIn.kt:16-17`): -1 on odd wall-clock
     * hours when enabled, 0 otherwise.
     *
     * The spec's default `settings.burnInEnabled` cannot live in this object scope (there is no
     * settings instance here), so callers pass the snapshot value; `Settings.burnInShift` is the
     * convenience that supplies the intended default.
     */
    fun burnInShift(epochHour: Long, enabled: Boolean = false): Float =
        burnInShiftPx(enabled, epochHour)
}
