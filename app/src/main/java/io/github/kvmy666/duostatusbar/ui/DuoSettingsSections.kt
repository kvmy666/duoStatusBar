package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.DuoRivePreview
import io.github.kvmy666.duostatusbar.DuoRiveStill
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.hook.DuoMapping
import io.github.kvmy666.duostatusbar.hook.DuoPart
import io.github.kvmy666.duostatusbar.hook.DuoVisual
import io.github.kvmy666.duostatusbar.hook.rawResourceFor
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import io.github.kvmy666.duostatusbar.settings.IosCapability
import io.github.kvmy666.duostatusbar.settings.StockIconInventory
import io.github.kvmy666.duostatusbar.settings.StockIconSelection
import io.github.kvmy666.duostatusbar.settings.UpdateInfo
import kotlin.math.roundToInt

/**
 * True when the iOS drawing actually owns the bar. The v3 beta opt-in counts as available on a family the
 * module does not report yet, so the user can try the drawing there; a stale mode still owns nothing.
 */
internal fun iosOwnsBar(
    settings: DuoSettings,
    iosAvailable: Boolean = iosModeAvailable()
): Boolean = settings.iosMode && (iosAvailable || settings.iosV3Beta)

/** The iOS switch: available to turn on, the beta opt-in turns it on, or already on so it can be turned off. */
internal fun iosCardEnabled(
    settings: DuoSettings,
    iosAvailable: Boolean = iosModeAvailable()
): Boolean = iosAvailable || settings.iosMode || settings.iosV3Beta

/** True when Duo (not an available iOS mode) owns the bar; the master switch and external actions follow it. */
internal fun duoOwnsBar(
    settings: DuoSettings,
    iosAvailable: Boolean = iosModeAvailable()
): Boolean = !iosOwnsBar(settings, iosAvailable)

/** Every Duo control follows the master switch and stops only while an available iOS mode owns the bar. */
internal fun duoControlsEnabled(
    settings: DuoSettings,
    iosAvailable: Boolean = iosModeAvailable()
): Boolean = settings.enabled && !iosOwnsBar(settings, iosAvailable)

/** The SIM display choice belongs to the iOS drawing, so it is usable only while iOS owns the bar. */
internal fun iosSimDisplayEnabled(
    settings: DuoSettings,
    iosAvailable: Boolean = iosModeAvailable()
): Boolean = iosOwnsBar(settings, iosAvailable)

/** The cellular-line picker and the Wi-Fi dots belong to the Duo drawing and follow the master switch. */
internal fun duoSimRowsEnabled(
    settings: DuoSettings,
    iosAvailable: Boolean = iosModeAvailable()
): Boolean = duoControlsEnabled(settings, iosAvailable)

/**
 * Whether the iOS drawing can own the bar on this device.
 *
 * `null` is the UNKNOWN case: no fresh capability report has arrived, which must preserve today's
 * behaviour (the switch is usable, nothing is claimed as unsupported). Production callers pass the
 * module's reported `supported` flag; the default keeps existing callers and tests compiling.
 */
internal fun iosModeAvailable(supported: Boolean? = null): Boolean = supported ?: true

/**
 * One mode owns the bar: OFF (both switches off), DUO (master on) or IOS (iOS on, Duo off).
 * While the mode is unavailable only switching it off is possible, unless the v3 beta opt-in is on:
 * then the user may turn iOS on anyway. A refused "on" click returns the exact same instance, so no
 * write happens. Turning iOS off always hands the bar to Duo.
 */
internal fun applyIosModeToggle(
    settings: DuoSettings,
    requested: Boolean,
    available: Boolean = iosModeAvailable()
): DuoSettings = when {
    requested && !available && !settings.iosV3Beta -> settings
    requested -> settings.copy(iosMode = true, enabled = false)
    else -> settings.copy(iosMode = false, enabled = true)
}

/**
 * The Duo master switch owns the bar too: turning it on leaves iOS, turning it off is the OFF mode.
 * OFF always clears `iosMode` as well, so a stale `iosMode` can never re-activate iOS later.
 */
internal fun applyDuoMasterToggle(
    settings: DuoSettings,
    requested: Boolean
): DuoSettings = if (requested) {
    settings.copy(enabled = true, iosMode = false)
} else {
    settings.copy(enabled = false, iosMode = false)
}

/** iOS tuning rows are live only in IOS mode and while the drawing is ready or the v3 beta is on. */
internal fun iosTuningEnabled(
    settings: DuoSettings,
    available: Boolean = iosModeAvailable()
): Boolean = settings.iosMode && (available || settings.iosV3Beta)

// --------------------------------------------------------------------- iOS 27 mode

/** The iOS piece ids the app can label, in the order the section lists them. */
private val IOS_PIECE_LABELS = listOf(
    "engine" to R.string.settings_ios_piece_engine,
    "battery" to R.string.settings_ios_piece_battery,
    "wifi" to R.string.settings_ios_piece_wifi,
    "cell" to R.string.settings_ios_piece_cell,
    "label" to R.string.settings_ios_piece_label,
    "stacked" to R.string.settings_ios_piece_stacked,
    "extras" to R.string.settings_ios_piece_extras,
    "order" to R.string.settings_ios_piece_order,
    "clock" to R.string.settings_ios_piece_clock
)

