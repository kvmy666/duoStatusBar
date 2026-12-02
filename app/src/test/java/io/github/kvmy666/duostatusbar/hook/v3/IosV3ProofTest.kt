package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R30 fix 2: the attach proof is strict. Unproven work is `pending`, never `failed` and never `ok`;
 * only a settled, attached, measured block with a clean hide pass is `ok`.
 */
class IosV3ProofTest {

    @Test
    fun `an unmeasured block is pending not failed and never works`() {
        val verdict = IosV3Proof.verdict(attached = true, measured = false, hideFailures = emptyList())

        assertEquals("pending:unmeasured", verdict)
        assertFalse("unproven work is not a failure", verdict.startsWith("failed"))
        assertFalse("unproven work is never success", verdict == "ok")
    }

    @Test
    fun `only a settled measured clean proof is ok`() {
        assertEquals("ok", IosV3Proof.verdict(attached = true, measured = true, hideFailures = emptyList()))
        assertFalse(
            "an unattached block is failed",
            IosV3Proof.verdict(attached = false, measured = true, hideFailures = emptyList()) == "ok"
        )
        assertFalse(
            "a hide failure is failed",
            IosV3Proof.verdict(
                attached = true,
                measured = true,
                hideFailures = listOf("wifi:width_unchanged")
            ) == "ok"
        )
    }

    @Test
    fun `a strict works statistic accepts only the settled ok`() {
        // Mirrors the report rule: a count of `works` must never include pending/failed/unavailable.
        fun strictWorks(verdict: String): Boolean = verdict == "ok"

        assertTrue(strictWorks(IosV3Proof.verdict(true, true, emptyList())))
        assertFalse(strictWorks(IosV3Proof.verdict(true, false, emptyList())))
        assertFalse(strictWorks(IosV3Proof.verdict(false, false, emptyList())))
        assertFalse(strictWorks(IosV3Proof.verdict(true, true, listOf("wifi:width_unchanged"))))
        assertFalse(strictWorks("unavailable"))
    }

    @Test
    fun `the proof line carries the pending verdict`() {
        val proof = IosV3ProofData(
            surface = IosV3Surface.HOME,
            rowClass = "PhoneStatusBarView",
            batteryClass = "BatteryMeterView",
            batteryId = "battery",
            index = 3,
            attachRoute = "anchor",
            attachReason = "attached",
            hideRoutes = mapOf("battery" to "hold"),
            hideFailures = emptyList(),
            tintSource = "seed",
            capsuleFollow = "parent",
            reasserts = 0,
            verdict = IosV3Proof.verdict(true, false, emptyList())
        )

        val line = IosV3Proof.line(proof)
        assertTrue(line, line.contains("verdict=pending:unmeasured"))
        assertFalse(line, line.contains("verdict=failed"))
        assertFalse(line, line.contains("verdict=ok"))
    }
}
