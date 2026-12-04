package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.hook.IosCanvasView
import io.github.kvmy666.duostatusbar.hook.IosCellMode
import io.github.kvmy666.duostatusbar.hook.IosCellRole
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.IosIconKind
import io.github.kvmy666.duostatusbar.hook.IosMapping
import io.github.kvmy666.duostatusbar.hook.IosVisual
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import kotlin.math.roundToInt

/** One surface's block placement, as the preview and the sliders exchange it. */
internal data class IosV3SurfacePlacement(val xDp: Int, val yDp: Int, val scalePercent: Int)

/** The red "recommended" zone rectangle, in preview dp. */
internal data class IosV3ZoneBounds(val leftDp: Float, val topDp: Float, val widthDp: Float, val heightDp: Float)

/**
 * The recommended zone around a 100 % block.
 *
 * The block itself stays at `blockLeft/blockTop` (so X/Y = 0 is still the recommended seat), and the
 * zone is drawn [paddingDp] larger on every side. That keeps the zone and its label visible even when
 * the block sits at the very anchor instead of hiding underneath the block.
 */
internal fun iosV3RecommendedZone(
    blockLeftDp: Float,
    blockTopDp: Float,
    blockWidthDp: Float,
    blockHeightDp: Float,
    paddingDp: Float = 6f
): IosV3ZoneBounds {
    val width = blockWidthDp.coerceAtLeast(0f)
    val height = blockHeightDp.coerceAtLeast(0f)
    return IosV3ZoneBounds(
        leftDp = blockLeftDp - paddingDp,
        topDp = blockTopDp - paddingDp,
        widthDp = width + 2f * paddingDp,
        heightDp = height + 2f * paddingDp
    )
}

/** Where the "recommended" label sits: below the block, outside the zone fill. */
internal fun iosV3ZoneLabelTopDp(blockTopDp: Float, blockHeightDp: Float, gapDp: Float = 8f): Float =
    blockTopDp + blockHeightDp.coerceAtLeast(0f) + gapDp

