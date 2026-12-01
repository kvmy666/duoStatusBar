package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import android.content.SharedPreferences
import io.github.kvmy666.duostatusbar.hook.IosCellMode
import io.github.kvmy666.duostatusbar.hook.IosCellRole
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.IosIconKind
import io.github.kvmy666.duostatusbar.hook.IosSlotLayout
import io.github.kvmy666.duostatusbar.hook.IosVisual
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One-shot migration of the legacy iOS per-icon sliders into the v3 advanced-mode placement (R29).
 *
 * A pre-existing install becomes [DuoPrefs.IOS_V3_ADVANCED]; a brand-new install stays
 * [DuoPrefs.IOS_V3_SIMPLE]. The mark is a private boolean ([KEY_MIGRATED]), never a settings column and
 * never exported. Like the first-run seed, the migration is not user activity: it does not bump the
 * revision, record [SettingsHistory] or broadcast.
 *
 * The legacy slider is a percent of the glyph's drawn ink width. The runtime's unit is
 * `screenWidthPx * IosSlotLayout.UNIT_PER_SCREEN_WIDTH / 100` px per design unit (IosSlotLayout.kt:61),
 * so the migrated X is:
 *
 *   inkPx = IosGeometry.inkBox(kind, reference).width * unitPx * (legacyScale / 100)
 *   dxPx  = inkPx * (legacyOffset / 100)
 *   X dp  = round(dxPx / density), clamped to +/-240
 *
 * The reference visuals are the ones the legacy sliders were tuned against. An explicit
 * `simDisplay = "dual"` migrates at the stacked dual reference (data bars + other dots), whose ink
 * box is wider than the single block; `simDisplay = "auto"` keeps the single-SIM reference (the
 * 4-bar block) and is UNVERIFIED for a real dual phone, because auto cannot prove which block the
 * runtime drew.
 *
 * A legacy slider is read with the same landscape→portrait key fallback as [DuoPrefs.readStored]:
 * a saved landscape row that never wrote a `land_ios_*` column reads the portrait column, so a
 * landscape element saved before the iOS columns existed migrates from the value the runtime used
 * rather than from the defaults.
 *
 * Everything is best-effort: a corrupt legacy value falls back to its default and a failure to read
 * the display metrics still writes the defaults and the marker, so app start is never blocked and the
 * migration cannot loop.
 */
internal object IosV3Migration {

    /** Private one-shot marker. Not a settings column; [BackupCodec.sanitize] never exports it. */
    const val KEY_MIGRATED = "ios_v3_migrated"

    private val CELL_REFERENCE = IosVisual(
        cellMode = IosCellMode.SINGLE,
        cellRole = IosCellRole.DATA,
        cellBars = 4f
    )
    /** The stacked two-SIM block the legacy cell slider was applied to when `simDisplay = "dual"`. */
    private val DUAL_CELL_REFERENCE = IosVisual(
        cellMode = IosCellMode.DUAL,
        cellRole = IosCellRole.BOTH,
        cellBars = 2f,
        cellDots = 3f
    )
    private val WIFI_REFERENCE = IosVisual(wifiLevel = 3f)
    private val BATTERY_REFERENCE = IosVisual(batteryLevel = 60f)

    private data class Piece(val x: Int, val y: Int, val scale: Int)

    private data class Placement(val cell: Piece, val wifi: Piece, val battery: Piece)

