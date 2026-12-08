package io.github.kvmy666.duostatusbar

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.diagnostics.ReportFacts
import io.github.kvmy666.duostatusbar.hook.DuoGuard
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.SettingsReadResult
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import io.github.kvmy666.duostatusbar.ui.buildDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R41-B3 truth regressions, from the real 2.2.2 reports. Every case here was a report line that
 * contradicted the dump it shipped (missing v3 while the dump had it, a hard-coded `row=no` over a
 * real row, `deaths=missing` for an honest no-root capture, a settings retry after recovery, glued
 * `history:`, a per-instance Rive attempt flag, a switch-derived owner, a stale discovery host, a
 * stale pid, and visibility derived from the wrong line).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportR41TruthTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        StageTrace.resetForTest()
        DuoGuard.resetForTest()
        Settings.Global.putInt(context.contentResolver, DuoGuard.KEY_ATTEMPTS, 0)
        Settings.Global.putInt(context.contentResolver, DuoGuard.KEY_STAGE, -1)
    }

    private fun facts(status: String = "", dump: String = "", captureText: String = ""): String =
        ReportFacts.perPieceStatus(
            status = status,
            dump = dump,
            settings = null,
            health = null,
            lastChange = null,
            revision = 0L,
            captureText = captureText
        )

    // Evidence duo-report-…121254: diagnostics said `v3 attach: missing` while dump 1955 carried a
    // timestamp-prefixed `v3 attach: surface=qs …` (and hide at 1960). 75 identical repeats must
    // collapse to one line, and a real line must never be called missing.
    @Test
    fun `timestamped repeated v3 lines are found and deduplicated`() {
        val attach = "1796712144457 process=com.android.systemui pid=12266 " +
            "v3 attach: surface=qs row=MiuiStatusBatteryContainer verdict=ok"
        val hide = "1796712144513 process=com.android.systemui pid=12266 " +
            "v3 hide: surface=qs piece=wifi route=none state=pending reason=no_visible_node"
        val dump = buildString {
            appendLine("Duo Status Bar diagnostic dump")
            appendLine("module:")
            repeat(75) { appendLine("  $attach") }
            repeat(3) { appendLine("  $hide") }
        }

        val out = facts(dump = dump)

        assertEquals(1, out.lineSequence().count { it.contains("v3 attach: surface=qs") })
        assertEquals(1, out.lineSequence().count { it.contains("v3 hide: surface=qs") })
        assertTrue("the full original line is kept: $out", out.contains(attach))
        assertFalse("a real line must never be missing: $out", out.contains("v3 attach: missing"))
        assertFalse("a real line must never be missing: $out", out.contains("v3 hide: missing"))
    }

    // Evidence duo-report-…225156: `crashRecords=0` was invented while the manifest said crash records
    // were skipped (no root). The capture line here is `deaths=unknown`.
    @Test
    fun `an unprivileged deaths capture is unknown not missing`() {
        val capture = """
            === systemui deaths ===
            state=present reason=-
            deaths=unknown
            uptime=5539s
        """.trimIndent()
        val out = facts(captureText = capture)
        assertTrue(out, out.contains("systemui deaths this boot: deaths=unknown(no-root)"))
        assertFalse(out, out.contains("systemui deaths this boot: missing:"))
    }

    // Evidence duo-report-…160609: discovery said `BatteryMeterView#0x39121c6 size=0x0` while the row
    // facts said `host=ComposeView#battery_meter_composable_view`. The row host is the live one.
    @Test
    fun `a stale discovery candidate is named against the live row host`() {
        val dump = """
            Duo Status Bar diagnostic dump
            module:
              duo host: stage=duo_host_shade state=found candidate=BatteryMeterView#0x39121c6 size=0x0 row=- reason=ok
              duo row: surface=shade host=ComposeView#battery_meter_composable_view size=10x10 seat=10x10 draw=0 container=-
        """.trimIndent()

        val out = facts(dump = dump)

        assertTrue(
            out,
            out.contains(
                "duo host truth: surface=shade discovery=BatteryMeterView#0x39121c6 " +
                    "live=ComposeView#battery_meter_composable_view state=stale_discovery"
            )
        )
    }

    // Evidence duo-report-…212513: status said pid=7933 while the dump's systemui line said pid=2120.
    // A differing pid is stale dump evidence; the report says so instead of mixing the two.
    @Test
    fun `a differing status pid makes the dump explicitly stale`() {
        val status = "process=com.android.systemui pid=7933 · owner=duo · stage=2 · " +
            "renderer=Rive · rev=7"
        val dump = """
            Duo Status Bar diagnostic dump
            systemui:
              uid=10088 pid=2120 process=com.android.systemui
            module:
              settings: enabled=true useRive=true showPercent=true
                size=100% offset=0dp live=true rev=2
        """.trimIndent()

        val out = facts(status = status, dump = dump)

        assertTrue(out, out.contains("process: process=com.android.systemui pid=7933"))
        assertTrue(out, out.contains("dump: stale pid=2120 current=7933"))
        assertTrue(out, out.contains("epoch: statusRev=7 dumpRev=2 mismatch=yes"))
        assertTrue(
            out,
            out.contains(
                "attach stage: missing:stored dump is from pid 2120; " +
                    "current System UI pid is 7933"
            )
        )
    }

    @Test
    fun `a missing status pid never claims the dump is stale`() {
        val dump = "Duo Status Bar diagnostic dump\n" +
            "systemui:\n  uid=10088 pid=2120 process=com.android.systemui\n"
        val out = facts(status = "process=com.android.systemui · owner=duo", dump = dump)
        assertFalse(out, out.contains("stale pid="))
    }

    // R41-B1's `surface:` lines are the only visibility vocabulary; an old dump says so.
    @Test
    fun `visibility comes from the surface verdict lines or is unknown`() {
        val dump = """
            Duo Status Bar diagnostic dump
            module:
              surface: surface=home mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=visible reason=none
              surface: surface=keyguard mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=attached_not_visible reason=not_shown
              surface: surface=shade mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=pending reason=surface_hidden
              surface: surface=qs mode=duo pid=1 host=h seat=20x20 shown=true goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=10 stockHidden=yes tint=white shared=app hosts=1 verdict=absent reason=disabled
        """.trimIndent()

        val out = facts(dump = dump)
        assertTrue(
            out,
            out.contains(
                "visibility: home=visible,keyguard=attached_not_visible," +
                    "shade=pending,qs=absent"
            )
        )

        val old = facts(dump = "Duo Status Bar diagnostic dump\nmodule:\n  stage=2")
        assertTrue(old, old.contains("visibility: unknown:no surface facts (old build)"))
    }

    // Evidence duo-report-…184153: the status and `history:` were glued into
    // `... hookCode=157history:`, so neither block could be read.
    @Test
    fun `the module line and history block stay separate lines`() {
        val status = "process=com.android.systemui pid=1 · owner=duo · hookCode=157"
        val report = buildDiagnostics(
            context = context,
            settings = DuoSettings(),
            status = status,
            history = listOf("1700000000000 process=com.android.systemui pid=1 · owner=duo"),
            dump = "",
            moduleLoadAt = 0L
        )
        assertFalse(
            "no line may contain both blocks: $report",
            report.lineSequence().any { it.contains("hookCode=") && it.contains("history:") }
        )
        assertTrue(
            "the module block must be its own line: $report",
            report.lineSequence().any { it.startsWith("module: ") && it.contains("hookCode=157") }
        )
        assertTrue("the history block must exist: $report", report.contains("\nhistory:"))
    }

    // Evidence duo-report-…212513: stage=settings retry was still reported after a live/status/dump
    // success. A successful authoritative read clears the ledger; an unreachable read does not.
    @Test
    fun `a successful settings read clears the retry ledger and a failed read keeps it`() {
        StageTrace.retry("settings", "no_answer")
        assertTrue(StageTrace.lines().any { it.contains("stage=settings") })

        DuoGuard(context).session(
            override = null,
            reader = { SettingsReadResult(ModuleSettings.DEFAULT, unreachable = false, fromBridge = false) }
        )
        assertFalse(
            "a successful read must clear the settings retry: ${StageTrace.lines()}",
            StageTrace.lines().any { it.contains("stage=settings") }
        )

        // The once-gate remembers no_answer; record a different outage reason for the failed read.
        StageTrace.retry("settings", "provider_unreachable")
        DuoGuard(context).session(
            override = null,
            reader = { SettingsReadResult(ModuleSettings.DEFAULT, unreachable = true, fromBridge = false) }
        )
        assertTrue(
            "an unreachable read must not clear the retry: ${StageTrace.lines()}",
            StageTrace.lines().any { it.contains("stage=settings") }
        )
    }

    // Evidence duo-report-…222915: rive said attempted=false while 30/37 reports said renderer=Rive.
    // The flag must be process-wide, not per DuoGuard instance.
    @Test
    fun `the rive attempted flag is shared by every guard instance`() {
        DuoGuard.resetForTest()
        val first = DuoGuard(context)
        val second = DuoGuard(context)
        assertFalse(second.riveBreakerFacts().attempted)
        first.noteRiveAttempt()
        assertTrue(
            "another bar's guard must see the process attempt: ${second.riveBreakerFacts()}",
            second.riveBreakerFacts().attempted
        )
        DuoGuard.resetForTest()
        assertFalse(second.riveBreakerFacts().attempted)
    }

    /**
     * Optional, private replay: all 36 u1209/r157 reports. Skipped when the evidence tree is absent;
     * the private tree is never committed. The Gradle test working dir is the module (app/), so the
     * sibling checkout resolves as ../../duoStatusBar; DUO_EVIDENCE_DIR overrides it. For each
     * diagnostics.txt that carries the dump, a real v3 line must not be reported missing. Expected
     * 36 reports, 0 failures.
     */
    @Test
    fun `every real u1209 report finds its v3 lines`() {
        val root = File(System.getenv("DUO_EVIDENCE_DIR")?.trim()?.takeIf { it.isNotEmpty() } ?: "../../duoStatusBar/.pm/evidence/u1209/r157")
        Assume.assumeTrue("private field evidence is absent", root.isDirectory)
        val log = File(root, "duo-report-20261208-121254-7022182812315767092")
        Assume.assumeTrue("private field evidence is absent", log.isDirectory)

        var scanned = 0
        var tested = 0
        val failures = ArrayList<String>()
        root.listFiles().orEmpty().sortedBy { it.name }.forEach { report ->
            val diagnostics = File(report, "diagnostics.txt").takeIf { it.isFile } ?: return@forEach
            val text = runCatching { diagnostics.readText() }.getOrNull() ?: return@forEach
            val at = text.indexOf("Duo Status Bar diagnostic dump")
            if (at < 0) return@forEach
            scanned++
            val dump = text.substring(at)
            val hasAttach = Regex("""v3 attach: surface=\S""").containsMatchIn(dump)
            val hasHide = Regex("""v3 hide: surface=\S""").containsMatchIn(dump)
            if (!hasAttach && !hasHide) return@forEach
            tested++
            val out = facts(dump = dump)
            if (hasAttach && out.contains("v3 attach: missing")) {
                failures += "${report.name}: attach missing"
            }
            if (hasHide && out.contains("v3 hide: missing")) {
                failures += "${report.name}: hide missing"
            }
        }
        assertEquals("u1209 r157 reports carrying the dump", 36, scanned)
        assertEquals("u1209 r157 count with real v3 lines", 9, tested)
        assertEquals("reports that contradicted their dump", emptyList<String>(), failures)
    }
}