@Composable
internal fun IosModeSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    iosAvailable: Boolean = true,
    iosFamily: String = "",
    iosPieces: Map<String, String> = emptyMap(),
    onOpenPreview: (() -> Unit)? = null
) {
    val available = iosAvailable
    // The v3 beta opt-in is what makes this section usable on a UI the module has not measured
    // yet (the same rule the tuning switches and the mode-owner helpers already follow); gating
    // the layout mode and the live preview on `available` alone left them dead with beta on.
    val tuning = iosTuningEnabled(settings, available)
    if (matches(
            stringResource(R.string.section_ios),
            stringResource(R.string.settings_ios_mode),
            stringResource(R.string.settings_ios_mode_detail),
            stringResource(R.string.settings_ios_v3_layout),
            stringResource(R.string.settings_ios_v3_mode),
            stringResource(R.string.settings_ios_v3_mode_detail),
            stringResource(R.string.settings_ios_v3_simple),
            stringResource(R.string.settings_ios_v3_advanced),
            stringResource(R.string.settings_ios_v3_open_preview),
            stringResource(R.string.settings_ios_v3_open_preview_detail),
            stringResource(R.string.settings_ios_v3_legacy_note),
            stringResource(R.string.settings_ios_icons),
            stringResource(R.string.settings_ios_icons_detail),
            stringResource(R.string.settings_ios_offset),
            stringResource(R.string.settings_ios_scale),
            stringResource(R.string.ios_icon_battery),
            stringResource(R.string.ios_icon_wifi),
            stringResource(R.string.ios_icon_cell),
            stringResource(R.string.settings_ios_percent_inside),
            stringResource(R.string.settings_ios_percent_inside_detail),
            stringResource(R.string.settings_ios_hide_extras),
            stringResource(R.string.settings_ios_hide_extras_detail),
            stringResource(R.string.settings_ios_v3_beta),
            stringResource(R.string.settings_ios_v3_beta_detail)
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle(stringResource(R.string.section_ios))
            SettingSwitch(
                label = stringResource(R.string.settings_ios_mode),
                detail = stringResource(
                    if (available) R.string.settings_ios_mode_detail
                    else R.string.settings_ios_unsupported
                ),
                checked = settings.iosMode,
                enabled = iosCardEnabled(settings, available)
            ) { onUpdate(applyIosModeToggle(settings, it, available)) }
            SettingSwitch(
                label = stringResource(R.string.settings_ios_v3_beta),
                detail = stringResource(R.string.settings_ios_v3_beta_detail),
                checked = settings.iosV3Beta,
                enabled = true
            ) { onUpdate(settings.copy(iosV3Beta = it)) }
            if (!available) {
                // The module is loaded and told us iOS cannot draw here; keep Duo and say why.
                Text(
                    text = stringResource(
                        R.string.settings_ios_unsupported_detail,
                        IosCapability.availableHint(iosFamily)
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            val unsupportedPieceLabels = IOS_PIECE_LABELS
                .filter { (id, _) -> iosPieces[id] == "UNSUPPORTED" }
                .map { (_, label) -> stringResource(label) }
            if (unsupportedPieceLabels.isNotEmpty()) {
                // A supported UI can still lack individual pieces; keep the switch usable and name
                // exactly which pieces fall back to the stock bar.
                Text(
                    text = stringResource(
                        R.string.settings_ios_piece_unsupported,
                        unsupportedPieceLabels.joinToString(", ")
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Text(
                text = stringResource(R.string.settings_ios_v3_layout),
                style = MaterialTheme.typography.titleSmall
            )
            OptionPicker(
                label = stringResource(R.string.settings_ios_v3_mode),
                options = listOf(
                    DuoPrefs.IOS_V3_SIMPLE to stringResource(R.string.settings_ios_v3_simple),
                    DuoPrefs.IOS_V3_ADVANCED to stringResource(R.string.settings_ios_v3_advanced)
                ),
                selectedKey = DuoPrefs.normalizeIosV3Mode(settings.iosV3Mode),
                enabled = tuning
            ) { onUpdate(settings.copy(iosV3Mode = it)) }
            Text(
                text = stringResource(R.string.settings_ios_v3_mode_detail),
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(
                onClick = { onOpenPreview?.invoke() },
                enabled = tuning && onOpenPreview != null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.settings_ios_v3_open_preview))
            }
            Text(
                text = stringResource(R.string.settings_ios_v3_open_preview_detail),
                style = MaterialTheme.typography.bodySmall
            )
            IosPreviewPane(settings)
            SettingSwitch(
                label = stringResource(R.string.settings_ios_percent_inside),
                detail = stringResource(R.string.settings_ios_percent_inside_detail),
                checked = settings.iosPercentInside,
                enabled = iosTuningEnabled(settings, available)
            ) { onUpdate(settings.copy(iosPercentInside = it)) }
            SettingSwitch(
                label = stringResource(R.string.settings_ios_hide_extras),
                detail = stringResource(R.string.settings_ios_hide_extras_detail),
                checked = settings.hideExtras,
                enabled = iosTuningEnabled(settings, available)
            ) { onUpdate(settings.copy(hideExtras = it)) }

            Text(
                text = stringResource(R.string.settings_ios_icons),
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                text = stringResource(R.string.settings_ios_icons_detail),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.settings_ios_v3_legacy_note),
                style = MaterialTheme.typography.bodySmall
            )
            val tuningEnabled = iosTuningEnabled(settings, available)

            Text(
                text = stringResource(R.string.ios_icon_battery),
                style = MaterialTheme.typography.titleSmall
            )
            LabelledSlider(
                label = "${stringResource(R.string.settings_ios_offset)}: ${signed(settings.iosBatteryOffset)}%",
                value = settings.iosBatteryOffset.toFloat(),
                range = DuoPrefs.MIN_ICON_OFFSET.toFloat()..DuoPrefs.MAX_ICON_OFFSET.toFloat(),
                steps = 49,
                enabled = tuningEnabled
            ) { onUpdate(settings.copy(iosBatteryOffset = it.roundToInt())) }
            LabelledSlider(
                label = "${stringResource(R.string.settings_ios_scale)}: ${settings.iosBatteryScale}%",
                value = settings.iosBatteryScale.toFloat(),
                range = DuoPrefs.MIN_ICON_SCALE.toFloat()..DuoPrefs.MAX_ICON_SCALE.toFloat(),
                steps = 99,
                enabled = tuningEnabled
            ) { onUpdate(settings.copy(iosBatteryScale = it.roundToInt())) }

            Text(
                text = stringResource(R.string.ios_icon_wifi),
                style = MaterialTheme.typography.titleSmall
            )
            LabelledSlider(
                label = "${stringResource(R.string.settings_ios_offset)}: ${signed(settings.iosWifiOffset)}%",
                value = settings.iosWifiOffset.toFloat(),
                range = DuoPrefs.MIN_ICON_OFFSET.toFloat()..DuoPrefs.MAX_ICON_OFFSET.toFloat(),
                steps = 49,
                enabled = tuningEnabled
            ) { onUpdate(settings.copy(iosWifiOffset = it.roundToInt())) }
            LabelledSlider(
                label = "${stringResource(R.string.settings_ios_scale)}: ${settings.iosWifiScale}%",
                value = settings.iosWifiScale.toFloat(),
                range = DuoPrefs.MIN_ICON_SCALE.toFloat()..DuoPrefs.MAX_ICON_SCALE.toFloat(),
                steps = 99,
                enabled = tuningEnabled
            ) { onUpdate(settings.copy(iosWifiScale = it.roundToInt())) }

            Text(
                text = stringResource(R.string.ios_icon_cell),
                style = MaterialTheme.typography.titleSmall
            )
            LabelledSlider(
                label = "${stringResource(R.string.settings_ios_offset)}: ${signed(settings.iosCellOffset)}%",
                value = settings.iosCellOffset.toFloat(),
                range = DuoPrefs.MIN_ICON_OFFSET.toFloat()..DuoPrefs.MAX_ICON_OFFSET.toFloat(),
                steps = 49,
                enabled = tuningEnabled
            ) { onUpdate(settings.copy(iosCellOffset = it.roundToInt())) }
            LabelledSlider(
                label = "${stringResource(R.string.settings_ios_scale)}: ${settings.iosCellScale}%",
                value = settings.iosCellScale.toFloat(),
                range = DuoPrefs.MIN_ICON_SCALE.toFloat()..DuoPrefs.MAX_ICON_SCALE.toFloat(),
                steps = 99,
                enabled = tuningEnabled
            ) { onUpdate(settings.copy(iosCellScale = it.roundToInt())) }
        }
    }
}

private fun signed(v: Int): String = if (v > 0) "+$v" else "$v"

// ------------------------------------------------------------------ Battery icon
@Composable
internal fun CustomizeSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    iosAvailable: Boolean = iosModeAvailable(),
    enabled: Boolean = duoControlsEnabled(settings, iosAvailable)
) {
    val previewRaw = rawResourceFor(settings.designStyle)
    if (matches(
            stringResource(R.string.section_customize), stringResource(R.string.section_element),
            stringResource(R.string.settings_master),
            stringResource(R.string.settings_master_detail),
            stringResource(R.string.home_ring_design),
            stringResource(R.string.home_ring_design_detail),
            stringResource(R.string.home_ring_design_classic),
            stringResource(R.string.home_ring_design_dual),
            stringResource(R.string.home_ring_design_live),
            stringResource(R.string.settings_percent),
            stringResource(R.string.settings_percent_detail),
            stringResource(R.string.settings_percent_height),
            stringResource(R.string.settings_percent_height_detail),
            stringResource(R.string.settings_split),
            stringResource(R.string.settings_split_detail),
            stringResource(R.string.settings_lock_ring),
            stringResource(R.string.settings_lock_ring_detail),
            stringResource(R.string.settings_indicators_position),
            stringResource(R.string.settings_edge_padding),
            stringResource(R.string.settings_edge_padding_detail),
            stringResource(R.string.settings_size),
            stringResource(R.string.settings_position), stringResource(R.string.settings_live_apply),
            stringResource(R.string.settings_show_charging_bolt),
            stringResource(R.string.settings_show_charging_bolt_detail)
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle(stringResource(R.string.section_customize))
            Text(
                text = stringResource(R.string.settings_customize_detail),
                style = MaterialTheme.typography.bodySmall
            )
            SettingSwitch(
                label = stringResource(R.string.settings_master),
                detail = stringResource(R.string.settings_master_detail),
                checked = settings.enabled,
                enabled = duoOwnsBar(settings, iosAvailable),
                preview = {
                    // Off is the element *absent*: an empty chip, not a ring reading "0".
                    DuoSettingPreview(
                        off = demo(level = 0, showPercent = false),
                        on = demo(),
                        rawRes = previewRaw
                    )
                }
            ) { onUpdate(applyDuoMasterToggle(settings, it)) }
            RingDesignCard(
                selected = settings.designStyle,
                enabled = enabled,
                onSelect = { style ->
                    val normalized = DuoPrefs.normalizeDesignStyle(style)
                    if (normalized != settings.designStyle) {
                        onUpdate(settings.copy(designStyle = normalized))
                    }
                }
            )
            SettingSwitch(
                label = stringResource(R.string.settings_percent),
                detail = stringResource(R.string.settings_percent_detail),
                checked = settings.showPercent,
                enabled = enabled,
                preview = {
                    DuoSettingPreview(off = demo(showPercent = false), on = demo(showPercent = true), rawRes = previewRaw)
                }
            ) { onUpdate(settings.copy(showPercent = it)) }

            SettingSwitch(
                label = stringResource(R.string.settings_show_charging_bolt),
                detail = stringResource(R.string.settings_show_charging_bolt_detail),
                checked = settings.showChargingBolt,
                enabled = enabled,
                preview = {
                    DuoSettingPreview(
                        off = demo(charging = true, showCharging = false),
                        on = demo(charging = true, showCharging = true),
                        rawRes = previewRaw
                    )
                }
            ) { onUpdate(settings.copy(showChargingBolt = it)) }

            LabelledSlider(
                label = "${stringResource(R.string.settings_percent_height)} ${settings.percentHeight}%",
                value = settings.percentHeight.toFloat(),
                range = DuoPrefs.MIN_PERCENT_HEIGHT.toFloat()..DuoPrefs.MAX_PERCENT_HEIGHT.toFloat(),
                enabled = enabled && settings.showPercent,
                preview = {
                    DuoSettingPreview(
                        off = demo(percentHeight = DuoPrefs.MIN_PERCENT_HEIGHT),
                        on = demo(percentHeight = DuoPrefs.MAX_PERCENT_HEIGHT),
                        rawRes = previewRaw
                    )
                }
            ) { onUpdate(settings.copy(percentHeight = it.toInt())) }
            Text(
                text = stringResource(R.string.settings_percent_height_detail),
                style = MaterialTheme.typography.bodySmall
            )

            SettingSwitch(
                label = stringResource(R.string.settings_split),
                detail = stringResource(R.string.settings_split_detail),
                checked = settings.splitIndicators,
                enabled = enabled,
                preview = {
                    DuoSettingPreview(
                        off = demo(),
                        on = DuoPart.RING.apply(demo()),
                        rawRes = previewRaw
                    )
                }
            ) { onUpdate(settings.copy(splitIndicators = it)) }

            SizeAndPositionControls(
                settings = settings,
                onUpdate = onUpdate,
                includeEdgePadding = true,
                enabled = enabled
            )
        }
    }
}

@Composable
private fun RingDesignCard(
    selected: String,
    enabled: Boolean,
    onSelect: (String) -> Unit
) {
    GlassCard(
        shape = RoundedCornerShape(DuoRadius.surface),
        colors = CardDefaults.cardColors(containerColor = DuoColors.Surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(DuoSpace.xl),
            verticalArrangement = Arrangement.spacedBy(DuoSpace.sm)
        ) {
            Text(
                text = stringResource(R.string.home_ring_design),
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = stringResource(R.string.home_ring_design_detail),
                style = MaterialTheme.typography.bodySmall,
                color = DuoColors.TextSecondary
            )
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(DuoSpace.sm)
            ) {
                RingDesignOption(
                    label = stringResource(R.string.home_ring_design_classic),
                    selected = DuoPrefs.normalizeDesignStyle(selected) == DuoPrefs.DESIGN_OLD,
                    enabled = enabled,
                    demoRes = R.drawable.classic_demo,
                    modifier = Modifier.weight(1f)
                ) { onSelect(DuoPrefs.DESIGN_OLD) }
                RingDesignOption(
                    label = stringResource(R.string.home_ring_design_dual),
                    selected = DuoPrefs.normalizeDesignStyle(selected) == DuoPrefs.DESIGN_NEW,
                    enabled = enabled,
                    demoRes = R.drawable.design_dual,
                    modifier = Modifier.weight(1f)
                ) { onSelect(DuoPrefs.DESIGN_NEW) }
            }
            Text(
                text = stringResource(R.string.home_ring_design_live),
                style = MaterialTheme.typography.bodySmall,
                color = DuoColors.TextSecondary
            )
        }
    }
}

@Composable
private fun RingDesignOption(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    demoRes: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(DuoRadius.control)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (selected) DuoColors.Wine.copy(alpha = 0.20f) else DuoColors.Surface)
            .border(
                width = 1.dp,
                color = if (selected) DuoColors.WineBright.copy(alpha = 0.72f) else DuoColors.Hairline,
                shape = shape
            )
            .alpha(if (enabled) 1f else 0.45f)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick
            )
            .padding(DuoSpace.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DuoSpace.xs)
    ) {
        DesignDemo(
            res = demoRes,
            modifier = Modifier.size(52.dp),
            contentDescription = label
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) DuoColors.WineMist else DuoColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SizeAndPositionControls(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    includeEdgePadding: Boolean,
    enabled: Boolean
) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.coerceAtLeast(1)
    val previewRaw = rawResourceFor(settings.designStyle)
    // The control speaks the logical 0..100 scale; storage and the module keep the physical size.
    val logicalSize = DuoPrefs.physicalToLogical(settings.sizePercent)
    LabelledSlider(
        label = "${stringResource(R.string.settings_size)} $logicalSize%",
        value = logicalSize.toFloat(),
        range = DuoPrefs.MIN_LOGICAL_SIZE.toFloat()..DuoPrefs.MAX_LOGICAL_SIZE.toFloat(),
        enabled = enabled,
        preview = {
            DuoSettingPreview(
                off = demo(),
                on = demo(),
                scaleFrom = DuoPrefs.MIN_SIZE.toFloat() / DuoPrefs.MAX_SIZE,
                rawRes = previewRaw
            )
        }
    ) { onUpdate(settings.copy(sizePercent = DuoPrefs.logicalToPhysical(it.toInt()))) }
    Text(
        text = stringResource(R.string.settings_size_live),
        style = MaterialTheme.typography.bodySmall
    )

    SettingSwitch(
        label = stringResource(R.string.settings_live_apply),
        detail = stringResource(R.string.settings_live_apply_detail),
        checked = settings.liveApply,
        enabled = enabled
    ) { onUpdate(settings.copy(liveApply = it)) }

    if (settings.splitIndicators) {
        SettingSwitch(
            label = stringResource(R.string.settings_lock_ring),
            detail = stringResource(R.string.settings_lock_ring_detail),
            checked = settings.lockRing,
            enabled = enabled
        ) { locked ->
            onUpdate(
                settings.copy(
                    lockRing = locked,
                    offsetX = if (locked) {
                        settings.offsetX
                    } else {
                        settings.offsetX.coerceIn(
                            -DuoPrefs.MAX_UNLOCKED_RING_OFFSET,
                            DuoPrefs.MAX_UNLOCKED_RING_OFFSET
                        )
                    }
                )
            )
        }
    }
    PositionEditor(
        offsetDp = settings.offsetX,
        maxOffsetDp = if (settings.lockRing) {
            positionOffsetLimit(screenWidthDp, centered = true)
        } else {
            DuoPrefs.MAX_UNLOCKED_RING_OFFSET
        },
        enabled = enabled,
        centered = settings.lockRing,
        label = if (settings.splitIndicators) stringResource(R.string.settings_ring_position) else null,
        hint = when {
            settings.splitIndicators && settings.lockRing ->
                stringResource(R.string.settings_ring_position_locked_hint)
            settings.splitIndicators -> stringResource(R.string.settings_ring_position_hint)
            else -> null
        },
        visual = if (settings.splitIndicators) {
            DuoPart.RING.apply(demo())
        } else {
            null
        },
        rawRes = if (settings.designStyle == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo
    ) { onUpdate(settings.copy(offsetX = it)) }
    if (settings.splitIndicators) {
        PositionEditor(
            offsetDp = settings.indicatorsOffsetX,
            maxOffsetDp = DuoPrefs.MAX_INDICATORS_OFFSET,
            enabled = enabled,
            label = stringResource(R.string.settings_indicators_position),
            hint = stringResource(R.string.settings_indicators_position_hint),
            visual = DuoPart.INDICATORS.apply(demo()),
            rawRes = if (settings.designStyle == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo
        ) { onUpdate(settings.copy(indicatorsOffsetX = it)) }
    }

    if (includeEdgePadding) {
        LabelledSlider(
            label = "${stringResource(R.string.settings_edge_padding)} ${settings.edgePadding}%",
            value = settings.edgePadding.toFloat(),
            range = DuoPrefs.MIN_EDGE_PADDING.toFloat()..DuoPrefs.MAX_EDGE_PADDING.toFloat(),
            enabled = enabled
        ) { onUpdate(settings.copy(edgePadding = it.toInt())) }
        Text(
            text = stringResource(R.string.settings_edge_padding_detail),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

// -------------------------------------------------------------------- Animations
@Composable
internal fun AnimationsSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    enabled: Boolean = duoControlsEnabled(settings)
) {
    val previewRaw = rawResourceFor(settings.designStyle)
    if (matches(
            stringResource(R.string.section_animations), stringResource(R.string.settings_animations),
            stringResource(R.string.settings_anim_speed), stringResource(R.string.settings_anim_arrival),
            stringResource(R.string.settings_anim_departure)
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle(stringResource(R.string.section_animations))
            SettingSwitch(
                label = stringResource(R.string.settings_animations),
                detail = stringResource(R.string.settings_animations_detail),
                checked = settings.animationsEnabled,
                enabled = enabled
            ) { onUpdate(settings.copy(animationsEnabled = it)) }

            // The arrival is one Rive timeline at five speeds, so this is a choice, not a number.
            val speedIndex = (DuoPrefs.REVEAL_CHOICES.size - 1 -
                    DuoPrefs.REVEAL_CHOICES.indexOf(settings.revealMs).coerceAtLeast(0))
            LabelledSlider(
                label = "${stringResource(R.string.settings_anim_speed)}: ${SPEED_LABELS[speedIndex]}",
                value = speedIndex.toFloat(),
                range = 0f..(DuoPrefs.REVEAL_CHOICES.size - 1).toFloat(),
                steps = DuoPrefs.REVEAL_CHOICES.size - 2,
                enabled = enabled && settings.animationsEnabled
            ) { value ->
                val index = (DuoPrefs.REVEAL_CHOICES.size - 1 - value.toInt())
                    .coerceIn(0, DuoPrefs.REVEAL_CHOICES.size - 1)
                onUpdate(settings.copy(revealMs = DuoPrefs.REVEAL_CHOICES[index]))
            }

            SettingSwitch(
                label = stringResource(R.string.settings_anim_arrival),
                detail = stringResource(R.string.settings_anim_arrival_detail),
                checked = settings.arrivalEnabled,
                enabled = enabled && settings.animationsEnabled,
                preview = {
                    DuoRivePreview(fireReveal = true, rawRes = previewRaw) { demo() }
                }
            ) { onUpdate(settings.copy(arrivalEnabled = it)) }
            SettingSwitch(
                label = stringResource(R.string.settings_anim_departure),
                detail = stringResource(R.string.settings_anim_departure_detail),
                checked = settings.departureEnabled,
                enabled = enabled && settings.animationsEnabled,
                preview = {
                    DuoRivePreview(fireReveal = true, rawRes = previewRaw) { phase ->
                        if (phase < 0.5f) demo() else demo().copy(visible = false)
                    }
                }
            ) { onUpdate(settings.copy(departureEnabled = it)) }
        }
    }
}

// ------------------------------------------------------------------- Appearance
@Composable
internal fun AppearanceSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    enabled: Boolean = duoControlsEnabled(settings)
) {
    val previewRaw = rawResourceFor(settings.designStyle)
    if (matches(stringResource(R.string.section_look), stringResource(R.string.settings_icon_color),
            stringResource(R.string.settings_middle_slot),
            stringResource(R.string.settings_show_airplane),
            stringResource(R.string.settings_show_dnd),
            stringResource(R.string.settings_dnd_detail),
            stringResource(R.string.settings_dnd_off),
            stringResource(R.string.settings_dnd_middle),
            stringResource(R.string.settings_dnd_dots),
            stringResource(R.string.settings_burn_in),
            stringResource(R.string.settings_burn_in_detail))
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle(stringResource(R.string.section_look))
            OptionPicker(
                label = stringResource(R.string.settings_icon_color),
                options = listOf(
                    "auto" to stringResource(R.string.settings_icon_color_auto),
                    "black" to stringResource(R.string.settings_icon_color_black),
                    "white" to stringResource(R.string.settings_icon_color_white)
                ),
                selectedKey = settings.iconColor,
                enabled = enabled
            ) { onUpdate(settings.copy(iconColor = it)) }
            OptionPicker(
                label = stringResource(R.string.settings_middle_slot),
                options = listOf(
                    DuoPrefs.MIDDLE_SLOT_AUTO to stringResource(R.string.middle_slot_auto),
                    DuoPrefs.MIDDLE_SLOT_WIFI to stringResource(R.string.middle_slot_wifi),
                    DuoPrefs.MIDDLE_SLOT_CELL to stringResource(R.string.middle_slot_cell),
                    DuoPrefs.MIDDLE_SLOT_PERCENT to stringResource(R.string.middle_slot_percent),
                    DuoPrefs.MIDDLE_SLOT_CLOCK to stringResource(R.string.middle_slot_clock)
                ),
                selectedKey = settings.middleSlot,
                enabled = enabled
            ) { onUpdate(settings.copy(middleSlot = it)) }
            Text(
                text = stringResource(R.string.settings_middle_slot_detail),
                style = MaterialTheme.typography.bodySmall
            )
            SettingSwitch(
                label = stringResource(R.string.settings_show_airplane),
                detail = null,
                checked = settings.showAirplane,
                enabled = enabled,
                preview = {
                    DuoSettingPreview(
                        off = demo(airplane = true, showAirplane = false),
                        on = demo(airplane = true, showAirplane = true),
                        rawRes = previewRaw
                    )
                }
            ) { onUpdate(settings.copy(showAirplane = it)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF101014)),
                    contentAlignment = Alignment.Center
                ) {
                    DuoRiveStill(
                        visual = dndPreview(settings.dndMode),
                        modifier = Modifier.fillMaxSize(),
                        rawRes = if (settings.designStyle == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo
                    )
                }
                Column(
                    Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OptionPicker(
                        label = stringResource(R.string.settings_show_dnd),
                        options = listOf(
                            DuoPrefs.DND_OFF to stringResource(R.string.settings_dnd_off),
                            DuoPrefs.DND_MIDDLE to stringResource(R.string.settings_dnd_middle),
                            DuoPrefs.DND_DOTS to stringResource(R.string.settings_dnd_dots)
                        ),
                        selectedKey = settings.dndMode,
                        enabled = enabled
                    ) { onUpdate(settings.copy(dndMode = it)) }
                    Text(
                        text = stringResource(R.string.settings_dnd_detail),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            SettingSwitch(
                label = stringResource(R.string.settings_burn_in),
                detail = stringResource(R.string.settings_burn_in_detail),
                checked = settings.burnInEnabled,
                enabled = enabled
            ) { onUpdate(settings.copy(burnInEnabled = it)) }
        }
    }
}

// ------------------------------------------------------------------------- SIM
@Composable
internal fun SimSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    iosAvailable: Boolean = iosModeAvailable(),
    enabled: Boolean = customCardEnabled(CustomCard.SIM, settings, iosAvailable)
) {
    val previewRaw = rawResourceFor(settings.designStyle)
    if (matches(
            stringResource(R.string.section_sim),
            stringResource(R.string.settings_sim_display),
            stringResource(R.string.settings_sim_display_detail),
            stringResource(R.string.settings_sim_display_auto),
            stringResource(R.string.settings_sim_display_single),
            stringResource(R.string.settings_sim_display_dual),
            stringResource(R.string.settings_sim),
            stringResource(R.string.settings_sim_detail),
            stringResource(R.string.settings_wifi_dots),
            stringResource(R.string.settings_wifi_dots_detail)
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle(stringResource(R.string.section_sim))
            OptionPicker(
                label = stringResource(R.string.settings_sim_display),
                options = listOf(
                    DuoPrefs.SIM_DISPLAY_AUTO to stringResource(R.string.settings_sim_display_auto),
                    DuoPrefs.SIM_DISPLAY_SINGLE to stringResource(R.string.settings_sim_display_single),
                    DuoPrefs.SIM_DISPLAY_DUAL to stringResource(R.string.settings_sim_display_dual)
                ),
                selectedKey = settings.simDisplay,
                enabled = enabled && iosSimDisplayEnabled(settings, iosAvailable)
            ) { onUpdate(settings.copy(simDisplay = it)) }
            Text(
                text = stringResource(R.string.settings_sim_display_detail),
                style = MaterialTheme.typography.bodySmall
            )
            OptionPicker(
                label = stringResource(R.string.settings_sim),
                options = listOf(
                    "auto" to stringResource(R.string.settings_sim_auto),
                    "sim1" to stringResource(R.string.settings_sim_1),
                    "sim2" to stringResource(R.string.settings_sim_2)
                ),
                selectedKey = settings.simChoice,
                enabled = enabled && duoSimRowsEnabled(settings, iosAvailable)
            ) { onUpdate(settings.copy(simChoice = it)) }
            Text(
                text = stringResource(R.string.settings_sim_detail),
                style = MaterialTheme.typography.bodySmall
            )
            SettingSwitch(
                label = stringResource(R.string.settings_wifi_dots),
                detail = stringResource(R.string.settings_wifi_dots_detail),
                checked = settings.wifiDots,
                enabled = enabled && duoSimRowsEnabled(settings, iosAvailable),
                preview = {
                    DuoSettingPreview(
                        off = demo(airplane = true, wifiLevel = 2, wifiOn = true),
                        on = demo(airplane = true, wifiLevel = 2, wifiOn = true, wifiDots = true),
                        rawRes = previewRaw
                    )
                }
            ) { onUpdate(settings.copy(wifiDots = it)) }
        }
    }
}

// -------------------------------------------------------------- Surfaces
@Composable
internal fun SurfacesSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    enabled: Boolean = duoControlsEnabled(settings)
) {
    if (matches(
            stringResource(R.string.section_surfaces),
            stringResource(R.string.settings_show_in_qs),
            stringResource(R.string.settings_show_in_qs_detail),
            stringResource(R.string.settings_show_in_shade)
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle(stringResource(R.string.section_surfaces))
            SettingSwitch(
                label = stringResource(R.string.settings_show_in_qs),
                detail = stringResource(R.string.settings_show_in_qs_detail),
                checked = settings.showInQs,
                enabled = enabled
            ) { onUpdate(settings.copy(showInQs = it)) }
            SettingSwitch(
                label = stringResource(R.string.settings_show_in_shade),
                detail = stringResource(R.string.settings_show_in_shade_detail),
                checked = settings.showInShade,
                enabled = enabled
            ) { onUpdate(settings.copy(showInShade = it)) }
        }
    }
}

// -------------------------------------------------------------- Status bar icons
// Issue #4: an optional Shizuku path for hiding the stock icons when the module's own
// view-hiding leaves them behind. Independent of the LSPosed module, so it is safe when unused.
@Composable
internal fun IconsSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    iosAvailable: Boolean = iosModeAvailable(),
    enabled: Boolean = duoControlsEnabled(settings, iosAvailable)
) {
    val context = LocalContext.current
    // The module owns the live view tree, so the list arrives as JSON on the settings channel. Reading
    // it on composition (a prefs read plus a small decode) keeps the rows in step after every push.
    val inventory = StockIconInventory.decode(DuoPrefs.readStockIcons(context))
    // The hide list and the Shizuku path apply to both drawings, so they keep the shared `enabled`.
    // Only the three Duo-only rows stop while an available iOS mode owns the bar.
    val iosOwns = iosOwnsBar(settings, iosAvailable)
    val duoRowsEnabled = enabled && !iosOwns
    if (matches(stringResource(R.string.section_icons), stringResource(R.string.settings_hide_icons),
            stringResource(R.string.settings_hide_icons_detail),
            stringResource(R.string.settings_hide_other_icons),
            stringResource(R.string.settings_stock_icons_detail),
            stringResource(R.string.settings_stock_icons_empty),
            stringResource(R.string.settings_show_wifi_glyph),
            stringResource(R.string.settings_show_wifi_glyph_detail),
            stringResource(R.string.settings_show_cell_dots),
            stringResource(R.string.settings_show_cell_dots_detail),
            *inventory.map { it.label }.toTypedArray())
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle(stringResource(R.string.section_icons))
            SettingSwitch(
                label = stringResource(R.string.settings_hide_other_icons),
                detail = stringResource(R.string.settings_hide_other_icons_detail),
                checked = settings.hideOtherIcons,
                enabled = duoRowsEnabled
            ) { onUpdate(settings.copy(hideOtherIcons = it)) }
            if (inventory.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_stock_icons_empty),
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                Text(
                    text = stringResource(R.string.settings_stock_icons_detail),
                    style = MaterialTheme.typography.bodySmall
                )
                inventory.forEach { item ->
                    SettingSwitch(
                        label = item.label,
                        detail = null,
                        checked = StockIconSelection.isHidden(settings, item.key),
                        enabled = enabled
                    ) { hidden ->
                        onUpdate(StockIconSelection.toggle(settings, inventory, item.key, hidden))
                    }
                }
            }
            SettingSwitch(
                label = stringResource(R.string.settings_show_wifi_glyph),
                detail = stringResource(R.string.settings_show_wifi_glyph_detail),
                checked = settings.showWifiGlyph,
                enabled = duoRowsEnabled
            ) { onUpdate(settings.copy(showWifiGlyph = it)) }
            SettingSwitch(
                label = stringResource(R.string.settings_show_cell_dots),
                detail = stringResource(R.string.settings_show_cell_dots_detail),
                checked = settings.showCellDots,
                enabled = duoRowsEnabled
            ) { onUpdate(settings.copy(showCellDots = it)) }
            IconHidingSetting(enabled = enabled)
        }
    }
}

