package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The measured boot/late-enable transitions encoded as pure decisions.
 *
 * Each test names the field report and the uptime timestamps from its log: the module read `stage 0`
 * while the provider was unreachable, and a later authoritative read enabled it. The control report
 * (20261130-122727) had a real off first, so its late enable proves the live path still works; the
 * 20261130-174618 report shows an unsupported iOS request leaving Duo owning the bar with the sample
 * taken before the attach.
 */
class LateEnableSequenceTest {

    /** Boot gate at the measured `stage 0`/unreachable read, then the measured late stage-2 read. */
    private fun assertUnreachableBootThenLateStageTwo() {
        val gate = bootGate(
            duoRuntime = false,
            iosRuntime = false,
            otherOrientationEnabled = false,
            providerUnreachable = true,
            stageFromAdbOverride = false,
            servedFromBridge = false
        )
        assertEquals(BootGate.WAIT_REREAD, gate)

        val action = settingsApplyAction(
            stage = DuoGuard.RIVE,
            stageFromAdbOverride = false,
            providerUnreachable = true,
            servedFromBridge = false,
            hasElement = false,
            iosLive = false
        )
        assertEquals(SettingsApplyAction.ENABLE, action)

        val lateGate = bootGate(
            duoRuntime = true,
            iosRuntime = false,
            otherOrientationEnabled = false,
            providerUnreachable = true,
            stageFromAdbOverride = false,
            servedFromBridge = false
        )
        assertEquals(BootGate.PROCEED, lateGate)
    }

    @Test
    fun `20261130-201205 gate 1796040492019 waits, late stage 2 at 1796040725719 enables`() {
        // No attach had happened before the log ended.
        assertUnreachableBootThenLateStageTwo()
    }

    @Test
    fun `20261129-200423 gate 1796000614725 waits, stage 2 at 1796000658779 enables`() {
        assertUnreachableBootThenLateStageTwo()
    }

    @Test
    fun `20261130-094828 gate 1796024810974 waits, stage 2 at 1796024896377 enables`() {
        assertUnreachableBootThenLateStageTwo()
    }

    @Test
    fun `20261130-104835 gate 1796005634234 waits, stage 2 at 1796006915415 enables`() {
        assertUnreachableBootThenLateStageTwo()
    }

    @Test
    fun `20261130-122727 real-off 1796021570653 latches, late enable 1796021692925 proceeds`() {
        // Control: a provider-answered off is authoritative, and the later enable still attaches
        // (attach 1796021695646) through the live path.
        val off = settingsApplyAction(
            stage = DuoGuard.OFF,
            stageFromAdbOverride = false,
            providerUnreachable = false,
            servedFromBridge = false,
            hasElement = false,
            iosLive = false
        )
        assertEquals(SettingsApplyAction.TEARDOWN, off)
        assertEquals(
            BootGate.LATCHED_OFF,
            bootGate(
                duoRuntime = false,
                iosRuntime = false,
                otherOrientationEnabled = false,
                providerUnreachable = false,
                stageFromAdbOverride = false,
                servedFromBridge = false
            )
        )

        val enabled = settingsApplyAction(
            stage = DuoGuard.RIVE,
            stageFromAdbOverride = false,
            providerUnreachable = false,
            servedFromBridge = false,
            hasElement = false,
            iosLive = false
        )
        assertEquals(SettingsApplyAction.ENABLE, enabled)
        assertEquals(
            BootGate.PROCEED,
            bootGate(
                duoRuntime = true,
                iosRuntime = false,
                otherOrientationEnabled = false,
                providerUnreachable = false,
                stageFromAdbOverride = false,
                servedFromBridge = false
            )
        )
    }

    @Test
    fun `20261130-174618 stage 2 1796042763391, unsupported ios sample 1796042765486 keeps Duo`() {
        // The sample (1796042765486) preceded the attach (1796042767068); the selected iOS mode is
        // unsupported, so Duo must still own the bar and the gate must proceed.
        val selectedButUnsupported = ModuleSettings.DEFAULT.copy(enabled = false, iosMode = true)
        val features = featureSetFor(
            selectedButUnsupported,
            adbOverride = null,
            iosDrawingReady = false,
            otherOrientationEnabled = false
        )
        assertEquals(BarOwner.DUO, features.owner)

        val gate = bootGate(
            duoRuntime = features.duoRuntime,
            iosRuntime = features.iosRuntime,
            otherOrientationEnabled = false,
            providerUnreachable = false,
            stageFromAdbOverride = false,
            servedFromBridge = false
        )
        assertEquals(BootGate.PROCEED, gate)
    }
}
