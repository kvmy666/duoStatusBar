package io.github.kvmy666.duostatusbar.hook.v3

import android.os.BatteryManager
import android.telephony.TelephonyDisplayInfo
import io.github.kvmy666.duostatusbar.hook.IosBatteryReading
import io.github.kvmy666.duostatusbar.hook.IosDataLabelMapping
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.SignalMapping
import io.github.kvmy666.duostatusbar.hook.WifiSample

/** The three occupants of the iOS block, left to right. */
internal enum class IosV3Piece { CELL, WIFI, BATTERY }

/** The surfaces that can own a block. */
internal enum class IosV3Surface { HOME, KEYGUARD, SHADE, QS }

/** Cellular registration, as far as the block needs it. */
internal enum class IosV3Service { IN_SERVICE, NO_SERVICE, UNKNOWN }

/** Wi-Fi presence and whether the link actually carries internet. */
internal enum class IosV3WifiState { OFF, ON_UNVALIDATED, VALIDATED }

internal data class IosV3Battery(
    val level: Int,
    val charging: Boolean,
    val plugged: Boolean,
    val low: Boolean,
    val powerSave: Boolean,
    val status: Int
)

internal data class IosV3Sim(
    val slot: Int,
    val subId: Int,
    val level: Int,
    val service: IosV3Service,
    val dataSub: Boolean
)

internal data class IosV3Wifi(
    val level: Int,
    val state: IosV3WifiState
)

/**
 * One projected block. [revision] is owned by the source and is not part of the dedupe key.
 *
 * [noService] is true when there is no SIM row or every row is explicitly out of service; an unknown
 * row is not asserted to be out of service. [usesWifi] is the Q6 middle-slot choice: only a validated
 * Wi-Fi link replaces the mobile data label. [secondSim] is the second sorted row, if any.
 */
internal data class IosV3BlockState(
    val surface: IosV3Surface,
    val battery: IosV3Battery,
    val sims: List<IosV3Sim>,
    val wifi: IosV3Wifi,
    val dataLabel: String?,
    val airplane: Boolean,
    val tint: Int,
    val revision: Long = 0
) {
    val noService: Boolean
        get() = sims.isEmpty() || sims.all { it.service == IosV3Service.NO_SERVICE }

    val usesWifi: Boolean
        get() = wifi.state == IosV3WifiState.VALIDATED

    val secondSim: IosV3Sim?
        get() = sims.getOrNull(1)
}

/** One gateway read before projection. */
internal data class IosV3Raw(
    val battery: IosBatteryReading?,
    val powerSave: Boolean,
    val airplane: Boolean,
    val sims: List<IosV3RawSim>,
    val wifi: WifiSample?,
    val displayOverride: Int,
    val dataNetworkType: Int,
    val nrConnected: Boolean,
    val dataEnabled: Boolean,
    val tint: Int,
    /**
     * True when [sims] is a trustworthy read: the active subscription list was readable and either
     * has no subscriptions (a real, empty read) or every active subscription produced a sample. A
     * false value means the cellular read was incomplete, so the shared merge may carry the previous
     * rows/label instead of treating the empty/false values as genuine.
     */
    val simsComplete: Boolean = true,
    /**
     * The literal stock data-type label read from the bar (`LTE`, `LTE+`, `LTE-A`, `5G+` ...), when a
     * caller could read it. A stock label wins over the platform override (the R26 precedence), then
     * [IosDataLabelMapping] folds it onto `4G`/`4G+`; `null` keeps the platform-only rule.
     */
    val stockLabel: String? = null
)

/** One per-subscription cellular read; [slot] is 1-based, 0 when unknown. */
internal data class IosV3RawSim(
    val slot: Int,
    val subId: Int,
    val level: Int,
    val service: IosV3Service,
    val dataSub: Boolean
)

/**
 * Pure projection from Android reads to the shared block state.
 *
 * The data-label rule is the contract's, with no guessing: a readable stock label wins and is folded
 * by [IosDataLabelMapping] (`LTE`/`LTE_CA` -> `4G`, `LTE+`/`LTE-A` -> `4G+`); otherwise a
 * `TelephonyDisplayInfo` override adds `5G+` (`NR_ADVANCED`, `NR_NSA_MMWAVE`), `5G` (`NR_NSA`) or
 * `4G+` (`LTE_ADVANCED_PRO`); every other override falls back to
 * [SignalMapping.networkGeneration] and its `5G/4G/3G/2G -> 5G/4G/3G/E` mapping. Only labels the
 * artboard can draw are returned, so an unknown verdict is dropped rather than invented.
 */
internal object IosV3StateProjector {

