package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsApplyDecisionTest {

    @Test
    fun `on with no element enables`() {
        assertEquals(
            SettingsApplyAction.ENABLE,
            settingsApplyAction(
                stage = DuoGuard.RIVE,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = false,
                iosLive = false
            )
        )
    }

    @Test
    fun `ios live with no duo element enables the duo side`() {
        // BUG D: the caller used to pass hasElement = (duo element || iosLive), so a switch back to
        // Duo while an iOS host was live read as REFRESH and only poked the null monitor. With the
        // iOS host excluded from hasElement, the pure decision is ENABLE (DuoHook.kt call site).
        assertEquals(
            SettingsApplyAction.ENABLE,
            settingsApplyAction(
                stage = DuoGuard.RIVE,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = false,
                iosLive = false
            )
        )
    }

    @Test
    fun `on with an element refreshes`() {
        assertEquals(
            SettingsApplyAction.REFRESH,
            settingsApplyAction(
                stage = DuoGuard.RIVE,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false
            )
        )
    }

    @Test
    fun `icons only with an element refreshes`() {
        assertEquals(
            SettingsApplyAction.REFRESH,
            settingsApplyAction(
                stage = DuoGuard.ICONS_ONLY,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false
            )
        )
    }

    @Test
    fun `a real off tears the element down`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false
            )
        )
    }

    @Test
    fun `off from an unreachable provider keeps the element`() {
        assertEquals(
            SettingsApplyAction.KEEP_UNREACHABLE,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false
            )
        )
    }

    @Test
    fun `off from an unreachable provider with no element waits and re-reads`() {
        assertEquals(
            SettingsApplyAction.WAIT_UNREACHABLE,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = false,
                hasElement = false,
                iosLive = false
            )
        )
    }

    @Test
    fun `off served by the bridge with no element tears down`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = true,
                hasElement = false,
                iosLive = false
            )
        )
    }

    @Test
    fun `the adb kill switch with no element tears down`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = true,
                providerUnreachable = true,
                servedFromBridge = false,
                hasElement = false,
                iosLive = false
            )
        )
    }

    @Test
    fun `a late stage two with no element enables even when the provider was unreachable`() {
        // The measured late-enable path: the provider stayed unreachable, then a bridge push carried the
        // real stage. The bridge answer is authoritative, so the module must enable instead of waiting.
        assertEquals(
            SettingsApplyAction.ENABLE,
            settingsApplyAction(
                stage = DuoGuard.RIVE,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = true,
                hasElement = false,
                iosLive = false
            )
        )
    }

    @Test
    fun `a late reachable stage two with no element enables`() {
        assertEquals(
            SettingsApplyAction.ENABLE,
            settingsApplyAction(
                stage = DuoGuard.RIVE,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = false,
                iosLive = false
            )
        )
    }

    @Test
    fun `the adb kill switch is authoritative even when unreachable`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = true,
                providerUnreachable = true,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false
            )
        )
    }

    @Test
    fun `off served by the bridge tears the element down`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = true,
                hasElement = true,
                iosLive = false
            )
        )
    }

    @Test
    fun `off from an unreachable provider keeps a live ios bar`() {
        // C11 regression: with a live iOS v2 owner and an unreachable provider, hasElement is false
        // (BUG D keeps the Duo element separate) but the iOS bar must not be torn down.
        assertEquals(
            SettingsApplyAction.KEEP_UNREACHABLE,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = false,
                hasElement = false,
                iosLive = true
            )
        )
    }

    @Test
    fun `reachable rive with a live ios bar still enables the duo side`() {
        // D1 preserved: iosLive must not leak into the REFRESH/ENABLE branch; only hasElement does.
        assertEquals(
            SettingsApplyAction.ENABLE,
            settingsApplyAction(
                stage = DuoGuard.RIVE,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = false,
                iosLive = true
            )
        )
    }

    @Test
    fun `a real off still tears a live ios bar down`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = false,
                iosLive = true
            )
        )
    }

    @Test
    fun `the adb kill switch still tears a live ios bar down`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = true,
                providerUnreachable = true,
                servedFromBridge = false,
                hasElement = false,
                iosLive = true
            )
        )
    }

    @Test
    fun `a bridge-served off still tears a live ios bar down`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = true,
                hasElement = false,
                iosLive = true
            )
        )
    }

    // ---------------------------------------------------------------- R27: authoritative OFF only

    @Test
    fun `a non-authoritative off with a live element keeps it`() {
        // LAST_GOOD/NONE/REJECTED may carry stage OFF; none of them is an answer that may tear down.
        assertEquals(
            SettingsApplyAction.KEEP_UNREACHABLE,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false,
                authoritative = false
            )
        )
    }

    @Test
    fun `a non-authoritative off with no element waits`() {
        assertEquals(
            SettingsApplyAction.WAIT_UNREACHABLE,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = false,
                iosLive = false,
                authoritative = false
            )
        )
    }

    @Test
    fun `a last-good stage never tears down`() {
        assertEquals(
            SettingsApplyAction.REFRESH,
            settingsApplyAction(
                stage = DuoGuard.RIVE,
                stageFromAdbOverride = false,
                providerUnreachable = true,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false,
                authoritative = false
            )
        )
    }

    @Test
    fun `an authoritative off still tears down with the same flags`() {
        assertEquals(
            SettingsApplyAction.TEARDOWN,
            settingsApplyAction(
                stage = DuoGuard.OFF,
                stageFromAdbOverride = false,
                providerUnreachable = false,
                servedFromBridge = false,
                hasElement = true,
                iosLive = false,
                authoritative = true
            )
        )
    }

    // R29: the v3 beta branch runs on every live settings tick. A drag that arrives before any V2
    // owner exists must not tear V2 down or reset its route; only a live owner or a V2 route does.
    @Test
    fun `the v3 beta branch tears v2 down only when it was live or routed`() {
        assertFalse(tearDownV2ForV3(iosLive = false, route = IosRoute.NONE))
        assertTrue(tearDownV2ForV3(iosLive = true, route = IosRoute.NONE))
        assertTrue(tearDownV2ForV3(iosLive = false, route = IosRoute.V2))
        assertTrue(tearDownV2ForV3(iosLive = true, route = IosRoute.V2))
    }
}
