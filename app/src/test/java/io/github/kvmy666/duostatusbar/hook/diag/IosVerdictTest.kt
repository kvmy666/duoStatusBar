package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The strict device verdict (design §13.1, lane brief D2/D13). `works` must never be reachable unless
 * every v3 proof passed; the cases below mutate exactly one fact at a time so a regression shows as the
 * first broken rule rather than a broad "not works". The retired V2 route has no evaluator.
 */
class IosVerdictTest {

    private fun baseV3(): IosVerdictFacts = IosVerdictFacts(
        family = "samsung",
        route = "v3",
        iosRequested = true,
        supportedFamily = true,
        moduleLoaded = true,
        surfaces = mapOf("home" to "ok", "keyguard" to "ok", "shade" to "ok", "qs" to "na"),
        hide = "proven",
        pieces = listOf(
            IosPieceFact("wifi", 3, 3, true, false, 0, 0),
            IosPieceFact("cell", 2, 2, true, false, 0, 0),
            IosPieceFact("label", 1, 1, true, false, 0, 0),
            IosPieceFact("battery", 1, 1, true, true, 2, 0)
        ),
        doubled = emptyList(),
        blanks = emptyList(),
        readers = IosReadersFact("live", "live", "live", "stock", 2),
        tint = "ok",
        reason = "none"
    )

    private fun withPiece(facts: IosVerdictFacts, name: String, piece: IosPieceFact): IosVerdictFacts =
        facts.copy(pieces = facts.pieces.map { if (it.piece == name) piece else it })

    // ---- route gates ------------------------------------------------------------------------------

    @Test
    fun `an unsupported family is unsupported and never works`() {
        val result = IosVerdict.evaluate(baseV3().copy(supportedFamily = false))
        assertEquals("unsupported", result.device)
        assertEquals("unsupported_family", result.reason)
    }

    @Test
    fun `ios off is a strict not applicable verdict`() {
        val result = IosVerdict.evaluate(baseV3().copy(iosRequested = false))
        assertEquals("n/a", result.device)
        assertEquals("not_observed", result.reason)
        assertTrue("route must be n/a: ${result.line}", result.line.contains("route=n/a"))
        assertTrue("hide must be n/a: ${result.line}", result.line.contains("hide=n/a"))
        assertTrue("surfaces must be n/a: ${result.line}", result.line.contains("surfaces=home:na,keyguard:na,shade:na,qs:na"))
        assertFalse("a Duo-mode verdict must not claim hide failed: ${result.line}", result.line.contains("hide=failed"))
        assertFalse("a Duo-mode verdict must not claim no_evidence: ${result.line}", result.line.contains("device=no_evidence"))
    }

    @Test
    fun `no module load is no evidence`() {
        val result = IosVerdict.evaluate(baseV3().copy(moduleLoaded = false))
        assertEquals("no_evidence", result.device)
        assertEquals("no_evidence", result.reason)
    }

    @Test
    fun `ios off wins over an unloaded module and is never no evidence`() {
        val result = IosVerdict.evaluate(
            baseV3().copy(iosRequested = false, moduleLoaded = false)
        )
        assertEquals("n/a", result.device)
        assertEquals("not_observed", result.reason)
        assertTrue("route must be n/a: ${result.line}", result.line.contains("route=n/a"))
        assertFalse("a Duo pre-load dump must not claim no_evidence: ${result.line}",
            result.line.contains("device=no_evidence"))
    }

    @Test
    fun `a supported route that is none is degraded source unavailable`() {
        val result = IosVerdict.evaluate(baseV3().copy(route = "none"))
        assertEquals("degraded", result.device)
        assertEquals("source_unavailable", result.reason)
    }

    @Test
    fun `a legacy v2 dump is degraded and never fabricated as works`() {
        val result = IosVerdict.evaluate(baseV3().copy(route = "v2"))
        assertEquals("degraded", result.device)
        assertEquals("source_unavailable", result.reason)
    }