// ------------------------------------------------------------------ Tap actions
@Composable
internal fun ActionsSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    autoExpand: Boolean,
    enabled: Boolean = duoControlsEnabled(settings)
) {
    if (matches(stringResource(R.string.section_actions), stringResource(R.string.settings_tap),
            stringResource(R.string.settings_double_tap), stringResource(R.string.settings_long_press))
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle(stringResource(R.string.section_actions))
            Text(
                text = if (autoExpand) {
                    stringResource(R.string.settings_gestures_note)
                } else {
                    stringResource(R.string.settings_gestures_missing)
                },
                style = MaterialTheme.typography.bodySmall
            )
            if (settings.splitIndicators) {
                Text(
                    text = stringResource(R.string.settings_ring_actions),
                    style = MaterialTheme.typography.titleSmall
                )
            }
            ActionPicker(
                label = stringResource(R.string.settings_tap),
                selectedKey = settings.tapAction,
                enabled = autoExpand && enabled
            ) { onUpdate(settings.copy(tapAction = it)) }
            ActionPicker(
                label = stringResource(R.string.settings_double_tap),
                selectedKey = settings.doubleTapAction,
                enabled = autoExpand && enabled
            ) { onUpdate(settings.copy(doubleTapAction = it)) }
            ActionPicker(
                label = stringResource(R.string.settings_long_press),
                selectedKey = settings.longPressAction,
                enabled = autoExpand && enabled
            ) { onUpdate(settings.copy(longPressAction = it)) }
            if (settings.splitIndicators) {
                Text(
                    text = stringResource(R.string.settings_indicator_actions),
                    style = MaterialTheme.typography.titleSmall
                )
                ActionPicker(
                    label = stringResource(R.string.settings_tap),
                    selectedKey = settings.indicatorsTapAction,
                    enabled = autoExpand && enabled
                ) { onUpdate(settings.copy(indicatorsTapAction = it)) }
                ActionPicker(
                    label = stringResource(R.string.settings_double_tap),
                    selectedKey = settings.indicatorsDoubleTapAction,
                    enabled = autoExpand && enabled
                ) { onUpdate(settings.copy(indicatorsDoubleTapAction = it)) }
                ActionPicker(
                    label = stringResource(R.string.settings_long_press),
                    selectedKey = settings.indicatorsLongPressAction,
                    enabled = autoExpand && enabled
                ) { onUpdate(settings.copy(indicatorsLongPressAction = it)) }
            }
            Text(
                text = stringResource(R.string.settings_download_tap_note),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

// ------------------------------------------------------------------------ About
@Composable
internal fun AboutSection(
    matches: SearchGate,
    status: String,
    history: List<String>,
    moduleLoadAt: Long,
    moduleAlive: Boolean,
    accessGranted: Boolean,
    exporting: Boolean,
    onExport: () -> Unit,
    checkUpdates: Boolean,
    onToggleUpdates: (Boolean) -> Unit,
    autoReport: Boolean,
    onToggleAutoReport: (Boolean) -> Unit,
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    checkingUpdate: Boolean,
    onCheckNow: () -> Unit,
    updateMessage: String,
    updateInfo: UpdateInfo?,
    onDownload: () -> Unit
) {
    val context = LocalContext.current
    var showLicenses by remember { mutableStateOf(false) }
    if (matches(stringResource(R.string.section_about), stringResource(R.string.settings_status),
            stringResource(R.string.settings_export_log),
            stringResource(R.string.settings_check_updates), stringResource(R.string.settings_donate),
            stringResource(R.string.settings_auto_report),
            stringResource(R.string.settings_licenses),
            stringResource(R.string.settings_auto_report_detail))
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle(stringResource(R.string.section_about))
            // The raw module status (stage/renderer/attached/…) travels in the report, never on screen —
            // it is developer jargon, not something a user should have to read.
            Text(
                text = when {
                    moduleAlive && moduleLoadAt > 0L ->
                        stringResource(R.string.settings_module_loaded, formatTimestamp(moduleLoadAt))
                    else -> stringResource(R.string.settings_module_never)
                },
                style = MaterialTheme.typography.bodySmall
            )
            // Optional elevated capture for the log: root (asked for explicitly) or Shizuku. With
            // neither, the report still carries the module's own log and the device facts.
            RootAccessSetting()
            // Export: save the same report anywhere with the system file picker, independent of
            // Telegram or a network. The escape hatch when the upload path is not available.
            OutlinedButton(
                onClick = onExport,
                enabled = !exporting && (moduleAlive || accessGranted),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    stringResource(
                        if (exporting) R.string.settings_collecting else R.string.settings_export_log
                    )
                )
            }
            // ----- Updates -----
            SettingSwitch(
                label = stringResource(R.string.settings_check_updates),
                detail = stringResource(R.string.settings_check_updates_detail),
                checked = checkUpdates
            ) { on -> onToggleUpdates(on) }
            // Opt-in automatic problem reports. The switch is the consent answer: on schedules the
            // first pulse now, off cancels every scheduled pulse immediately. The same control is on
            // the Report page; both are backed by MainActivity's one state.
            AutoReportSetting(
                autoReport = autoReport,
                onToggleAutoReport = onToggleAutoReport
            )
            PullTraceSetting(settings = settings, onUpdate = onUpdate)
            OutlinedButton(
                onClick = onCheckNow,
                enabled = !checkingUpdate,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    stringResource(
                        if (checkingUpdate) R.string.settings_checking else R.string.settings_check_now
                    )
                )
            }
            if (updateMessage.isNotEmpty()) {
                Text(updateMessage, style = MaterialTheme.typography.bodySmall)
            }
            updateInfo?.let { info ->
                if (info.apkUrl.isNotBlank()) {
                    Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.settings_update_download))
                    }
                } else {
                    Text(
                        stringResource(R.string.settings_update_no_apk),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            OutlinedButton(
                onClick = { showLicenses = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.settings_licenses))
            }
            Button(
                onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DONATE_URL))) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_paypal),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.settings_donate))
            }
            Text(
                text = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
    if (showLicenses) {
        AlertDialog(
            onDismissRequest = { showLicenses = false },
            title = { Text(stringResource(R.string.settings_licenses)) },
            text = { Text(stringResource(R.string.settings_licenses_detail)) },
            confirmButton = {
                TextButton(onClick = { showLicenses = false }) {
                    Text(stringResource(R.string.settings_licenses_close))
                }
            }
        )
    }
}

