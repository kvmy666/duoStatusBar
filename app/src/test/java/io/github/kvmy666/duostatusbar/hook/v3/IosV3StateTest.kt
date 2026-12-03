package io.github.kvmy666.duostatusbar.hook.v3

import android.os.BatteryManager
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import io.github.kvmy666.duostatusbar.hook.IosBatteryReading
import io.github.kvmy666.duostatusbar.hook.IosMapping
import io.github.kvmy666.duostatusbar.hook.WifiSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure iOS v3 state projection.
 *
 * Fixtures come from real report dumps:
 * - CPH2747 charging: `.pm/evidence/u1129/duo-report-20261128-022310/diagnostics.txt:1538`
 *   (`level=6 charging=true`; the 100 fixture is the contract's CPH2747 sample).
 * - SM-A075F low: `.pm/evidence/u1130/duo-report-20261129-194635/diagnostics.txt:3167`
 *   (`level=23 charging=false`; low only when the caller's threshold is 25).
 * - Two SIMs: `.pm/evidence/u1130/duo-report-20261130-082846/diagnostics.txt:1264-1266`
 *   (`subs=[1, 2]`, slots 0/1, dots 4/3).
 * - Wi-Fi validated: `.pm/evidence/u1130/duo-report-20261130-153728/diagnostics.txt:814`
 *   (`validated=true dots=3`).
 * - Airplane: `.pm/evidence/u1130/duo-report-20261130-175415/diagnostics.txt:1709`
 *   (`airplane=true`).
 */
class IosV3StateTest {

    private fun raw(
        battery: IosBatteryReading? = IosBatteryReading(
            level = 100,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_CHARGING
        ),
        powerSave: Boolean = false,
        airplane: Boolean = false,
        sims: List<IosV3RawSim> = emptyList(),
        wifi: WifiSample? = null,
        displayOverride: Int = 0,
        dataNetworkType: Int = TelephonyManager.NETWORK_TYPE_UNKNOWN,
        nrConnected: Boolean = false,
        dataEnabled: Boolean = true,
        tint: Int = 0xFF000000.toInt(),
        stockLabel: String? = null
    ): IosV3Raw = IosV3Raw(
        battery = battery,
        powerSave = powerSave,
        airplane = airplane,
        sims = sims,
        wifi = wifi,
        displayOverride = displayOverride,
        dataNetworkType = dataNetworkType,
        nrConnected = nrConnected,
        dataEnabled = dataEnabled,
        tint = tint,
        stockLabel = stockLabel
    )

    private fun project(raw: IosV3Raw): IosV3BlockState =
        IosV3StateProjector.project(raw, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD)

    @Test
    fun `plugged at 100 is full, not charging`() {
        // Design §1 line 55: bolt + green only below 100 %; no bolt at full.
        val battery = IosV3StateProjector.battery(raw(), IosMapping.FALLBACK_LOW_THRESHOLD)
        assertEquals(100, battery.level)
        assertFalse(battery.charging)
        assertTrue(battery.plugged)
        assertFalse(battery.low)
        assertFalse(battery.powerSave)
        assertEquals(BatteryManager.BATTERY_STATUS_CHARGING, battery.status)
    }

    @Test
    fun `plugged and charging below 100 is charging`() {
        // `.pm/evidence/u1129/.../diagnostics.txt:1538` (`level=6 charging=true`).
        val reading = IosBatteryReading(
            level = 6,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_CHARGING
        )
        val battery = IosV3StateProjector.battery(raw(battery = reading), IosMapping.FALLBACK_LOW_THRESHOLD)
        assertTrue(battery.charging)
        assertTrue(battery.plugged)
    }

    @Test
    fun `plugged but not charging below 100 is not charging`() {
        val reading = IosBatteryReading(
            level = 50,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_NOT_CHARGING
        )
        val battery = IosV3StateProjector.battery(raw(battery = reading), IosMapping.FALLBACK_LOW_THRESHOLD)
        assertFalse(battery.charging)
        assertTrue(battery.plugged)
    }

    @Test
    fun `plugged full status below 100 is not charging`() {
        val reading = IosBatteryReading(
            level = 99,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_FULL
        )
        val battery = IosV3StateProjector.battery(raw(battery = reading), IosMapping.FALLBACK_LOW_THRESHOLD)
        assertFalse(battery.charging)
        assertTrue(battery.plugged)
    }

    @Test
    fun `A075F level 23 is low at a 25 percent threshold`() {
        // `.pm/evidence/u1130/duo-report-20261129-194635/diagnostics.txt:3167` level=23 charging=false.
        val reading = IosBatteryReading(
            level = 23,
            plugged = false,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING
        )
        val battery = IosV3StateProjector.battery(raw(battery = reading), 25)
        assertEquals(23, battery.level)
        assertTrue(battery.low)
        assertFalse(battery.charging)
        assertEquals(
            "Battery 23 percent, low",
            IosV3Accessibility.battery(
                IosV3StateProjector.project(raw(battery = reading), IosV3Surface.HOME, 25)
            )
        )
    }

    @Test
    fun `fallback low threshold boundary is inclusive`() {
        fun level(value: Int) = IosV3StateProjector.battery(
            raw(battery = IosBatteryReading(value, false, BatteryManager.BATTERY_STATUS_DISCHARGING)),
            IosMapping.FALLBACK_LOW_THRESHOLD
        ).low
        assertTrue(level(IosMapping.FALLBACK_LOW_THRESHOLD))
        assertFalse(level(IosMapping.FALLBACK_LOW_THRESHOLD + 1))
    }

    @Test
    fun `two SIMs are sorted by slot, capped at two, data sub preserved`() {
        // `.pm/evidence/u1130/duo-report-20261130-082846/diagnostics.txt:1264-1266`.
        val state = project(
            raw(
                sims = listOf(
                    IosV3RawSim(slot = 2, subId = 202, level = 3, service = IosV3Service.IN_SERVICE, dataSub = false),
                    IosV3RawSim(slot = 1, subId = 101, level = 4, service = IosV3Service.IN_SERVICE, dataSub = true),
                    IosV3RawSim(slot = 3, subId = 303, level = 2, service = IosV3Service.IN_SERVICE, dataSub = false)
                )
            )
        )
        assertEquals(listOf(1, 2), state.sims.map { it.slot })
        assertEquals(2, state.sims.size)
        assertEquals(101, state.sims.first { it.dataSub }.subId)
        assertEquals(2, state.secondSim?.slot)
        assertFalse(state.noService)
    }

    @Test
    fun `validated Wi-Fi wins the middle slot`() {
        // `.pm/evidence/u1130/duo-report-20261130-153728/diagnostics.txt:814` validated=true dots=3.
        val sample = WifiSample(
            rssi = -55,
            calc5 = 4,
            stockBars = 4,
            dots = 3,
            on = true,
            active = true,
            validated = true,
            source = "active"
        )
        val state = project(raw(wifi = sample))
        assertEquals(IosV3WifiState.VALIDATED, state.wifi.state)
        assertEquals(3, state.wifi.level)
        assertTrue(state.usesWifi)
        assertEquals("Wi-Fi 3 of 3 bars", IosV3Accessibility.wifi(state))
    }

    @Test
    fun `unvalidated Wi-Fi is not the data path`() {
        val sample = WifiSample(
            rssi = -80,
            calc5 = 1,
            stockBars = 2,
            dots = 1,
            on = true,
            active = true,
            validated = false,
            source = "active"
        )
        val state = project(raw(wifi = sample))
        assertEquals(IosV3WifiState.ON_UNVALIDATED, state.wifi.state)
        assertFalse(state.usesWifi)
        assertTrue(IosV3Accessibility.wifi(state).contains("no internet"))
    }

    @Test
    fun `Wi-Fi off maps to OFF and zero bars`() {
        val sample = WifiSample(
            rssi = -127,
            calc5 = 0,
            stockBars = 0,
            dots = 0,
            on = false,
            active = false,
            validated = false,
            source = "off"
        )
        val state = project(raw(wifi = sample))
        assertEquals(IosV3WifiState.OFF, state.wifi.state)
        assertEquals(0, state.wifi.level)
        assertEquals("Wi-Fi off", IosV3Accessibility.wifi(state))
    }

    @Test
    fun `airplane is no service even with no SIM rows`() {
        // `.pm/evidence/u1130/duo-report-20261130-175415/diagnostics.txt:1709` airplane=true.
        val state = project(raw(airplane = true, sims = emptyList()))
        assertTrue(state.noService)
        assertEquals("Airplane mode", IosV3Accessibility.cell(state))
    }

    @Test
    fun `an explicit no-service SIM row is no service`() {
        val state = project(
            raw(
                sims = listOf(
                    IosV3RawSim(slot = 1, subId = 1, level = 0, service = IosV3Service.NO_SERVICE, dataSub = true)
                )
            )
        )
        assertTrue(state.noService)
        assertEquals("SIM 1, no service", IosV3Accessibility.cell(state))
    }

    @Test
    fun `display override adds only 5G plus and 5G`() {
        assertEquals(
            "5G+",
            IosV3StateProjector.dataLabel(raw(displayOverride = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED))
        )
        assertEquals(
            "5G+",
            IosV3StateProjector.dataLabel(raw(displayOverride = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE))
        )
        assertEquals(
            "5G",
            IosV3StateProjector.dataLabel(raw(displayOverride = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA))
        )
    }

    @Test
    fun `other overrides fall back to the network type and never invent LTE plus`() {
        assertEquals(
            "4G",
            IosV3StateProjector.dataLabel(
                raw(
                    displayOverride = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA,
                    dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE
                )
            )
        )
        assertEquals(
            "4G",
            IosV3StateProjector.dataLabel(raw(dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE))
        )
        assertEquals(
            "5G",
            IosV3StateProjector.dataLabel(
                raw(dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE, nrConnected = true)
            )
        )
        assertEquals(
            "E",
            IosV3StateProjector.dataLabel(raw(dataNetworkType = TelephonyManager.NETWORK_TYPE_EDGE))
        )
        assertNull(
            IosV3StateProjector.dataLabel(raw(dataNetworkType = TelephonyManager.NETWORK_TYPE_UNKNOWN))
        )
        assertNull(
            IosV3StateProjector.dataLabel(
                raw(dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE, dataEnabled = false)
            )
        )
    }

    @Test
    fun `a literal stock LTE label is normalized to 4G`() {
        assertEquals("4G", IosV3StateProjector.dataLabel(raw(stockLabel = "LTE")))
        assertEquals("4G", IosV3StateProjector.dataLabel(raw(stockLabel = "lte")))
        assertEquals("4G", IosV3StateProjector.dataLabel(raw(stockLabel = "LTE_CA")))
    }

    @Test
    fun `a literal stock LTE plus or advanced label is normalized to 4G plus`() {
        assertEquals("4G+", IosV3StateProjector.dataLabel(raw(stockLabel = "LTE+")))
        assertEquals("4G+", IosV3StateProjector.dataLabel(raw(stockLabel = "LTE-A")))
    }

    @Test
    fun `an LTE advanced pro override is drawn as 4G plus`() {
        assertEquals(
            "4G+",
            IosV3StateProjector.dataLabel(
                raw(displayOverride = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO)
            )
        )
    }

    @Test
    fun `the stock label wins over the platform override and is still normalized`() {
        assertEquals(
            "4G",
            IosV3StateProjector.dataLabel(
                raw(
                    stockLabel = "LTE",
                    displayOverride = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA
                )
            )
        )
    }

    @Test
    fun `accessibility names SIM 1 and SIM 2 but never an identifier`() {
        val state = project(
            raw(
                sims = listOf(
                    IosV3RawSim(
                        slot = 1,
                        subId = 890141032,
                        level = 4,
                        service = IosV3Service.IN_SERVICE,
                        dataSub = true
                    ),
                    IosV3RawSim(slot = 2, subId = 202, level = 3, service = IosV3Service.IN_SERVICE, dataSub = false)
                )
            )
        )
        val cell = IosV3Accessibility.cell(state)
        assertTrue(cell.contains("SIM 1"))
        assertTrue(cell.contains("SIM 2"))
        assertFalse(cell.contains("890141"))
        assertFalse(cell.contains("IMSI"))
        assertFalse(cell.contains("ICCID"))
        assertFalse(cell.contains("SSID"))
    }

    @Test
    fun `combined announces percentage once, inside or outside`() {
        val state = project(
            raw(
                wifi = WifiSample(-55, 4, 4, 3, on = true, active = true, validated = true, source = "active")
            )
        )
        val inside = IosV3Accessibility.combined(state, percentInside = true)
        val outside = IosV3Accessibility.combined(state, percentInside = false)
        assertTrue(inside.contains("Battery 100 percent"))
        assertEquals(1, Regex("100 percent").findAll(inside).count())
        assertTrue(outside.contains("100 percent"))
        assertFalse(outside.contains("Battery 100 percent"))
        assertEquals(1, Regex("100 percent").findAll(outside).count())
    }
}