    /**
     * Migrates [p] once. [fileExisted] is captured by [DuoPrefs.prefs] before the store was opened
     * (a fresh install has no file; every existing user does).
     */
    fun migrate(context: Context, p: SharedPreferences, fileExisted: Boolean) {
        if (p.getBoolean(KEY_MIGRATED, false)) return
        val editor = p.edit()
        if (!fileExisted) {
            // Brand-new install: simple mode, the recommended seat, no scaling.
            writePlacement(editor, "", DuoPrefs.IOS_V3_SIMPLE, defaultPlacement())
        } else {
            val portrait = runCatching { placementFor(context, p, "") }
                .getOrElse { defaultPlacement() }
            writePlacement(editor, "", DuoPrefs.IOS_V3_ADVANCED, portrait)
            if (p.getBoolean(DuoPrefs.KEY_LANDSCAPE_SET, false)) {
                val landscape = runCatching { placementFor(context, p, DuoPrefs.LAND_PREFIX) }
                    .getOrElse { defaultPlacement() }
                writePlacement(editor, DuoPrefs.LAND_PREFIX, DuoPrefs.IOS_V3_ADVANCED, landscape)
            }
        }
        editor.putBoolean(KEY_MIGRATED, true)
        // Synchronous so the same [DuoPrefs.prefs] read sees the migrated values.
        editor.commit()
    }

    private fun defaultPlacement(): Placement {
        val zero = Piece(0, 0, DuoPrefs.DEFAULT_IOS_V3_SCALE)
        return Placement(zero, zero, zero)
    }

    private fun placementFor(
        context: Context,
        p: SharedPreferences,
        prefix: String
    ): Placement {
        val metrics = context.resources.displayMetrics
        val density = metrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val screenPx = if (width > 0 && height > 0) {
            if (prefix.isEmpty()) min(width, height) else max(width, height)
        } else {
            max(width, 1)
        }
        val cell = piece(p, prefix, IosIconKind.CELL, cellReference(p, prefix), screenPx, density)
        val wifi = piece(p, prefix, IosIconKind.WIFI, WIFI_REFERENCE, screenPx, density)
        val battery = piece(p, prefix, IosIconKind.BATTERY, BATTERY_REFERENCE, screenPx, density)
        return Placement(cell, wifi, battery)
    }

    /**
     * The cell ink reference for the stored SIM layout. `"dual"` draws the stacked bars+dots block;
     * every other value (including `"auto"`) keeps the single 4-bar block.
     */
    private fun cellReference(p: SharedPreferences, prefix: String): IosVisual =
        if (legacySimDisplay(p, prefix) == DuoPrefs.SIM_DISPLAY_DUAL) {
            DUAL_CELL_REFERENCE
        } else {
            CELL_REFERENCE
        }

    private fun legacySimDisplay(p: SharedPreferences, prefix: String): String =
        runCatching {
            p.getString(legacyKey(p, prefix, DuoPrefs.COL_SIM_DISPLAY), DuoPrefs.SIM_DISPLAY_AUTO)
        }.getOrNull()
            ?.let { DuoPrefs.normalizeSimDisplay(it) }
            ?: DuoPrefs.SIM_DISPLAY_AUTO