/**
 * FR-09: the fixed snapshot the setting demos morph from and to.
 *
 * One battery level for every demo, so the rows are comparable and the only thing that changes between
 * the two ends is the setting being demonstrated.
 */
private fun demo(
    level: Int = DEMO_LEVEL,
    charging: Boolean = false,
    showPercent: Boolean = true,
    airplane: Boolean = false,
    dnd: Boolean = false,
    percentHeight: Int = DuoPrefs.DEFAULT_PERCENT_HEIGHT,
    wifiLevel: Int = 3,
    wifiOn: Boolean = true,
    wifiDots: Boolean = false,
    showAirplane: Boolean = true,
    showDnd: Boolean = true,
    dndDots: Boolean = false,
    showCharging: Boolean = true,
    cellLevel: Int = 4,
    clockText: String = "10:50"
) = DuoMapping.visual(
    level = level,
    charging = charging,
    saver = false,
    showPercent = showPercent,
    wifiLevel = wifiLevel,
    cellLevel = cellLevel,
    airplane = airplane,
    dnd = dnd,
    wifiOn = wifiOn,
    percentHeight = percentHeight,
    wifiDots = wifiDots,
    showAirplane = showAirplane,
    showDnd = showDnd,
    showCharging = showCharging,
    dndDots = dndDots,
    clockText = clockText
)

