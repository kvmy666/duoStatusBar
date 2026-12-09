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
    fun `attached pending at the deadline sends with the timeout reason`() {
        val facts = AutoReportSettle.facts(pendingStatus, pendingDump)
            .copy(waitedMs = AutoReportSettle.MAX_WAIT_MS)
        val decision = AutoReportSettle.decide(facts)
        assertTrue(decision.ready)
        assertEquals(SettleReason.TIMEOUT, decision.reason)
        assertEquals("timeout", decision.reason.token)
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
    fun `the deadline keeps the old logic but reports timeout`() {
        val surface = AutoReportSettle.facts(
            "attached=true",
            "iosMode=true\nrenderer=Canvas ready=true"
        ).copy(waitedMs = AutoReportSettle.MAX_WAIT_MS)
        val decision = AutoReportSettle.decide(surface)
        assertTrue(decision.ready)
        assertEquals(SettleReason.TIMEOUT, decision.reason)

        val draw = AutoReportSettle.facts(
            "attached=true",
            "renderer=Canvas ready=false"
        ).copy(waitedMs = AutoReportSettle.MAX_WAIT_MS - 1L)
        assertFalse("just before the deadline still waits", AutoReportSettle.decide(draw).ready)
    }

    // R41-B3: the new per-surface facts are the truth; any real verdict (visible, attached_not_visible,
    // pending, absent) settles, only `unknown` keeps waiting, and the deadline names the surfaces.
    private fun surfaceDump(): String = """
        module:
          features: owner=duo renderer=rive stage=2 rev=6
            surfaces: qs=true shade=true
          surface: surface=home mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=visible reason=none
          surface: surface=keyguard mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=attached_not_visible reason=not_shown
          surface: surface=shade mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=pending reason=surface_hidden
          surface: surface=qs mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=absent reason=disabled
    """.trimIndent()

    @Test
    fun `every enabled surface with a real verdict is ready`() {
        val facts = AutoReportSettle.facts("owner=duo", surfaceDump())
        assertTrue(facts.hasSurfaceFacts)
        assertEquals(setOf("home", "keyguard", "shade", "qs"), facts.enabledSurfaces)
        assertEquals(SettleDecision(true, SettleReason.NONE), AutoReportSettle.decide(facts))
    }

    @Test
    fun `an unknown verdict waits and the deadline names the pending surfaces`() {
        val dump = surfaceDump().replace("verdict=visible", "verdict=unknown")
        val facts = AutoReportSettle.facts("owner=duo", dump)
        assertEquals(mapOf("home" to "unknown", "keyguard" to "attached_not_visible",
            "shade" to "pending", "qs" to "absent"), facts.surfaceVerdicts)
        val waiting = AutoReportSettle.decide(facts)
        assertFalse(waiting.ready)
        assertEquals(
            "an in-progress surface wait is not a timeout",
            SettleReason.SURFACE_NOT_OBSERVED,
            waiting.reason
        )
        assertEquals(listOf("home"), waiting.pendingSurfaces)

        val deadline = AutoReportSettle.decide(
            facts.copy(waitedMs = AutoReportSettle.MAX_WAIT_MS)
        )
        assertTrue(deadline.ready)
        assertEquals(SettleReason.TIMEOUT, deadline.reason)
        assertEquals(listOf("home"), deadline.pendingSurfaces)
    }

    @Test
    fun `owner none and surface switches off enable nothing new`() {
        val dump = surfaceDump().replace("features: owner=duo", "features: owner=none")
            .replace("surfaces: qs=true shade=true", "surfaces: qs=false shade=false")
        val facts = AutoReportSettle.facts("", dump)
        assertEquals(emptySet<String>(), facts.enabledSurfaces)
        assertTrue(AutoReportSettle.decide(facts).ready)
    }

    @Test
    fun `surface facts without an owner still wait for home and keyguard`() {
        val dump = surfaceDump()
            .replace("features: owner=duo", "features: renderer=rive")
            .replace("verdict=visible", "verdict=unknown")
        val facts = AutoReportSettle.facts("", dump)
        assertTrue(facts.hasSurfaceFacts)
        assertTrue("home must stay enabled without an owner line", "home" in facts.enabledSurfaces)
        assertTrue("keyguard must stay enabled without an owner line", "keyguard" in facts.enabledSurfaces)
        val waiting = AutoReportSettle.decide(facts)
        assertFalse(waiting.ready)
        assertEquals(
            "an in-progress surface wait is not a timeout",
            SettleReason.SURFACE_NOT_OBSERVED,
            waiting.reason
        )
        assertEquals(listOf("home"), waiting.pendingSurfaces)
        val deadline = AutoReportSettle.decide(
            facts.copy(waitedMs = AutoReportSettle.MAX_WAIT_MS)
        )
        assertTrue(deadline.ready)
        assertEquals(listOf("home"), deadline.pendingSurfaces)
    }

    // R42/HOTFIX: a surface verdict of `pending reason=not_attached` is the pre-attach state, not a
    // real observation. The u1210 baseline reports finalized with four such lines and `attachPending=true`
    // before the 2.5 s post-settings attach timer, then attach succeeded seconds later.
    private fun preAttachDump(): String = surfaceDump()
        .replace("verdict=visible", "verdict=pending")
        .replace("verdict=attached_not_visible", "verdict=pending")
        .replace("verdict=absent", "verdict=pending")
        .replace("reason=disabled", "reason=not_attached")
        .replace("reason=not_shown", "reason=not_attached")
        .replace("reason=none", "reason=not_attached")
        .replace("reason=surface_hidden", "reason=not_attached")
        .replace(
            "features: owner=duo renderer=rive stage=2 rev=6",
            "features: owner=duo renderer=rive stage=2 rev=6\n    attachPending=true"
        )

    private fun attachedDump(): String = preAttachDump()
        .replace("attachPending=true", "attachPending=false")
        .replace("verdict=pending", "verdict=visible")
        .replace("reason=not_attached", "reason=none")

    @Test
    fun `an attach pending dump is not settled then settles once attached`() {
        val pending = AutoReportSettle.facts("owner=duo attached=pending", preAttachDump())
        assertTrue(pending.attachPending)
        val waiting = AutoReportSettle.decide(pending)
        assertFalse("pre-attach surfaces must not settle", waiting.ready)
        assertEquals(SettleReason.ATTACHED_PENDING, waiting.reason)
        assertEquals(listOf("home", "keyguard", "shade", "qs"), waiting.pendingSurfaces)

        val attached = AutoReportSettle.facts("owner=duo attached=true", attachedDump())
        assertFalse(attached.attachPending)
        assertEquals(SettleDecision(true, SettleReason.NONE), AutoReportSettle.decide(attached))
    }

    // The stored dump can lag a newer status-history line. The newest history proves the attach, so the
    // stale pre-attach dump is not shipped as if the bar were still pending; the report waits for a
    // fresh post-attach dump (or sends with the explicit timeout note at the bounded deadline).
    @Test
    fun `a newer attached history is preferred over a pre-attach dump`() {
        val history = listOf(
            "1796790995181 process=com.android.systemui pid=30560 · owner=duo · " +
                "stage=2 · renderer=none · attached=pending",
            "1796790996546 process=com.android.systemui pid=30560 · owner=duo · " +
                "stage=2 · renderer=Canvas · attached=true"
        )
        val facts = AutoReportSettle.facts(
            "process=com.android.systemui pid=30560 · owner=duo attached=pending",
            preAttachDump(),
            history
        )
        assertEquals("true", facts.attached)
        val decision = AutoReportSettle.decide(facts)
        assertFalse("the stale pre-attach dump must not be finalized", decision.ready)
        assertTrue(decision.reason != SettleReason.NONE)

        val fresh = AutoReportSettle.facts(
            "process=com.android.systemui pid=30560 · owner=duo attached=true",
            attachedDump(),
            history
        )
        assertEquals(SettleDecision(true, SettleReason.NONE), AutoReportSettle.decide(fresh))
    }

    // A killed/restarted System UI leaves old-pid lines in the history. Only the current process's
    // lines may settle the report, or an old session's `attached=true` masks a genuine current detach.
    @Test
    fun `an old pid attached true never overrides the current pid detach`() {
        val history = listOf(
            "1796790900000 process=com.android.systemui pid=111 · owner=duo · attached=true",
            "1796790910000 process=com.android.systemui pid=222 · owner=duo · attached=false"
        )
        val detached = AutoReportSettle.facts(
            "process=com.android.systemui pid=222 · owner=duo attached=false",
            attachedDump(),
            history
        )
        assertEquals("false", detached.attached)

        val pendingHistory = listOf(
            "1796790900000 process=com.android.systemui pid=111 · owner=duo · attached=true",
            "1796790910000 process=com.android.systemui pid=222 · owner=duo · attached=pending"
        )
        val pending = AutoReportSettle.facts(
            "process=com.android.systemui pid=222 · owner=duo attached=false",
            attachedDump(),
            pendingHistory
        )
        assertEquals(
            "a current-pid pending line wins over an old-pid attached=true",
            "pending",
            pending.attached
        )
    }

    // Without a recoverable pid the history cannot prove which process wrote it, so it must not
    // override the snapshot: a no-pid `attached=true` may be from a previous System UI.
    @Test
    fun `no pid history does not override a pending snapshot`() {
        val history = listOf(
            "1796790996546 attached=true"
        )
        val facts = AutoReportSettle.facts(
            "owner=duo attached=pending",
            preAttachDump(),
            history
        )
        assertEquals("pending", facts.attached)
        assertFalse(AutoReportSettle.decide(facts).ready)
    }

    @Test
    fun `a newer settings retry in history keeps the report waiting`() {
        val history = listOf(
            "1796790996546 process=com.android.systemui pid=30560 · attached=true",
            "1796790997546 process=com.android.systemui pid=30560 · " +
                "attach: stage=settings state=retry reason=no_answer"
        )
        val facts = AutoReportSettle.facts(
            "process=com.android.systemui pid=30560 · owner=duo attached=true",
            attachedDump(),
            history
        )
        assertEquals("pending", facts.attached)
        assertFalse(AutoReportSettle.decide(facts).ready)
    }

    @Test
    fun `an attach pending deadline still sends with an explicit pending reason`() {
        val facts = AutoReportSettle.facts("owner=duo attached=pending", preAttachDump())
            .copy(waitedMs = AutoReportSettle.MAX_WAIT_MS)
        val decision = AutoReportSettle.decide(facts)
        assertTrue("the deadline must send, not hang", decision.ready)
        assertEquals(SettleReason.TIMEOUT, decision.reason)
        assertEquals(listOf("home", "keyguard", "shade", "qs"), decision.pendingSurfaces)
        val token = AutoReportSettle.reportSettle(true, decision.reason.token, decision.pendingSurfaces)
        assertEquals("timeout surfaces=home,keyguard,shade,qs", token)
    }

    // ITEM 5: the status prefix and the dump's own systemui process line are separate identities.
    @Test
    fun `status and dump pids are read from their own lines`() {
        assertEquals("25258", AutoReportSettle.statusPid("process=com.android.systemui pid=25258 · owner=duo"))
        // No systemui process line in the status, so it cannot answer for the dump.
        assertEquals(null, AutoReportSettle.dumpPid("owner=duo pid=25258"))
        val dump = """
            dump: stale pid=99999 current=25258
            process: process=com.android.systemui pid=21544
        """.trimIndent()
        assertEquals("21544", AutoReportSettle.dumpPid(dump))
        assertEquals(null, AutoReportSettle.statusPid("no pid here"))
    }

    @Test
    fun `the report settle token names timeout surfaces or ready`() {        assertEquals("", AutoReportSettle.reportSettle(false, "", emptyList()))
        assertEquals("ready", AutoReportSettle.reportSettle(true, "none", emptyList()))
        assertEquals("ready", AutoReportSettle.reportSettle(true, "", emptyList()))
        assertEquals(
            "timeout surfaces=home,shade",
            AutoReportSettle.reportSettle(true, "timeout", listOf("home", "shade"))
        )
        // An old dump has no surface list; a timeout must not read as if no surface was pending.
        assertEquals(
            "timeout surfaces=unknown",
            AutoReportSettle.reportSettle(true, "timeout", emptyList())
        )
    }
}