    // ---- V3 ---------------------------------------------------------------------------------------

    @Test
    fun `v3 is works only when every measured surface and proof passes`() {
        val result = IosVerdict.evaluate(baseV3())
        assertEquals("works", result.device)
        assertEquals("none", result.reason)
    }

    @Test
    fun `v3 with a shared-node surface is degraded unmeasured and never broken`() {
        // R37-AOSP B4: home/keyguard refused `node_shared` (owned by the shared shade/QS host). The
        // expected outcome is unmeasured, never `broken`/`proof_failed`; the host-owned battery piece
        // still satisfies the battery contract.
        val facts = baseV3().copy(
            surfaces = mapOf(
                "home" to "unmeasured",
                "keyguard" to "unmeasured",
                "shade" to "ok",
                "qs" to "ok"
            )
        )
        val result = IosVerdict.evaluate(facts)
        assertEquals("degraded", result.device)
        assertEquals("surface_unmeasured", result.reason)
        assertFalse("a shared node is not a failed proof: ${result.line}",
            result.line.contains("device=broken"))
    }

    @Test
    fun `v3 works when every surface is ok with a host-owned battery`() {
        val facts = baseV3().copy(
            surfaces = mapOf(
                "home" to "ok",
                "keyguard" to "ok",
                "shade" to "ok",
                "qs" to "ok"
            )
        )
        val result = IosVerdict.evaluate(facts)
        assertEquals("works", result.device)
        assertEquals("none", result.reason)
    }

    @Test
    fun `v3 with an unmeasured keyguard is degraded`() {
        val facts = baseV3().copy(
            surfaces = mapOf("home" to "ok", "keyguard" to "unmeasured", "shade" to "ok", "qs" to "na")
        )
        val result = IosVerdict.evaluate(facts)
        assertEquals("degraded", result.device)
        assertEquals("surface_unmeasured", result.reason)
    }

    @Test
    fun `v3 with no captured tint is degraded`() {
        val result = IosVerdict.evaluate(baseV3().copy(tint = "missing"))
        assertEquals("degraded", result.device)
        assertEquals("tint_missing", result.reason)
    }

    @Test
    fun `v3 with a doubled piece is broken`() {
        val result = IosVerdict.evaluate(baseV3().copy(doubled = listOf("cell")))
        assertEquals("broken", result.device)
        assertEquals("duplicate", result.reason)
    }

    @Test
    fun `v3 with a stock piece is degraded`() {
        val facts = withPiece(baseV3(), "cell", IosPieceFact("cell", 0, 1, false, false, 0, 0))
        val result = IosVerdict.evaluate(facts)
        assertEquals("degraded", result.device)
        assertEquals("stock_unreadable", result.reason)
    }

    @Test
    fun `v3 with an absent label and a none label reader is still works`() {
        val facts = withPiece(
            baseV3().copy(readers = IosReadersFact("live", "live", "live", "none", 2)),
            "label",
            IosPieceFact("label", 0, 1, false, false, 0, 0)
        )
        val result = IosVerdict.evaluate(facts)
        assertEquals("works", result.device)
        assertEquals("none", result.reason)
    }

    @Test
    fun `v3 with a stale core reader is degraded`() {
        val facts = baseV3().copy(readers = IosReadersFact("stale", "live", "live", "stock", 2))
        val result = IosVerdict.evaluate(facts)
        assertEquals("degraded", result.device)
        assertEquals("reader_stale", result.reason)
    }

    @Test
    fun `v3 with battery installed but not visible is degraded and never works`() {
        val facts = withPiece(baseV3(), "battery", IosPieceFact("battery", 1, 1, false, true, 2, 0))
        val result = IosVerdict.evaluate(facts)
        assertEquals("degraded", result.device)
        assertFalse("a hidden battery must not be works: ${result.line}", result.device == "works")
    }