/** The Do Not Disturb row, drawn as if that status is on, in the mode the user picked. */
private fun dndPreview(mode: String) = when (mode) {
    DuoPrefs.DND_DOTS -> demo(dnd = true, showDnd = false, dndDots = true, cellLevel = 2)
    DuoPrefs.DND_OFF -> demo(dnd = true, showDnd = false)
    else -> demo(dnd = true, showDnd = true)
}

// ------------------------------------------------------------------ Live events
@Composable
internal fun LiveEventsSection(
    matches: SearchGate,
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    enabled: Boolean = duoControlsEnabled(settings)
) {
    if (matches(
            stringResource(R.string.section_live_events),
            stringResource(R.string.settings_live_events_detail),
            stringResource(R.string.settings_event_alarm),
            stringResource(R.string.settings_event_alarm_detail),
            stringResource(R.string.settings_event_flashlight),
            stringResource(R.string.settings_event_flashlight_detail),
            stringResource(R.string.settings_event_screenshot),
            stringResource(R.string.settings_event_screenshot_detail),
            stringResource(R.string.settings_event_unlock),
            stringResource(R.string.settings_event_unlock_detail)
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle(stringResource(R.string.section_live_events))
            Text(
                text = stringResource(R.string.settings_live_events_detail),
                style = MaterialTheme.typography.bodySmall
            )
            SettingSwitch(
                label = stringResource(R.string.settings_event_alarm),
                detail = stringResource(R.string.settings_event_alarm_detail),
                checked = DuoPrefs.eventEnabled(settings.eventMask, DuoPrefs.EVENT_ALARM),
                enabled = enabled,
                preview = { DuoEventRowPreview(DuoPrefs.EVENT_ALARM, enabled, rawRes = if (settings.designStyle == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo, split = settings.splitIndicators) }
            ) { on ->
                onUpdate(settings.copy(eventMask = if (on) settings.eventMask or DuoPrefs.EVENT_ALARM else settings.eventMask and DuoPrefs.EVENT_ALARM.inv()))
            }
            SettingSwitch(
                label = stringResource(R.string.settings_event_flashlight),
                detail = stringResource(R.string.settings_event_flashlight_detail),
                checked = DuoPrefs.eventEnabled(settings.eventMask, DuoPrefs.EVENT_FLASHLIGHT),
                enabled = enabled,
                preview = { DuoEventRowPreview(DuoPrefs.EVENT_FLASHLIGHT, enabled, rawRes = if (settings.designStyle == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo, split = settings.splitIndicators) }
            ) { on ->
                onUpdate(settings.copy(eventMask = if (on) settings.eventMask or DuoPrefs.EVENT_FLASHLIGHT else settings.eventMask and DuoPrefs.EVENT_FLASHLIGHT.inv()))
            }
            SettingSwitch(
                label = stringResource(R.string.settings_event_screenshot),
                detail = stringResource(R.string.settings_event_screenshot_detail),
                checked = DuoPrefs.eventEnabled(settings.eventMask, DuoPrefs.EVENT_SCREENSHOT),
                enabled = enabled,
                preview = { DuoEventRowPreview(DuoPrefs.EVENT_SCREENSHOT, enabled, rawRes = if (settings.designStyle == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo, split = settings.splitIndicators) }
            ) { on ->
                onUpdate(settings.copy(eventMask = if (on) settings.eventMask or DuoPrefs.EVENT_SCREENSHOT else settings.eventMask and DuoPrefs.EVENT_SCREENSHOT.inv()))
            }
            SettingSwitch(
                label = stringResource(R.string.settings_event_unlock),
                detail = stringResource(R.string.settings_event_unlock_detail),
                checked = DuoPrefs.eventEnabled(settings.eventMask, DuoPrefs.EVENT_UNLOCK),
                enabled = enabled,
                preview = { DuoEventRowPreview(DuoPrefs.EVENT_UNLOCK, enabled, rawRes = if (settings.designStyle == DuoPrefs.DESIGN_OLD) R.raw.duo_old else R.raw.duo, split = settings.splitIndicators) }
            ) { on ->
                onUpdate(settings.copy(eventMask = if (on) settings.eventMask or DuoPrefs.EVENT_UNLOCK else settings.eventMask and DuoPrefs.EVENT_UNLOCK.inv()))
            }
        }
    }
}

// ------------------------------------------------------------ Download progress
@Composable
internal fun DownloadSection(
    settings: DuoSettings,
    onUpdate: (DuoSettings) -> Unit,
    matches: SearchGate,
    iosAvailable: Boolean = iosModeAvailable(),
    enabled: Boolean = duoControlsEnabled(settings, iosAvailable)
) {
    // External actions are disabled only while an available iOS mode owns the bar; the Duo master switch never controlled them.
    val externalEnabled = duoOwnsBar(settings, iosAvailable)
    val context = LocalContext.current
    var phdpInstalled by remember { mutableStateOf(isPhdpInstalled(context)) }
    // The user may install PHDP from the release page and come back; re-check on return.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        phdpInstalled = isPhdpInstalled(context)
    }
    if (matches(
            stringResource(R.string.section_download_progress),
            stringResource(R.string.settings_download_progress),
            stringResource(R.string.settings_download_progress_detail),
            stringResource(R.string.settings_download_progress_missing),
            stringResource(R.string.settings_download_latest),
            stringResource(R.string.settings_download_install_phdp),
            stringResource(R.string.settings_download_open_phdp),
            stringResource(R.string.settings_download_simulate),
            stringResource(R.string.settings_download_simulate_note),
            PHDP_PACKAGE
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle(stringResource(R.string.section_download_progress))
            SettingSwitch(
                label = stringResource(R.string.settings_download_progress),
                detail = stringResource(R.string.settings_download_progress_detail),
                checked = settings.downloadProgressEnabled,
                enabled = enabled
            ) { onUpdate(settings.copy(downloadProgressEnabled = it)) }
            OutlinedButton(
                onClick = { openPhdpRelease(context) },
                enabled = externalEnabled,
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.settings_download_latest)) }
            if (phdpInstalled) {
                Button(
                    onClick = { openPhdp(context) },
                    enabled = externalEnabled,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.settings_download_open_phdp)) }
                Button(
                    onClick = { openPhdp(context) },
                    enabled = externalEnabled,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.settings_download_simulate)) }
                Text(
                    text = stringResource(R.string.settings_download_simulate_note),
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                Button(
                    onClick = { openPhdpRelease(context) },
                    enabled = externalEnabled,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.settings_download_install_phdp)) }
                Text(
                    text = stringResource(R.string.settings_download_progress_missing),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

/** PHDP owns the status-bar download simulation; Duo only consumes its published progress. */
private const val PHDP_PACKAGE = "eu.hxreborn.phdp"
private const val PHDP_RELEASE_URL =
    "https://github.com/hxreborn/punch-hole-download-progress/releases/latest"

private fun isPhdpInstalled(context: Context): Boolean =
    runCatching { context.packageManager.getApplicationInfo(PHDP_PACKAGE, 0) }.isSuccess

/** Opens PHDP itself, where its own test runs; Duo never injects a download broadcast. */
private fun openPhdp(context: Context): Boolean {
    val launch = context.packageManager.getLaunchIntentForPackage(PHDP_PACKAGE) ?: return false
    return runCatching {
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}

private fun openPhdpRelease(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(PHDP_RELEASE_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure { L.w("phdp release open: ${it.message}") }
}

// ------------------------------------------------------------------------ Backup
@Composable
internal fun BackupSection(
    matches: SearchGate,
    message: String,
    onExport: () -> Unit,
    onImport: () -> Unit
) {
    if (matches(
            stringResource(R.string.section_backup),
            stringResource(R.string.settings_backup_detail),
            stringResource(R.string.settings_backup_export),
            stringResource(R.string.settings_backup_import)
        )
    ) GlassCard(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionTitle(stringResource(R.string.section_backup))
            Text(
                text = stringResource(R.string.settings_backup_detail),
                style = MaterialTheme.typography.bodySmall
            )
            Button(onClick = onExport, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_backup_export))
            }
            OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_backup_import))
            }
            if (message.isNotEmpty()) {
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** FR-09: a level that shows a clear half-full ring rather than an empty or full one. */
private const val DEMO_LEVEL = 40

/** FR-25: the five arrival speeds, slowest first, matching [DuoPrefs.REVEAL_CHOICES] reversed. */
private val SPEED_LABELS = listOf("Slow", "Relaxed", "Normal", "Brisk", "Fast")
