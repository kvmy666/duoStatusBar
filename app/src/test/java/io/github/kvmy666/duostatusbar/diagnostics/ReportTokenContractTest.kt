package io.github.kvmy666.duostatusbar.diagnostics

import io.github.kvmy666.duostatusbar.hook.diag.HostFacts
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Proof
import io.github.kvmy666.duostatusbar.hook.v3.IosV3ProofData
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R41 token contract: the report parser consumes these exact field tokens. This test renders the real
 * production formatters and extracts each field the same way the parser does, so renaming a token (for
 * example `seat=` to `size=`) fails here instead of silently emptying a field in a future report.
 */
class ReportTokenContractTest {

    /** The same `name=value` extraction the report/surface parsers use (a single non-space token). */
    private fun value(line: String, name: String): String? =
        Regex("""\b${Regex.escape(name)}=([^\s]+)""").find(line)?.groupValues?.getOrNull(1)

    @Test
    fun `duo row line keeps the parsed tokens`() {
        val line = HostFacts.rowLine(
            surface = "home",
            host = null,
            seatWidth = 49,
            seatHeight = 63,
            drawCalls = 7,
            container = null
        )

        assertTrue("the row prefix is part of the contract: $line", line.startsWith("duo row: "))
        assertEquals("surface token", "home", value(line, "surface"))
        assertEquals("host token", "-", value(line, "host"))
        assertEquals("seat token", "49x63", value(line, "seat"))
        assertEquals("draw token", "7", value(line, "draw"))

        // Every token the parser reads is present with a non-empty value, not just equal by accident.
        listOf("surface", "host", "seat", "draw").forEach { name ->
            assertTrue(
                "the `$name=` token must exist for the report parser: $line",
                Regex("""\b${Regex.escape(name)}=[^\s]+""").containsMatchIn(line)
            )
        }
    }

    @Test
    fun `v3 attach line keeps surface row and verdict tokens`() {
        val data = IosV3ProofData(
            surface = IosV3Surface.HOME,
            rowClass = "FrameLayout",
            batteryClass = "BatteryMeterView",
            batteryId = "battery",
            index = 2,
            attachRoute = "view",
            attachReason = "attached",
            hideRoutes = mapOf("battery" to "hold"),
            hideFailures = emptyList(),
            tintSource = "seed",
            capsuleFollow = "yes",
            reasserts = 0,
            verdict = "ok"
        )
        val line = IosV3Proof.line(data)

        assertTrue("the attach prefix is part of the contract: $line", line.startsWith("v3 attach: "))
        assertEquals("surface token", "home", value(line, "surface"))
        assertEquals("row token", "FrameLayout", value(line, "row"))
        assertEquals("verdict token", "ok", value(line, "verdict"))

        listOf("surface", "row", "verdict").forEach { name ->
            assertTrue(
                "the `$name=` token must exist for the report parser: $line",
                Regex("""\b${Regex.escape(name)}=[^\s]+""").containsMatchIn(line)
            )
        }
    }
}