    private fun piece(
        p: SharedPreferences,
        prefix: String,
        kind: IosIconKind,
        reference: IosVisual,
        screenPx: Int,
        density: Float
    ): Piece {
        val offset = legacyInt(p, legacyKey(p, prefix, offsetColumn(kind)), 0)
        val scale = legacyInt(p, legacyKey(p, prefix, scaleColumn(kind)), DuoPrefs.DEFAULT_IOS_V3_SCALE)
            .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE)
        return Piece(
            x = offsetDp(kind, reference, offset, scale, screenPx, density),
            y = 0,
            scale = scale
        )
    }

    private fun offsetDp(
        kind: IosIconKind,
        reference: IosVisual,
        legacyOffset: Int,
        legacyScale: Int,
        screenPx: Int,
        density: Float
    ): Int {
        if (legacyOffset == 0) return 0
        val inkWidthUnits = IosGeometry.inkBox(kind, reference).width
        val unitPx = screenPx.coerceAtLeast(1) * IosSlotLayout.UNIT_PER_SCREEN_WIDTH / 100f
        val inkPx = inkWidthUnits * unitPx * (legacyScale / 100f)
        val dxPx = inkPx * (legacyOffset / 100f)
        return (dxPx / density).roundToInt()
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP)
    }

    /** A corrupt (wrong-typed) legacy value is the default, never an exception out of [migrate]. */
    private fun legacyInt(p: SharedPreferences, key: String, default: Int): Int =
        runCatching { p.getInt(key, default) }.getOrDefault(default)

    /**
     * Mirrors [DuoPrefs.readStored]'s landscape→portrait fallback: a `land_` column the saved
     * landscape row never wrote reads the portrait column instead of the factory default.
     */
    private fun legacyKey(p: SharedPreferences, prefix: String, column: String): String =
        if (prefix == DuoPrefs.LAND_PREFIX && !p.contains(prefix + column)) column else prefix + column

    private fun offsetColumn(kind: IosIconKind): String = when (kind) {
        IosIconKind.CELL -> DuoPrefs.COL_IOS_CELL_OFFSET
        IosIconKind.WIFI -> DuoPrefs.COL_IOS_WIFI_OFFSET
        IosIconKind.BATTERY -> DuoPrefs.COL_IOS_BATTERY_OFFSET
    }

    private fun scaleColumn(kind: IosIconKind): String = when (kind) {
        IosIconKind.CELL -> DuoPrefs.COL_IOS_CELL_SCALE
        IosIconKind.WIFI -> DuoPrefs.COL_IOS_WIFI_SCALE
        IosIconKind.BATTERY -> DuoPrefs.COL_IOS_BATTERY_SCALE
    }

    /** Writes the mode, all four surfaces at the recommended seat, and the three advanced pieces. */
    private fun writePlacement(
        editor: SharedPreferences.Editor,
        prefix: String,
        mode: String,
        placement: Placement
    ) {
        editor.putString(prefix + DuoPrefs.COL_IOS_V3_MODE, DuoPrefs.normalizeIosV3Mode(mode))
        writeSurface(editor, prefix + DuoPrefs.COL_IOS_V3_HOME_X, prefix + DuoPrefs.COL_IOS_V3_HOME_Y, prefix + DuoPrefs.COL_IOS_V3_HOME_SCALE)
        writeSurface(editor, prefix + DuoPrefs.COL_IOS_V3_KEYGUARD_X, prefix + DuoPrefs.COL_IOS_V3_KEYGUARD_Y, prefix + DuoPrefs.COL_IOS_V3_KEYGUARD_SCALE)
        writeSurface(editor, prefix + DuoPrefs.COL_IOS_V3_SHADE_X, prefix + DuoPrefs.COL_IOS_V3_SHADE_Y, prefix + DuoPrefs.COL_IOS_V3_SHADE_SCALE)
        writeSurface(editor, prefix + DuoPrefs.COL_IOS_V3_QS_X, prefix + DuoPrefs.COL_IOS_V3_QS_Y, prefix + DuoPrefs.COL_IOS_V3_QS_SCALE)
        writePiece(editor, prefix + DuoPrefs.COL_IOS_V3_CELL_X, prefix + DuoPrefs.COL_IOS_V3_CELL_Y, prefix + DuoPrefs.COL_IOS_V3_CELL_SCALE, placement.cell)
        writePiece(editor, prefix + DuoPrefs.COL_IOS_V3_WIFI_X, prefix + DuoPrefs.COL_IOS_V3_WIFI_Y, prefix + DuoPrefs.COL_IOS_V3_WIFI_SCALE, placement.wifi)
        writePiece(editor, prefix + DuoPrefs.COL_IOS_V3_BATTERY_X, prefix + DuoPrefs.COL_IOS_V3_BATTERY_Y, prefix + DuoPrefs.COL_IOS_V3_BATTERY_SCALE, placement.battery)
    }

    private fun writeSurface(
        editor: SharedPreferences.Editor,
        x: String,
        y: String,
        scale: String
    ) {
        editor.putInt(x, 0)
        editor.putInt(y, 0)
        editor.putInt(scale, DuoPrefs.DEFAULT_IOS_V3_SCALE)
    }

    private fun writePiece(
        editor: SharedPreferences.Editor,
        x: String,
        y: String,
        scale: String,
        piece: Piece
    ) {
        editor.putInt(x, piece.x)
        editor.putInt(y, piece.y)
        editor.putInt(scale, piece.scale)
    }
}