    fun battery(raw: IosV3Raw, lowThreshold: Int): IosV3Battery {
        val reading = raw.battery
        val level = (reading?.level ?: 0).coerceIn(0, 100)
        val status = reading?.status ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val plugged = reading?.plugged ?: false
        // Design §1 line 55: charging stops at 100 %; a full or "plugged, not charging" broadcast is
        // not a charging state.
        val charging = plugged &&
            level < 100 &&
            status != BatteryManager.BATTERY_STATUS_NOT_CHARGING &&
            status != BatteryManager.BATTERY_STATUS_FULL
        return IosV3Battery(
            level = level,
            charging = charging,
            plugged = plugged,
            low = reading != null && level <= lowThreshold,
            powerSave = raw.powerSave,
            status = status
        )
    }

    fun wifi(sample: WifiSample?): IosV3Wifi {
        val state = when {
            sample == null || !sample.on -> IosV3WifiState.OFF
            sample.validated -> IosV3WifiState.VALIDATED
            else -> IosV3WifiState.ON_UNVALIDATED
        }
        return IosV3Wifi(level = sample?.dots?.coerceIn(0, 3) ?: 0, state = state)
    }

    fun sims(raw: IosV3Raw): List<IosV3Sim> = raw.sims
        .sortedBy { it.slot }
        .take(2)
        .map {
            IosV3Sim(
                slot = it.slot,
                subId = it.subId,
                level = it.level.coerceIn(0, 4),
                service = it.service,
                dataSub = it.dataSub
            )
        }

    fun dataLabel(raw: IosV3Raw): String? {
        val label = raw.stockLabel?.takeIf { it.isNotBlank() } ?: when (raw.displayOverride) {
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED,
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE -> "5G+"
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA -> "5G"
            // LTE Advanced Pro is the honest 4G+: the mapper folds it onto the drawn label.
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO -> "LTE-A"
            else -> when (
                SignalMapping.networkGeneration(
                    raw.dataNetworkType,
                    raw.nrConnected,
                    raw.dataEnabled
                )
            ) {
                "5G" -> "5G"
                "4G" -> "4G"
                "3G" -> "3G"
                "2G" -> "E"
                else -> null
            }
        }
        return IosDataLabelMapping.normalize(label)?.takeIf { IosGeometry.DataLabel.supports(it) }
    }

    fun project(raw: IosV3Raw, surface: IosV3Surface, lowThreshold: Int): IosV3BlockState =
        IosV3BlockState(
            surface = surface,
            battery = battery(raw, lowThreshold),
            sims = sims(raw),
            wifi = wifi(raw.wifi),
            dataLabel = dataLabel(raw),
            airplane = raw.airplane,
            tint = raw.tint
        )
}

/**
 * Plain-English descriptions for the block. Dual-SIM rows are named `SIM 1`/`SIM 2`; a subscription
 * id, IMSI, ICCID or Wi-Fi SSID is never spoken.
 */
internal object IosV3Accessibility {

    fun battery(state: IosV3BlockState): String {
        val battery = state.battery
        val text = StringBuilder("Battery ${battery.level} percent")
        when {
            battery.charging -> text.append(", charging")
            battery.powerSave -> text.append(", power saving")
            battery.low -> text.append(", low")
        }
        return text.toString()
    }

    fun wifi(state: IosV3BlockState): String = when (state.wifi.state) {
        IosV3WifiState.OFF -> "Wi-Fi off"
        IosV3WifiState.VALIDATED -> "Wi-Fi ${state.wifi.level} of 3 bars"
        IosV3WifiState.ON_UNVALIDATED -> "Wi-Fi ${state.wifi.level} of 3 bars, no internet"
    }

    fun cell(state: IosV3BlockState): String {
        if (state.sims.isEmpty()) {
            return if (state.airplane) "Airplane mode" else "No SIM"
        }
        return state.sims.joinToString(", ") { sim ->
            val name = if (sim.slot in 1..2) "SIM ${sim.slot}" else "SIM"
            when (sim.service) {
                IosV3Service.NO_SERVICE -> "$name, no service"
                IosV3Service.UNKNOWN -> "$name, service unknown"
                IosV3Service.IN_SERVICE -> "$name, ${sim.level} of 4 bars"
            }
        }
    }

    fun combined(state: IosV3BlockState, percentInside: Boolean): String {
        val parts = mutableListOf<String>()
        parts += cell(state)
        parts += if (state.usesWifi) wifi(state) else data(state)
        if (percentInside) {
            parts += battery(state)
        } else {
            parts += "${state.battery.level} percent"
            parts += batteryStatus(state)
        }
        return parts.filter { it.isNotEmpty() }.joinToString(", ")
    }

    private fun data(state: IosV3BlockState): String =
        state.dataLabel?.let { "Mobile data $it" } ?: "Mobile data"

    private fun batteryStatus(state: IosV3BlockState): String {
        val battery = state.battery
        return when {
            battery.charging -> "Battery, charging"
            battery.powerSave -> "Battery, power saving"
            battery.low -> "Battery, low"
            else -> "Battery"
        }
    }
}
