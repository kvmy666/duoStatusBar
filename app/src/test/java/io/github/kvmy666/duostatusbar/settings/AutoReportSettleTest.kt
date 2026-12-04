package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R27/D11 report timing: the baseline waits for attach, the first draw and (in iOS) a keyguard/shade
 * sample, and at the deadline still sends with the first pending reason. The pending status shape is
 * the one u1201 reports actually carry; the settled shape is a real `attached=true` + `ready=true`.
 */
class AutoReportSettleTest {

    private val pendingStatus =
        "stage=1\nattached=pending hook=installed\nmodule load: loaded=yes"
    private val pendingDump =
        "module:\nrenderer=Canvas ready=false\niosMode=false"
    private val settledStatus = "stage=1\nattached=true hook=installed"
    private val settledDump = "module:\nrenderer=Rive ready=true\niosMode=false"

    @Test
    fun `attached pending is never ready before the deadline`() {
        val facts = AutoReportSettle.facts(pendingStatus, pendingDump)
        assertEquals("pending", facts.attached)
        assertFalse(facts.firstDraw)
        val decision = AutoReportSettle.decide(facts)
        assertFalse(decision.ready)
        assertEquals(SettleReason.ATTACHED_PENDING, decision.reason)
    }

    @Test
    fun `attached pending at the deadline sends with its reason`() {
        val facts = AutoReportSettle.facts(pendingStatus, pendingDump)
            .copy(waitedMs = AutoReportSettle.MAX_WAIT_MS)
        val decision = AutoReportSettle.decide(facts)
        assertTrue(decision.ready)
        assertEquals(SettleReason.ATTACHED_PENDING, decision.reason)
        assertEquals("attached_pending", decision.reason.token)
    }

    @Test
    fun `a settled attached bar with a ready renderer is ready with none`() {
        val facts = AutoReportSettle.facts(settledStatus, settledDump)
        assertEquals("true", facts.attached)
        assertTrue(facts.firstDraw)
        assertEquals(SettleDecision(true, SettleReason.NONE), AutoReportSettle.decide(facts))
    }

    @Test
    fun `a bar that attached but never drew waits for the first draw`() {
        val facts = AutoReportSettle.facts(
            "attached=true",
            "module:\nrenderer=Rive ready=false\niosMode=false"
        )
        val decision = AutoReportSettle.decide(facts)
        assertFalse(decision.ready)
        assertEquals(SettleReason.FIRST_DRAW_PENDING, decision.reason)
    }

    @Test
    fun `attachment missing on both status and dump is unknown, not pending`() {
        val facts = AutoReportSettle.facts("stage=2", "renderer=Rive ready=true")
        assertEquals("unknown", facts.attached)
        assertTrue(AutoReportSettle.decide(facts).ready)
    }

    @Test
    fun `ios with neither keyguard nor shade observed waits for a surface`() {
        val dump = "module:\nrenderer=Canvas ready=true\niosMode=true"
        val facts = AutoReportSettle.facts("attached=true", dump)
        assertTrue(facts.iosRequested)
        assertFalse(facts.keyguard)
        assertFalse(facts.shade)
        val decision = AutoReportSettle.decide(facts)
        assertFalse(decision.ready)
        assertEquals(SettleReason.SURFACE_NOT_OBSERVED, decision.reason)
    }

    @Test
    fun `an ios surface roots line with keyguard attached settles even without shade`() {
        val dump = "module:\nrenderer=Canvas ready=true\niosMode=true\n" +
            "ios surface roots: home=attached keyguard=attached shade=missing header=missing qs=missing"
        val facts = AutoReportSettle.facts("attached=true", dump)
        assertTrue(facts.keyguard)
        assertTrue(AutoReportSettle.decide(facts).ready)
    }

    @Test
    fun `the existing slots keyguard and shade_window lines count as observed surfaces`() {
        val keyguard = AutoReportSettle.facts(
            "attached=true",
            "iosMode=true\nrenderer=Canvas ready=true\n  slots keyguard: wifi=1"
        )
        assertTrue(keyguard.keyguard)
        assertTrue(AutoReportSettle.decide(keyguard).ready)

        val shade = AutoReportSettle.facts(
            "attached=true",
            "iosMode=true\nrenderer=Canvas ready=true\n  slots shade_window: wifi=1"
        )
        assertTrue(shade.shade)
        assertTrue(AutoReportSettle.decide(shade).ready)
    }

    @Test
    fun `ios first draw comes from a v3 attach line or an attached surface roots line`() {
        val attach = AutoReportSettle.facts(
            "attached=true",
            "iosMode=true\n" +
                "v3 attach: surface=home creations=1 verdict=ok hide=proven\n" +
                "ios surface roots: home=attached keyguard=attached shade=missing"
        )
        assertTrue(attach.firstDraw)
        assertTrue(AutoReportSettle.decide(attach).ready)

        val roots = AutoReportSettle.facts(
            "attached=true",
            "iosMode=true\n" +
                "ios surface roots: home=attached keyguard=attached shade=missing"
        )
        assertTrue(roots.firstDraw)

        val pending = AutoReportSettle.facts(
            "attached=true",
            "iosMode=true\nios surface roots: home=missing keyguard=missing shade=missing"
        )
        assertFalse(pending.firstDraw)
        assertEquals(SettleReason.FIRST_DRAW_PENDING, AutoReportSettle.decide(pending).reason)
    }

    @Test
    fun `features owner ios also requests a surface`() {
        val facts = AutoReportSettle.facts(
            "attached=true",
            "renderer=Rive ready=true\nfeatures: owner=ios"
        )
        assertTrue(facts.iosRequested)
        assertEquals(SettleReason.SURFACE_NOT_OBSERVED, AutoReportSettle.decide(facts).reason)
    }

    @Test
    fun `the deadline keeps the first applicable pending reason`() {
        val surface = AutoReportSettle.facts(
            "attached=true",
            "iosMode=true\nrenderer=Canvas ready=true"
        ).copy(waitedMs = AutoReportSettle.MAX_WAIT_MS)
        val decision = AutoReportSettle.decide(surface)
        assertTrue(decision.ready)
        assertEquals(SettleReason.SURFACE_NOT_OBSERVED, decision.reason)

        val draw = AutoReportSettle.facts(
            "attached=true",
            "renderer=Canvas ready=false"
        ).copy(waitedMs = AutoReportSettle.MAX_WAIT_MS - 1L)
        assertFalse("just before the deadline still waits", AutoReportSettle.decide(draw).ready)
    }
}
