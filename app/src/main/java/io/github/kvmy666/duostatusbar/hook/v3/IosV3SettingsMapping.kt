package io.github.kvmy666.duostatusbar.hook.v3

import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.settings.DuoPrefs

/**
 * Pure mapping from the settings the module reads to the v3 engine's placement model.
 *
 * The provider values are already clamped by [DuoPrefs], but a mapping is a public seam for tests and
 * for any future carrier, so it clamps again to the same ranges and falls back to the identity
 * (0 dp / 100 %) on a value it cannot use. No new range is invented here.
 *
 * One owner per property: the shade surface follows Quick Settings. The stored `ios_v3_shade_*` keys
 * stay readable for back-compat, but only the QS values drive drawing, so moving the QS controls moves
 * the icons in both the shade and QS slots. Home and keyguard stay independent.
 */

/** Per-surface X/Y in dp, measured from the recommended seat. */
internal fun ModuleSettings.iosV3Placement(surface: IosV3Surface): IosV3Placement =
    when (surface) {
        IosV3Surface.HOME -> placement(iosV3HomeX, iosV3HomeY)
        IosV3Surface.KEYGUARD -> placement(iosV3KeyguardX, iosV3KeyguardY)
        // R35 item 2: the shade surface has no placement of its own; QS is the owner.
        IosV3Surface.SHADE -> placement(iosV3QsX, iosV3QsY)
        IosV3Surface.QS -> placement(iosV3QsX, iosV3QsY)
    }

/**
 * The engine's layout for [surface].
 *
 * Simple mode scales the whole block with that surface's scale and overrides no piece. Advanced mode
 * keeps the block at 1 and positions CELL, WIFI and BATTERY individually; the per-piece values are
 * shared by every surface, exactly as the settings wire defines them.
 */
internal fun ModuleSettings.iosV3LayoutConfig(surface: IosV3Surface): IosV3LayoutConfig {
    val advanced = DuoPrefs.normalizeIosV3Mode(iosV3Mode) == DuoPrefs.IOS_V3_ADVANCED
    if (!advanced) {
        return IosV3LayoutConfig(
            simple = true,
            blockScale = scaleFraction(surfaceScale(surface))
        )
    }
    return IosV3LayoutConfig(
        simple = false,
        blockScale = 1f,
        pieces = mapOf(
            IosV3Piece.CELL to piece(iosV3CellX, iosV3CellY, iosV3CellScale),
            IosV3Piece.WIFI to piece(iosV3WifiX, iosV3WifiY, iosV3WifiScale),
            IosV3Piece.BATTERY to piece(iosV3BatteryX, iosV3BatteryY, iosV3BatteryScale)
        )
    )
}

private fun ModuleSettings.surfaceScale(surface: IosV3Surface): Int = when (surface) {
    IosV3Surface.HOME -> iosV3HomeScale
    IosV3Surface.KEYGUARD -> iosV3KeyguardScale
    // The shade surface follows Quick Settings; the retired shade scale is not read here.
    IosV3Surface.SHADE -> iosV3QsScale
    IosV3Surface.QS -> iosV3QsScale
}

private fun placement(x: Int, y: Int): IosV3Placement =
    IosV3Placement(offsetDp(x), offsetDp(y))

private fun piece(x: Int, y: Int, scale: Int): IosV3PieceConfig =
    IosV3PieceConfig(dxDp = offsetDp(x), dyDp = offsetDp(y), scale = scaleFraction(scale))

private fun offsetDp(value: Int): Float {
    val clamped = value.coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP)
    val dp = clamped.toFloat()
    return if (dp.isFinite()) dp else 0f
}

private fun scaleFraction(percent: Int): Float {
    val clamped = percent.coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE)
    val fraction = clamped / 100f
    return if (fraction.isFinite() && fraction > 0f) fraction else 1f
}
