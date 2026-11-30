package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The boot gate must never turn an unreachable provider into an authoritative off. The measured boot
 * failures read `stage 0` while the provider was unreachable and then latched the module off; the gate
 * waits and re-reads instead, and only an authoritative answer (provider, bridge or adb override) off
 * latches.
 */
class BootGateTest {

    private fun gate(
        duoRuntime: Boolean = false,
        iosRuntime: Boolean = false,
        otherOrientationEnabled: Boolean = false,
        providerUnreachable: Boolean = false,
        stageFromAdbOverride: Boolean = false,
        servedFromBridge: Boolean = false
    ): BootGate = bootGate(
        duoRuntime,
        iosRuntime,
        otherOrientationEnabled,
        providerUnreachable,
        stageFromAdbOverride,
        servedFromBridge
    )

    @Test
    fun `unreachable stage zero with no owner waits and re-reads`() {
        assertEquals(BootGate.WAIT_REREAD, gate(providerUnreachable = true))
    }

    @Test
    fun `a provider-answered off latches off`() {
        assertEquals(BootGate.LATCHED_OFF, gate())
    }

    @Test
    fun `a bridge off latches off`() {
        assertEquals(
            BootGate.LATCHED_OFF,
            gate(providerUnreachable = true, servedFromBridge = true)
        )
    }

    @Test
    fun `an adb override of zero latches off`() {
        assertEquals(
            BootGate.LATCHED_OFF,
            gate(providerUnreachable = true, stageFromAdbOverride = true)
        )
    }

    @Test
    fun `a duo runtime proceeds`() {
        assertEquals(BootGate.PROCEED, gate(duoRuntime = true))
    }

    @Test
    fun `the other orientation being on proceeds`() {
        assertEquals(BootGate.PROCEED, gate(otherOrientationEnabled = true))
    }

    @Test
    fun `the other orientation being on proceeds even while the provider is unreachable`() {
        assertEquals(
            BootGate.PROCEED,
            gate(otherOrientationEnabled = true, providerUnreachable = true)
        )
    }

    @Test
    fun `an ios runtime proceeds`() {
        assertEquals(BootGate.PROCEED, gate(iosRuntime = true))
    }
}