    @Test
    fun `v3 with battery installs zero is degraded`() {
        val facts = withPiece(baseV3(), "battery", IosPieceFact("battery", 1, 1, true, true, 0, 0))
        val result = IosVerdict.evaluate(facts)
        assertEquals("degraded", result.device)
        assertEquals("stock_unreadable", result.reason)
    }

    @Test
    fun `v3 battery visible with a successful install contributes ok`() {
        val battery = IosPieceFact("battery", 1, 1, true, true, 2, 0)
        assertEquals("ok", IosDiagFormat.pieceValue(battery, hideFailed = false))
        assertEquals("works", IosVerdict.evaluate(withPiece(baseV3(), "battery", battery)).device)
    }

    @Test
    fun `a battery that is visible but whose hide failed is failed`() {
        val battery = IosPieceFact("battery", 1, 1, true, true, 2, 0)
        assertEquals("failed", IosDiagFormat.pieceValue(battery, hideFailed = true))
    }

    @Test
    fun `v3 with a blank piece is broken proof failed`() {
        val result = IosVerdict.evaluate(baseV3().copy(blanks = listOf("battery")))
        assertEquals("broken", result.device)
        assertEquals("proof_failed", result.reason)
    }

    @Test
    fun `v3 with a pending required surface is degraded proof not ready and never works`() {
        val facts = baseV3().copy(
            surfaces = mapOf("home" to "pending", "keyguard" to "ok", "shade" to "ok", "qs" to "na")
        )
        val result = IosVerdict.evaluate(facts)
        assertFalse("a pending surface must not be works: ${result.line}", result.device == "works")
        assertEquals("degraded", result.device)
        assertEquals("proof_not_ready", result.reason)
    }

    @Test
    fun `v3 requires qs when qs is not na`() {
        val facts = baseV3().copy(
            surfaces = mapOf("home" to "ok", "keyguard" to "ok", "shade" to "ok", "qs" to "pending")
        )
        val result = IosVerdict.evaluate(facts)
        assertFalse(result.device == "works")
        assertEquals("degraded", result.device)
    }

    // ---- the strict invariant ---------------------------------------------------------------------

    @Test
    fun `a vendor fight hide is broken with hide_vendor_fight`() {
        // R41: a named vendor fight is its own token, not the generic hide_failed.
        val result = IosVerdict.evaluate(baseV3().copy(hide = "vendor_fight"))
        assertEquals("broken", result.device)
        assertEquals("hide_vendor_fight", result.reason)
        assertTrue(
            "the verdict line keeps the token: ${result.line}",
            result.line.contains("hide=vendor_fight")
        )
        assertTrue(
            "the reason survives the formatter: ${result.line}",
            result.line.contains("reason=hide_vendor_fight")
        )
    }

    @Test
    fun `works is never reported while any single strict rule fails`() {
        val broken = listOf(
            baseV3().copy(moduleLoaded = false),
            baseV3().copy(iosRequested = false),
            baseV3().copy(supportedFamily = false),
            baseV3().copy(route = "none"),
            baseV3().copy(route = "v2"),
            baseV3().copy(doubled = listOf("wifi")),
            baseV3().copy(blanks = listOf("wifi")),
            baseV3().copy(hide = "failed"),
            baseV3().copy(readers = IosReadersFact("none", "live", "live", "stock", 2)),
            baseV3().copy(readers = IosReadersFact("live", "partial", "live", "stock", 2)),
            baseV3().copy(readers = IosReadersFact("live", "live", "stale", "stock", 2)),
            withPiece(baseV3(), "wifi", IosPieceFact("wifi", 2, 3, true, false, 0, 0)),
            withPiece(baseV3(), "battery", IosPieceFact("battery", 1, 1, true, false, 0, 0)),
            baseV3().copy(tint = "missing"),
            baseV3().copy(surfaces = mapOf("home" to "ok", "keyguard" to "unmeasured")),
            baseV3().copy(hide = "stock")
        )
        for (facts in broken) {
            val result = IosVerdict.evaluate(facts)
            assertTrue("unexpected works for $facts", result.device != "works")
        }
    }
}