/** The block placement stored for [surface]; values are clamped with the geometry helpers. */
internal fun surfacePlacement(settings: DuoSettings, surface: IosV3PreviewSurface): IosV3SurfacePlacement {
    val raw = when (surface) {
        IosV3PreviewSurface.HOME ->
            IosV3SurfacePlacement(settings.iosV3HomeX, settings.iosV3HomeY, settings.iosV3HomeScale)
        IosV3PreviewSurface.KEYGUARD ->
            IosV3SurfacePlacement(settings.iosV3KeyguardX, settings.iosV3KeyguardY, settings.iosV3KeyguardScale)
        IosV3PreviewSurface.SHADE ->
            IosV3SurfacePlacement(settings.iosV3ShadeX, settings.iosV3ShadeY, settings.iosV3ShadeScale)
        IosV3PreviewSurface.QS ->
            IosV3SurfacePlacement(settings.iosV3QsX, settings.iosV3QsY, settings.iosV3QsScale)
    }
    return IosV3SurfacePlacement(
        xDp = clampIosV3Offset(raw.xDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        yDp = clampIosV3Offset(raw.yDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        scalePercent = clampIosV3Scale(raw.scalePercent, DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE)
    )
}

/** Writes [placement] to [surface] only; every other setting is preserved. */
internal fun withSurfacePlacement(
    settings: DuoSettings,
    surface: IosV3PreviewSurface,
    placement: IosV3SurfacePlacement
): DuoSettings {
    val x = clampIosV3Offset(placement.xDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP)
    val y = clampIosV3Offset(placement.yDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP)
    val scale = clampIosV3Scale(placement.scalePercent, DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE)
    return when (surface) {
        IosV3PreviewSurface.HOME ->
            settings.copy(iosV3HomeX = x, iosV3HomeY = y, iosV3HomeScale = scale)
        IosV3PreviewSurface.KEYGUARD ->
            settings.copy(iosV3KeyguardX = x, iosV3KeyguardY = y, iosV3KeyguardScale = scale)
        IosV3PreviewSurface.SHADE ->
            settings.copy(iosV3ShadeX = x, iosV3ShadeY = y, iosV3ShadeScale = scale)
        IosV3PreviewSurface.QS ->
            settings.copy(iosV3QsX = x, iosV3QsY = y, iosV3QsScale = scale)
    }
}

/** The placement stored for [piece]; values are clamped with the geometry helpers. */
internal fun piecePlacement(settings: DuoSettings, piece: IosV3PreviewPiece): IosV3PiecePlacement {
    val raw = when (piece) {
        IosV3PreviewPiece.CELL ->
            IosV3PiecePlacement(piece, settings.iosV3CellX, settings.iosV3CellY, settings.iosV3CellScale)
        IosV3PreviewPiece.WIFI ->
            IosV3PiecePlacement(piece, settings.iosV3WifiX, settings.iosV3WifiY, settings.iosV3WifiScale)
        IosV3PreviewPiece.BATTERY ->
            IosV3PiecePlacement(piece, settings.iosV3BatteryX, settings.iosV3BatteryY, settings.iosV3BatteryScale)
    }
    return raw.copy(
        xDp = clampIosV3Offset(raw.xDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        yDp = clampIosV3Offset(raw.yDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        scalePercent = clampIosV3Scale(raw.scalePercent, DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE)
    )
}

/** Writes [placement] to [piece] only; every other setting is preserved. */
internal fun withPiecePlacement(
    settings: DuoSettings,
    piece: IosV3PreviewPiece,
    placement: IosV3PiecePlacement
): DuoSettings {
    val x = clampIosV3Offset(placement.xDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP)
    val y = clampIosV3Offset(placement.yDp, DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP)
    val scale = clampIosV3Scale(placement.scalePercent, DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE)
    return when (piece) {
        IosV3PreviewPiece.CELL ->
            settings.copy(iosV3CellX = x, iosV3CellY = y, iosV3CellScale = scale)
        IosV3PreviewPiece.WIFI ->
            settings.copy(iosV3WifiX = x, iosV3WifiY = y, iosV3WifiScale = scale)
        IosV3PreviewPiece.BATTERY ->
            settings.copy(iosV3BatteryX = x, iosV3BatteryY = y, iosV3BatteryScale = scale)
    }
}

/**
 * R30 fix 4: applies one surface edit to the *latest* settings, never a stale composition snapshot.
 * A missing axis keeps the value currently stored for that surface, so a keyguard X edit cannot
 * rewrite the home scale a previous callback already committed.
 */
internal fun withSurfaceEdit(
    latest: DuoSettings,
    surface: IosV3PreviewSurface,
    xDp: Int? = null,
    yDp: Int? = null,
    scalePercent: Int? = null
): DuoSettings {
    val current = surfacePlacement(latest, surface)
    return withSurfacePlacement(
        latest,
        surface,
        current.copy(
            xDp = xDp ?: current.xDp,
            yDp = yDp ?: current.yDp,
            scalePercent = scalePercent ?: current.scalePercent
        )
    )
}

/** Piece counterpart of [withSurfaceEdit]; only the supplied axes change. */
internal fun withPieceEdit(
    latest: DuoSettings,
    piece: IosV3PreviewPiece,
    xDp: Int? = null,
    yDp: Int? = null,
    scalePercent: Int? = null
): DuoSettings {
    val current = piecePlacement(latest, piece)
    return withPiecePlacement(
        latest,
        piece,
        current.copy(
            xDp = xDp ?: current.xDp,
            yDp = yDp ?: current.yDp,
            scalePercent = scalePercent ?: current.scalePercent
        )
    )
}

/**
 * "Back to recommended": every surface and every piece returns to 0 / 0 / 100.
 *
 * The mode is a choice, not a placement, and every non-v3 setting is preserved.
 */
internal fun resetIosV3Placement(settings: DuoSettings): DuoSettings = settings.copy(
    iosV3HomeX = 0, iosV3HomeY = 0, iosV3HomeScale = 100,
    iosV3KeyguardX = 0, iosV3KeyguardY = 0, iosV3KeyguardScale = 100,
    iosV3ShadeX = 0, iosV3ShadeY = 0, iosV3ShadeScale = 100,
    iosV3QsX = 0, iosV3QsY = 0, iosV3QsScale = 100,
    iosV3CellX = 0, iosV3CellY = 0, iosV3CellScale = 100,
    iosV3WifiX = 0, iosV3WifiY = 0, iosV3WifiScale = 100,
    iosV3BatteryX = 0, iosV3BatteryY = 0, iosV3BatteryScale = 100
)

/**
 * The bundled background for [surface], or 0 while no screenshot ships.
 *
 * The owner's screenshots are added as `drawable/preview_bg_home`, `preview_bg_keyguard`,
 * `preview_bg_shade` and `preview_bg_qs`. A missing one must render the synthetic placeholder, so this
 * never references a concrete `R.drawable` that could be absent from the build.
 */
@DrawableRes
internal fun iosV3PreviewBackgroundRes(context: Context, surface: IosV3PreviewSurface): Int =
    context.resources.getIdentifier(
        "preview_bg_${surface.key}",
        "drawable",
        context.packageName
    )

private val PreviewRed = Color(0xFFE53935)
private const val PREVIEW_GLYPH_SCALE = 0.30f
private val PreviewStripHeight = 72.dp
private val PreviewEndInset = 56.dp
private val PreviewHandleHeight = 18.dp

private fun glyphWidth(piece: IosV3PreviewPiece): Float = when (piece) {
    IosV3PreviewPiece.CELL -> IosGeometry.Cell.ARTBOARD_W
    IosV3PreviewPiece.WIFI -> IosGeometry.Wifi.ARTBOARD_W
    IosV3PreviewPiece.BATTERY -> IosGeometry.Battery.ARTBOARD_W
}

private fun glyphHeight(piece: IosV3PreviewPiece): Float = when (piece) {
    IosV3PreviewPiece.CELL -> IosGeometry.Cell.ARTBOARD_H
    IosV3PreviewPiece.WIFI -> IosGeometry.Wifi.ARTBOARD_H
    IosV3PreviewPiece.BATTERY -> IosGeometry.Battery.ARTBOARD_H
}

private val cellWifiGap = (IosGeometry.Strip.CELL_WIFI_GAP - 2f) * PREVIEW_GLYPH_SCALE
private val wifiBatteryGap = (IosGeometry.Strip.WIFI_BATTERY_GAP - 2f) * PREVIEW_GLYPH_SCALE

private val previewBlockWidth: Float =
    (glyphWidth(IosV3PreviewPiece.CELL) + glyphWidth(IosV3PreviewPiece.WIFI) +
        glyphWidth(IosV3PreviewPiece.BATTERY)) * PREVIEW_GLYPH_SCALE + cellWifiGap + wifiBatteryGap

private val previewBlockHeight: Float =
    maxOf(
        glyphHeight(IosV3PreviewPiece.CELL),
        glyphHeight(IosV3PreviewPiece.WIFI),
        glyphHeight(IosV3PreviewPiece.BATTERY)
    ) * PREVIEW_GLYPH_SCALE

/**
 * The per-surface iOS live preview.
 *
 * The block is drawn with the same [IosCanvasView] Canvas glyphs as the status-bar fallback, placed at
 * the recommended anchor (`0, 0`) and moved by the user. X/Y are dp from that anchor, and every change
 * goes through [onUpdate], the parent's existing live-apply path. No Rive view is created here.
 */
@Composable
internal fun IosV3LivePreviewScreen(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    onBack: () -> Unit,
    moduleDump: String = "",
    sharedShadeQs: Boolean = false,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.coerceAtLeast(1)
    var surfaceKey by rememberSaveable { mutableStateOf(IosV3PreviewSurface.HOME.key) }
    var pieceKey by rememberSaveable { mutableStateOf(IosV3PreviewPiece.CELL.name) }
    val surface = IosV3PreviewSurface.fromKey(surfaceKey)
    // On a ROM that merges the shade and Quick Settings headers there is no separate Shade surface to
    // position; turn a selected Shade into Quick Settings instead of leaving it on a disabled tab.
    LaunchedEffect(sharedShadeQs, surface) {
        if (sharedShadeQs && surface == IosV3PreviewSurface.SHADE) {
            surfaceKey = IosV3PreviewSurface.QS.key
        }
    }
    val selectedPiece = IosV3PreviewPiece.entries.firstOrNull { it.name == pieceKey }
        ?: IosV3PreviewPiece.CELL
    // R30 fix 4: the composition's `settings` parameter can be a frame behind when two edits land
    // quickly. Every edit is applied to this optimistic copy (and pushed to the parent) so a keyguard
    // edit can never rewrite the home placement a previous callback already committed.
    var liveSettings by remember { mutableStateOf(settings) }
    // R30 addendum 1: [DuoSettings] carries no revision, so ordering is kept locally. [awaitingEcho]
    // stays set until the parent's `settings` parameter is structurally equal to the value we just
    // pushed (the echo). While it is set, every external emission is older than the local edit and is
    // ignored — a slider that snapped back to 100 was exactly such a late emission replacing the newer
    // local value. Once the echo arrives the external source has caught up, so later external changes
    // are adopted again. The echo equality is the whole gate; there is no suspension between reads.
    var awaitingEcho by remember { mutableStateOf(false) }
    LaunchedEffect(settings) {
        val incoming = settings
        if (incoming == liveSettings) {
            // The parent echoed the last local edit (or nothing changed); external is caught up.
            awaitingEcho = false
            return@LaunchedEffect
        }
        // No echo yet, so this emission can predate the local edit; never let it replace it.
        if (awaitingEcho) return@LaunchedEffect
        liveSettings = incoming
    }
    fun commit(transform: (DuoSettings) -> DuoSettings) {
        val next = transform(liveSettings)
        if (next == liveSettings) {
            // No visible change: keep the existing callback behaviour without arming an echo that
            // would never arrive (the parent value is unchanged).
            onUpdate(next)
            return
        }
        liveSettings = next
        awaitingEcho = true
        onUpdate(next)
    }
    val advanced = DuoPrefs.normalizeIosV3Mode(liveSettings.iosV3Mode) == DuoPrefs.IOS_V3_ADVANCED

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.ios_v3_back)) }
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.ios_v3_preview_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
        }
        Text(
            text = stringResource(R.string.ios_v3_preview_detail),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        SurfaceTabs(
            selected = surface,
            shadeEnabled = !sharedShadeQs,
            onSelect = { surfaceKey = it.key }
        )
        if (sharedShadeQs) {
            Text(
                text = stringResource(R.string.ios_v3_shade_locked),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_ios_v3_layout),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = DuoPrefs.normalizeIosV3Mode(liveSettings.iosV3Mode) == DuoPrefs.IOS_V3_SIMPLE,
                onClick = { commit { it.copy(iosV3Mode = DuoPrefs.IOS_V3_SIMPLE) } },
                label = { Text(stringResource(R.string.settings_ios_v3_simple)) }
            )
            FilterChip(
                selected = DuoPrefs.normalizeIosV3Mode(liveSettings.iosV3Mode) == DuoPrefs.IOS_V3_ADVANCED,
                onClick = { commit { it.copy(iosV3Mode = DuoPrefs.IOS_V3_ADVANCED) } },
                label = { Text(stringResource(R.string.settings_ios_v3_advanced)) }
            )
        }

        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            PreviewBox(
                settings = liveSettings,
                surface = surface,
                advanced = advanced,
                backgroundRes = iosV3PreviewBackgroundRes(context, surface),
                screenWidthDp = screenWidthDp,
                density = density,
                onUpdate = { transform -> commit(transform) }
            )
        }
        Text(
            text = stringResource(R.string.ios_v3_drag_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        PlacementControls(
            settings = liveSettings,
            surface = surface,
            selectedPiece = selectedPiece,
            advanced = advanced,
            onUpdate = { transform -> commit(transform) },
            onSelectPiece = { pieceKey = it.name }
        )

        if (advanced) {
            val geometry = remember(moduleDump, surface) { parseIosSlotGeometry(moduleDump, surface) }
            val gaps = iosV3Gaps(
                placements = listOf(
                    piecePlacement(liveSettings, IosV3PreviewPiece.CELL),
                    piecePlacement(liveSettings, IosV3PreviewPiece.WIFI),
                    piecePlacement(liveSettings, IosV3PreviewPiece.BATTERY)
                ),
                geometry = geometry,
                density = density
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (gap in gaps) {
                    val left = pieceLabel(gap.left)
                    val right = pieceLabel(gap.right)
                    Text(
                        text = if (gap.source == IosV3GapSource.MODULE && gap.gapDp != null) {
                            stringResource(R.string.ios_v3_gap_value, left, right, gap.gapDp)
                        } else {
                            stringResource(R.string.ios_v3_gap_measured, left, right)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        OutlinedButton(
            onClick = { commit { resetIosV3Placement(it) } },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.ios_v3_back_to_recommended))
        }
    }
}

@Composable
private fun SurfaceTabs(
    selected: IosV3PreviewSurface,
    shadeEnabled: Boolean,
    onSelect: (IosV3PreviewSurface) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for (surface in IosV3PreviewSurface.entries) {
            OutlinedButton(
                onClick = { onSelect(surface) },
                enabled = surface != IosV3PreviewSurface.SHADE || shadeEnabled,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (surface == selected) {
                        DuoColors.Wine.copy(alpha = 0.28f)
                    } else {
                        Color.Transparent
                    }
                )
            ) {
                Text(
                    text = surfaceLabel(surface),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun surfaceLabel(surface: IosV3PreviewSurface): String = stringResource(
    when (surface) {
        IosV3PreviewSurface.HOME -> R.string.ios_v3_surface_home
        IosV3PreviewSurface.KEYGUARD -> R.string.ios_v3_surface_keyguard
        IosV3PreviewSurface.SHADE -> R.string.ios_v3_surface_shade
        IosV3PreviewSurface.QS -> R.string.ios_v3_surface_qs
    }
)

@Composable
private fun pieceLabel(piece: IosV3PreviewPiece): String = stringResource(
    when (piece) {
        IosV3PreviewPiece.CELL -> R.string.ios_v3_piece_cell
        IosV3PreviewPiece.WIFI -> R.string.ios_v3_piece_wifi
        IosV3PreviewPiece.BATTERY -> R.string.ios_v3_piece_battery
    }
)

@Composable
private fun PreviewBox(
    settings: DuoSettings,
    surface: IosV3PreviewSurface,
    advanced: Boolean,
    @DrawableRes backgroundRes: Int,
    screenWidthDp: Int,
    density: Float,
    onUpdate: ((DuoSettings) -> DuoSettings) -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(170.dp)
            .clip(RoundedCornerShape(DuoRadius.surface))
            .background(Color(0xFF0D0D12))
    ) {
        if (backgroundRes != 0) {
            Image(
                painter = painterResource(backgroundRes),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            SyntheticPreviewBackground()
        }

        val previewWidthDp = maxWidth.value
        val transform = IosV3PreviewTransform(previewWidthDp, screenWidthDp.toFloat())
        val blockLeft = (maxWidth - PreviewEndInset - previewBlockWidth.dp).coerceAtLeast(0.dp)
        val blockTop = ((PreviewStripHeight - previewBlockHeight.dp) / 2).coerceAtLeast(0.dp)
        val zone = iosV3RecommendedZone(
            blockLeftDp = blockLeft.value,
            blockTopDp = blockTop.value,
            blockWidthDp = previewBlockWidth,
            blockHeightDp = previewBlockHeight
        )

        Box(
            modifier = Modifier
                .offset(x = zone.leftDp.dp, y = zone.topDp.dp)
                .size(zone.widthDp.dp, zone.heightDp.dp)
                .background(PreviewRed.copy(alpha = 0.18f), RoundedCornerShape(6.dp))
                .border(1.dp, PreviewRed, RoundedCornerShape(6.dp))
        )
        Text(
            text = stringResource(R.string.ios_v3_recommended),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            modifier = Modifier
                .offset(
                    x = zone.leftDp.dp,
                    y = iosV3ZoneLabelTopDp(blockTop.value, previewBlockHeight).dp
                )
                .padding(horizontal = 2.dp)
        )

        PreviewBlock(
            settings = settings,
            surface = surface,
            advanced = advanced,
            transform = transform,
            density = density,
            onUpdate = onUpdate,
            modifier = Modifier.offset(x = blockLeft, y = blockTop)
        )
    }
}

@Composable
private fun SyntheticPreviewBackground() {
    Box(Modifier.fillMaxSize().background(Color(0xFF16161C))) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(PreviewStripHeight)
                .background(Color(0xFF09090D))
        )
        Text(
            text = "9:41",
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(start = 14.dp, top = 12.dp)
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.ios_v3_background_placeholder),
                color = Color.White,
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.ios_v3_background_placeholder_detail),
                color = DuoColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

/**
 * The three real iOS glyphs at the preview scale, inside the surface block.
 *
 * Simple mode drags the whole block; advanced mode adds a surface drag handle above the block and a
 * drag target per piece. Drag pixels become screen dp through [IosV3PreviewTransform], so the numbers
 * match what the status bar will do.
 */
@Composable
private fun PreviewBlock(
    settings: DuoSettings,
    surface: IosV3PreviewSurface,
    advanced: Boolean,
    transform: IosV3PreviewTransform,
    density: Float,
    onUpdate: ((DuoSettings) -> DuoSettings) -> Unit,
    modifier: Modifier = Modifier
) {
    val placement = surfacePlacement(settings, surface)
    var dragX by remember(surface) { mutableFloatStateOf(placement.xDp.toFloat()) }
    var dragY by remember(surface) { mutableFloatStateOf(placement.yDp.toFloat()) }
    LaunchedEffect(placement) {
        dragX = placement.xDp.toFloat()
        dragY = placement.yDp.toFloat()
    }
    val currentPlacement by rememberUpdatedState(placement)

    fun moveSurface(byX: Float, byY: Float) {
        if (byX == 0f && byY == 0f) return
        val p = currentPlacement
        val nx = clampIosV3Offset(
            (dragX + transform.dragPxToDp(byX, density)).roundToInt(),
            DuoPrefs.MIN_IOS_V3_OFFSET_DP,
            DuoPrefs.MAX_IOS_V3_OFFSET_DP
        )
        val ny = clampIosV3Offset(
            (dragY + transform.dragPxToDp(byY, density)).roundToInt(),
            DuoPrefs.MIN_IOS_V3_OFFSET_DP,
            DuoPrefs.MAX_IOS_V3_OFFSET_DP
        )
        if (nx == p.xDp && ny == p.yDp) return
        dragX = nx.toFloat()
        dragY = ny.toFloat()
        onUpdate { current -> withSurfaceEdit(current, surface, xDp = nx, yDp = ny) }
    }

    val surfaceOffsetX = transform.dpToPreview(currentPlacement.xDp.toFloat()).dp
    val surfaceOffsetY = transform.dpToPreview(currentPlacement.yDp.toFloat()).dp
    // Advanced mode sizes each piece individually, so the block itself must not scale as well.
    val blockScale = if (advanced) 1f else currentPlacement.scalePercent / 100f

    Box(modifier = modifier) {
        if (advanced) {
            Text(
                text = stringResource(R.string.ios_v3_drag_block),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset(y = -(PreviewHandleHeight + 4.dp))
                    .clip(RoundedCornerShape(DuoRadius.pill))
                    .background(DuoColors.Wine.copy(alpha = 0.9f))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .pointerInput(surface, transform) {
                        detectDragGestures { change, amount ->
                            change.consume()
                            moveSurface(amount.x, amount.y)
                        }
                    }
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .offset(x = surfaceOffsetX, y = surfaceOffsetY)
                .graphicsLayer {
                    scaleX = blockScale
                    scaleY = blockScale
                }
                .then(
                    if (advanced) {
                        Modifier
                    } else {
                        Modifier.pointerInput(surface, transform) {
                            detectDragGestures { change, amount ->
                                change.consume()
                                moveSurface(amount.x, amount.y)
                            }
                        }
                    }
                )
        ) {
            PieceGlyph(IosV3PreviewPiece.CELL, settings, advanced, transform, density, onUpdate)
            Spacer(Modifier.width(cellWifiGap.dp))
            PieceGlyph(IosV3PreviewPiece.WIFI, settings, advanced, transform, density, onUpdate)
            Spacer(Modifier.width(wifiBatteryGap.dp))
            PieceGlyph(IosV3PreviewPiece.BATTERY, settings, advanced, transform, density, onUpdate)
        }
    }
}

@Composable
private fun PieceGlyph(
    piece: IosV3PreviewPiece,
    settings: DuoSettings,
    advanced: Boolean,
    transform: IosV3PreviewTransform,
    density: Float,
    onUpdate: ((DuoSettings) -> DuoSettings) -> Unit
) {
    val kind = when (piece) {
        IosV3PreviewPiece.CELL -> IosIconKind.CELL
        IosV3PreviewPiece.WIFI -> IosIconKind.WIFI
        IosV3PreviewPiece.BATTERY -> IosIconKind.BATTERY
    }
    val placement = piecePlacement(settings, piece)
    var dragX by remember(piece) { mutableFloatStateOf(placement.xDp.toFloat()) }
    var dragY by remember(piece) { mutableFloatStateOf(placement.yDp.toFloat()) }
    LaunchedEffect(placement) {
        dragX = placement.xDp.toFloat()
        dragY = placement.yDp.toFloat()
    }
    val currentPlacement by rememberUpdatedState(placement)

    fun movePiece(byX: Float, byY: Float) {
        if (byX == 0f && byY == 0f) return
        val p = currentPlacement
        val nx = clampIosV3Offset(
            (dragX + transform.dragPxToDp(byX, density)).roundToInt(),
            DuoPrefs.MIN_IOS_V3_OFFSET_DP,
            DuoPrefs.MAX_IOS_V3_OFFSET_DP
        )
        val ny = clampIosV3Offset(
            (dragY + transform.dragPxToDp(byY, density)).roundToInt(),
            DuoPrefs.MIN_IOS_V3_OFFSET_DP,
            DuoPrefs.MAX_IOS_V3_OFFSET_DP
        )
        if (nx == p.xDp && ny == p.yDp) return
        dragX = nx.toFloat()
        dragY = ny.toFloat()
        onUpdate { current -> withPieceEdit(current, piece, xDp = nx, yDp = ny) }
    }

    val offsetX = transform.dpToPreview(currentPlacement.xDp.toFloat()).dp
    val offsetY = transform.dpToPreview(currentPlacement.yDp.toFloat()).dp
    val pieceScale = currentPlacement.scalePercent / 100f

    AndroidView(
        factory = { context -> IosCanvasView(context, kind).also { it.start() } },
        update = { it.render(previewVisual(kind, settings.iosPercentInside)) },
        modifier = Modifier
            .size(
                (glyphWidth(piece) * PREVIEW_GLYPH_SCALE).dp,
                (glyphHeight(piece) * PREVIEW_GLYPH_SCALE).dp
            )
            .offset(x = offsetX, y = offsetY)
            .graphicsLayer {
                scaleX = pieceScale
                scaleY = pieceScale
            }
            .then(
                if (advanced) {
                    Modifier.pointerInput(piece, transform) {
                        detectDragGestures { change, amount ->
                            change.consume()
                            movePiece(amount.x, amount.y)
                        }
                    }
                } else {
                    Modifier
                }
            )
    )
}

internal fun previewVisual(kind: IosIconKind, percentInside: Boolean = false): IosVisual {
    val tint = 0xFFFFFFFF.toInt()
    return when (kind) {
        IosIconKind.CELL -> IosVisual(
            tint = tint,
            cellMode = IosCellMode.SINGLE,
            cellRole = IosCellRole.DATA,
            cellBars = 4f
        )
        IosIconKind.WIFI -> IosVisual(tint = tint, wifiLevel = 3f)
        IosIconKind.BATTERY -> IosMapping.battery(
            level = 76,
            lowThreshold = 20,
            saver = false,
            plugged = false,
            status = 3,
            tint = tint,
            percentInside = percentInside
        )
    }
}

@Composable
private fun PlacementControls(
    settings: DuoSettings,
    surface: IosV3PreviewSurface,
    selectedPiece: IosV3PreviewPiece,
    advanced: Boolean,
    onUpdate: ((DuoSettings) -> DuoSettings) -> Unit,
    onSelectPiece: (IosV3PreviewPiece) -> Unit
) {
    val placement = surfacePlacement(settings, surface)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.ios_v3_block_placement),
            style = MaterialTheme.typography.titleSmall
        )
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                text = stringResource(
                    R.string.ios_v3_value_dp,
                    stringResource(R.string.ios_v3_axis_x),
                    placement.xDp
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(
                    R.string.ios_v3_value_dp,
                    stringResource(R.string.ios_v3_axis_y),
                    placement.yDp
                ),
                style = MaterialTheme.typography.bodySmall
            )
        }
        LabelledSlider(
            label = stringResource(R.string.ios_v3_axis_x),
            value = placement.xDp.toFloat(),
            range = DuoPrefs.MIN_IOS_V3_OFFSET_DP.toFloat()..DuoPrefs.MAX_IOS_V3_OFFSET_DP.toFloat(),
            steps = 479
        ) { onUpdate { current -> withSurfaceEdit(current, surface, xDp = it.roundToInt()) } }
        LabelledSlider(
            label = stringResource(R.string.ios_v3_axis_y),
            value = placement.yDp.toFloat(),
            range = DuoPrefs.MIN_IOS_V3_OFFSET_DP.toFloat()..DuoPrefs.MAX_IOS_V3_OFFSET_DP.toFloat(),
            steps = 479
        ) { onUpdate { current -> withSurfaceEdit(current, surface, yDp = it.roundToInt()) } }
        if (!advanced) {
            LabelledSlider(
                label = "${stringResource(R.string.ios_v3_block_size)}: ${placement.scalePercent}%",
                value = placement.scalePercent.toFloat(),
                range = DuoPrefs.MIN_IOS_V3_SCALE.toFloat()..DuoPrefs.MAX_IOS_V3_SCALE.toFloat(),
                steps = 149
            ) {
                onUpdate { current ->
                    withSurfaceEdit(current, surface, scalePercent = it.roundToInt())
                }
            }
        }

        if (advanced) {
            val piece = piecePlacement(settings, selectedPiece)
            Text(
                text = stringResource(R.string.ios_v3_piece_placement),
                style = MaterialTheme.typography.titleSmall
            )
            OptionPicker(
                label = stringResource(R.string.ios_v3_piece_placement),
                options = listOf(
                    IosV3PreviewPiece.CELL.name to pieceLabel(IosV3PreviewPiece.CELL),
                    IosV3PreviewPiece.WIFI.name to pieceLabel(IosV3PreviewPiece.WIFI),
                    IosV3PreviewPiece.BATTERY.name to pieceLabel(IosV3PreviewPiece.BATTERY)
                ),
                selectedKey = selectedPiece.name,
                enabled = true
            ) { key ->
                val chosen = IosV3PreviewPiece.entries.firstOrNull { it.name == key }
                    ?: IosV3PreviewPiece.CELL
                onSelectPiece(chosen)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    text = stringResource(
                        R.string.ios_v3_value_dp,
                        "${pieceLabel(selectedPiece)} ${stringResource(R.string.ios_v3_axis_x)}",
                        piece.xDp
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = stringResource(
                        R.string.ios_v3_value_dp,
                        "${pieceLabel(selectedPiece)} ${stringResource(R.string.ios_v3_axis_y)}",
                        piece.yDp
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            LabelledSlider(
                label = stringResource(R.string.ios_v3_axis_x),
                value = piece.xDp.toFloat(),
                range = DuoPrefs.MIN_IOS_V3_OFFSET_DP.toFloat()..DuoPrefs.MAX_IOS_V3_OFFSET_DP.toFloat(),
                steps = 479
            ) {
                onUpdate { current ->
                    withPieceEdit(current, selectedPiece, xDp = it.roundToInt())
                }
            }
            LabelledSlider(
                label = stringResource(R.string.ios_v3_axis_y),
                value = piece.yDp.toFloat(),
                range = DuoPrefs.MIN_IOS_V3_OFFSET_DP.toFloat()..DuoPrefs.MAX_IOS_V3_OFFSET_DP.toFloat(),
                steps = 479
            ) {
                onUpdate { current ->
                    withPieceEdit(current, selectedPiece, yDp = it.roundToInt())
                }
            }
            LabelledSlider(
                label = "${stringResource(R.string.ios_v3_piece_size)}: ${piece.scalePercent}%",
                value = piece.scalePercent.toFloat(),
                range = DuoPrefs.MIN_IOS_V3_SCALE.toFloat()..DuoPrefs.MAX_IOS_V3_SCALE.toFloat(),
                steps = 149
            ) {
                onUpdate { current ->
                    withPieceEdit(current, selectedPiece, scalePercent = it.roundToInt())
                }
            }
        }
    }
}
