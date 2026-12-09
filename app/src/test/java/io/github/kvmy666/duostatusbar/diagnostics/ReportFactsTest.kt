package io.github.kvmy666.duostatusbar.diagnostics

import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import io.github.kvmy666.duostatusbar.settings.ModuleHealth
import io.github.kvmy666.duostatusbar.settings.ModuleMode
import io.github.kvmy666.duostatusbar.settings.ModuleState
import io.github.kvmy666.duostatusbar.settings.SettingsHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-piece block is what makes a report actionable without another round trip: attach, Rive,
 * the iOS engine counters, battery/stacked/order/extras failures, mode, design, the last settings
 * change, process/pid, uptime and deaths. A missing fact says `missing:<why>` instead of vanishing.
 */
class ReportFactsTest {

    private val status =
        "process=com.android.systemui pid=7525 · owner=ios · stage=2 · renderer=none · " +
            "attached=true · riveAttempts=0"

    private val dump = """
        Duo Status Bar diagnostic dump
        systemui:
          uid=1000 pid=7525 process=com.android.systemui
        module:
          stage=2 attempts=0
          stageSource=app-settings
          provider=ok
          renderer=none ready=false
          v3 attach: surface=home creations=1 verdict=ok hide=proven
          v3 attach: surface=keyguard creations=1 verdict=ok hide=proven
          v3 hide: surface=home piece=wifi route=ignored_slots state=proven
          v3 hide: surface=home piece=battery route=hold state=proven
          ios verdict: family=oxygenos route=v3 beta=on v3SharedShadeQs=false device=works surfaces=home:ok,keyguard:ok,shade:ok,qs:na hide=proven pieces=wifi:ok,cell:ok,label:ok,battery:ok reason=none
    """.trimIndent()

    private val captureText = """
        === capture route ===
        state=present reason=-
        root via /system/bin/su

        === systemui deaths ===
        state=present reason=-
        deaths=2
        safeMode=no
        safeModeCounter=2
        uptime=1234s
    """.trimIndent()

    private fun facts(
        status: String = this.status,
        dump: String = this.dump,
        settings: DuoSettings? = DuoSettings(designStyle = DuoSettings.DESIGN_NEW),
        health: ModuleHealth? = ModuleHealth(ModuleState.OK, 1L, 0L, ModuleMode.IOS),
        lastChange: SettingsHistory.Record? = SettingsHistory.Record(1234L, listOf("ios_mode")),
        revision: Long = 7L,
        captureText: String = this.captureText,
        captureFailure: String? = null,
        appVersion: String = "2.1.2",
        dumpAt: Long = 0L,
        appCode: Int = BuildConfig.VERSION_CODE
    ) = ReportFacts.perPieceStatus(
        status = status,
        dump = dump,
        settings = settings,
        health = health,
        lastChange = lastChange,
        revision = revision,
        captureText = captureText,
        captureFailure = captureFailure,
        formatTimestamp = { "2026-01-01 00:00:00" },
        appVersion = appVersion,
        dumpAt = dumpAt,
        appCode = appCode
    )

    // R16-B + R37-M1: with an update pending the report prints one clear state and still names the
    // R37 why fields from the live status instead of silently dropping them. The dump is the real
    // 2.1.1 header from the field report.
    @Test
    fun `needs restart prints the update pending line and the live why fields`() {
        val staleDump = """
            Duo Status Bar diagnostic dump
            version: 2.1.1 (code 111, debug=false)
            build:
              MANUFACTURER=OnePlus BRAND=OnePlus MODEL=CPH2747
            module:
              stage=0 renderer=none attached=false
        """.trimIndent()
        val out = facts(
            status = "attached=false stage=0 renderer=none",
            dump = staleDump,
            health = ModuleHealth(
                ModuleState.NEEDS_RESTART,
                100L,
                200L,
                ModuleMode.IOS,
                runningVersion = "2.1.1"
            ),
            appVersion = "2.1.2"
        )

        val lines = out.trim().lines()
        assertEquals(8, lines.size)
        assertEquals("=== per-piece status ===", lines[0])
        assertEquals(
            "versions: app=${BuildConfig.VERSION_CODE} hook=111 match=no",
            lines[1]
        )
        assertEquals(
            "update pending: System UI still runs 2.1.1; app is 2.1.2; " +
                "restart System UI or reboot to load 2.1.2",
            lines[2]
        )
        assertEquals("mode: NEEDS_RESTART (iOS active)", lines[3])
        assertEquals("renderer reason: missing:no renderer reason in live status", lines[4])
        assertEquals("mode freeze: frozen=unknown (live status)", lines[5])
        val why = "stored dump is from the previous build; restart System UI to load this build"
        assertEquals("attach stage: missing:$why", lines[6])
        assertEquals("duo row: missing:$why", lines[7])
        assertFalse(out.contains("attached="))
    }

    // Report-only version identity: app build vs the running module's own build code.
    @Test
    fun `the report states matching app and hook versions`() {
        val code = BuildConfig.VERSION_CODE
        val out = facts(status = status + " · hookCode=$code", dump = "")

        val lines = out.trim().lines()
        assertEquals("=== per-piece status ===", lines[0])
        assertEquals("versions: app=$code hook=$code match=yes", lines[1])
    }

    @Test
    fun `a hook code that differs from the app says no match`() {
        val out = facts(status = status + " · hookCode=999", dump = "")
        assertTrue(
            "a mismatched hook code must print match=no:\n$out",
            out.contains("versions: app=${BuildConfig.VERSION_CODE} hook=999 match=no")
        )
    }

    @Test
    fun `the dump version code is the fallback when the status has none and the dump is current`() {
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: 2.2.0 (code 121, debug=false)\n" +
            "module:\n  stage=2\n"
        val out = facts(dump = dump, appVersion = "2.2.0")
        assertTrue(
            "the current dump's code must be used when the status has no hookCode:\n$out",
            out.lineSequence().any {
                it.startsWith("versions: app=${BuildConfig.VERSION_CODE} hook=121 ")
            }
        )
    }

    @Test
    fun `a stale dump code is not trusted as the current hook`() {
        val staleDump = "Duo Status Bar diagnostic dump\n" +
            "version: 2.2.0 (code 121, debug=false)\n" +
            "module:\n  stage=2\n"
        val out = facts(status = status, dump = staleDump, appVersion = "2.1.2")
        assertTrue(
            "a dump from another build must not claim a hook match:\n$out",
            out.contains("versions: app=${BuildConfig.VERSION_CODE} hook=unknown match=no")
        )
    }

    @Test
    fun `needs restart trusts the running dump code`() {
        val dump = "Duo Status Bar diagnostic dump\n" +
            "version: 2.1.1 (code 111, debug=false)\n" +
            "module:\n  stage=0\n"
        val out = facts(
            status = "process=com.android.systemui pid=1 · owner=ios · stage=0",
            dump = dump,
            health = ModuleHealth(
                ModuleState.NEEDS_RESTART,
                100L,
                200L,
                ModuleMode.IOS,
                runningVersion = "2.1.1"
            ),
            appVersion = "2.1.2"
        )
        assertTrue(
            "NEEDS_RESTART must trust the dump of the still-running build:\n$out",
            out.contains("versions: app=${BuildConfig.VERSION_CODE} hook=111 match=no")
        )
    }

    @Test
    fun `an unknown hook code prints unknown and no match`() {
        val out = facts(status = "process=com.android.systemui pid=1", dump = "")
        assertTrue(
            "no status code and no dump code must be unknown:\n$out",
            out.contains("versions: app=${BuildConfig.VERSION_CODE} hook=unknown match=no")
        )
    }

    // R16-A2: the owner case. The running module is the app build, but the stored dump is the previous
    // build's. The report prints live status facts and one stale-dump line; it never derives per-piece
    // facts or mode from the old dump, and it never calls the live module NEVER_LOADED.
    @Test
    fun `a stale dump from a loaded module prints a live block and no per-piece missing lines`() {
        val liveStatus =
            "process=com.android.systemui pid=25754 · owner=ios · stage=0 · renderer=none · " +
                "attached=false · riveAttempts=0"
        val staleDump = """
            Duo Status Bar diagnostic dump
            version: 2.1.1 (code 111, debug=false)
            build:
              MANUFACTURER=OnePlus BRAND=OnePlus MODEL=CPH2747
            === module log (from the module, no root needed) ===
            1795696331873 status -> app: stage=0 · renderer=none · attached=false
        """.trimIndent()
        val out = ReportFacts.perPieceStatus(
            status = liveStatus,
            dump = staleDump,
            settings = DuoSettings(designStyle = DuoSettings.DESIGN_OLD),
            health = ModuleHealth(
                ModuleState.NEVER_LOADED,
                100L,
                50L,
                ModuleMode.IOS,
                runningVersion = "2.1.3"
            ),
            lastChange = null,
            revision = 0L,
            captureText = "",
            appVersion = "2.1.3",
            formatTimestamp = { if (it == 1795696331873L) "2026-11-26 15:32" else "unexpected:$it" }
        )

        assertTrue(out.contains("process: process=com.android.systemui pid=25754"))
        assertTrue(
            out.contains(
                "duo attach: attached=false stage=0 renderer=none owner=ios"
            )
        )
        assertTrue(
            out.contains(
                "dump: STALE diagnostic dump from 2.1.1 written 2026-11-26 15:32; " +
                    "per-piece facts unavailable"
            )
        )
        assertTrue(out.contains("mode: OK (iOS active)"))
        val why = "stored dump is from 2.1.1; per-piece facts belong to that build"
        assertTrue(out.contains("renderer reason: missing:no renderer reason in live status"))
        assertTrue(out.contains("mode freeze: frozen=ios (live status)"))
        assertTrue(out.contains("attach stage: missing:$why"))
        assertTrue(out.contains("duo row: missing:$why"))
        assertFalse("a live module must not be called NEVER_LOADED:\n$out", out.contains("NEVER_LOADED"))
        assertFalse("dump-derived per-piece facts must be absent", out.contains("v3 attach:"))
    }

    // M2: when the app update stamp is unreadable the running build is unknown, but a dump from another
    // build is still stale. The app version decides, not the runningVersion wording input.
    @Test
    fun `a stale dump is detected when the running version is unknown`() {
        val staleDump = """
            Duo Status Bar diagnostic dump
            version: 2.1.1 (code 111, debug=false)
            module:
              v3 attach: surface=home creations=1 verdict=ok
        """.trimIndent()
        val out = facts(
            status = "process=com.android.systemui pid=7525 · owner=ios · stage=2",
            dump = staleDump,
            health = ModuleHealth(
                ModuleState.OK,
                100L,
                0L,
                ModuleMode.IOS,
                runningVersion = null
            ),
            appVersion = "2.1.3"
        )

        assertTrue(
            "an old dump must be stale even when runningVersion is unreadable: $out",
            out.contains("dump: STALE diagnostic dump from 2.1.1")
        )
        assertFalse("dump-derived facts must be absent: $out", out.contains("v3 attach:"))
    }

    // m2: a nonsensical future stamp is clamped to now instead of printed as a future write time.
    @Test
    fun `a future dump stamp is clamped to now`() {
        val staleDump = """
            Duo Status Bar diagnostic dump
            version: 2.1.1 (code 111, debug=false)
        """.trimIndent()
        var seen = -1L
        ReportFacts.perPieceStatus(
            status = status,
            dump = staleDump,
            settings = null,
            health = ModuleHealth(
                ModuleState.OK,
                100L,
                50L,
                ModuleMode.IOS,
                runningVersion = null
            ),
            lastChange = null,
            revision = 0L,
            captureText = "",
            formatTimestamp = { seen = it; "stamped" },
            appVersion = "2.1.3",
            dumpAt = Long.MAX_VALUE
        )

        assertTrue("a future stamp must be clamped: $seen", seen in 1..System.currentTimeMillis())
    }

    // The embedded module log can be missing or truncated; the module's own dump stamp still says
    // when the stale dump was written, so the report never needs "written at an unknown time".
    @Test
    fun `the dump timestamp names the stale dump time when the log cannot`() {
        val staleDump = """
            Duo Status Bar diagnostic dump
            version: 2.1.1 (code 111, debug=false)
        """.trimIndent()
        val out = facts(
            dump = staleDump,
            health = ModuleHealth(
                ModuleState.OK,
                100L,
                50L,
                ModuleMode.IOS,
                runningVersion = "2.1.3"
            ),
            appVersion = "2.1.3",
            dumpAt = 1795696331873L
        )
        assertTrue(
            "the dump stamp must name the time: $out",
            out.contains("dump: STALE diagnostic dump from 2.1.1 written 2026-01-01 00:00:00;")
        )
        assertFalse("the time must not be unknown: $out", out.contains("unknown time"))
    }

    @Test
    fun `the live status owner decides the mode label`() {
        val dumpWithSameBuild = dump.replace(
            "Duo Status Bar diagnostic dump",
            "Duo Status Bar diagnostic dump\nversion: 2.1.3 (code 113, debug=false)"
        )
        val out = facts(
            status = status.replace("owner=ios", "owner=duo"),
            dump = dumpWithSameBuild,
            health = ModuleHealth(
                ModuleState.OK,
                1L,
                0L,
                ModuleMode.IOS,
                runningVersion = "2.1.3"
            ),
            appVersion = "2.1.3"
        )
        assertTrue(out.contains("mode: OK (Duo active)"))
    }

    // A live status is proof the module runs; a NEVER_LOADED heartbeat must not contradict it in the
    // mode line, even when the dump is the same build (so the stale-dump branch does not apply).
    @Test
    fun `a live status overrides a never loaded heartbeat in the mode line`() {
        val sameBuildDump = dump.replace(
            "Duo Status Bar diagnostic dump",
            "Duo Status Bar diagnostic dump\nversion: 2.1.3 (code 113, debug=false)"
        )
        val out = facts(
            status = "process=com.android.systemui pid=1 · owner=ios · loaded",
            dump = sameBuildDump,
            health = ModuleHealth(
                ModuleState.NEVER_LOADED,
                1L,
                0L,
                ModuleMode.IOS,
                runningVersion = "2.1.3"
            ),
            appVersion = "2.1.3"
        )
        assertTrue("the live owner decides the mode: $out", out.contains("mode: OK (iOS active)"))
        assertFalse(
            "a never-loaded heartbeat must not appear on the mode line: $out",
            out.lineSequence().first { it.startsWith("mode:") }.contains("NEVER_LOADED")
        )
    }

    @Test
    fun `mode design last change process uptime and deaths are stated`() {
        val out = facts()
        assertTrue(out.startsWith("=== per-piece status ==="))
        assertTrue(out.contains("mode: OK (iOS active)"))
        assertTrue(out.contains("design: new"))
        assertTrue(out.contains("last settings change: 2026-01-01 00:00:00 keys=ios_mode rev=7"))
        assertTrue(out.contains("process=com.android.systemui"))
        assertTrue(out.contains("pid=7525"))
        assertTrue(out, out.contains("uptime: 1234s"))
        assertTrue(out.contains("systemui deaths this boot: deaths=2"))
    }

    @Test
    fun `duo attach and rive failure are read from the status`() {
        val withRive = status + " · riveBind=surface"
        val out = facts(status = withRive)
        assertTrue(out.contains("duo attach: attached=true stage=2"))
        assertTrue(out.contains("owner=ios"))
        assertTrue(out.contains("root=app-settings"))
        assertTrue(out.contains("rive bind: reason=surface"))
    }

    @Test
    fun `v3 attach hide and verdict come from the dump`() {
        val out = facts()
        assertTrue(out.contains("v3 attach: surface=home creations=1 verdict=ok"))
        assertTrue(out.contains("v3 attach: surface=keyguard creations=1 verdict=ok"))
        assertTrue(out.contains("v3 hide: surface=home piece=wifi route=ignored_slots state=proven"))
        assertTrue(out.contains("v3 hide: surface=home piece=battery route=hold state=proven"))
        assertTrue(out.contains("ios verdict: family=oxygenos route=v3 beta=on"))
    }

    @Test
    fun `r43 v3 host churn lines do not change the ios verdict`() {
        val withChurn = dump.replace(
            "  ios verdict:",
            "  v3 host create: row=MiuiStatusBatteryContainer#system_icons surface=qs count=1 pass=4 surfaceCreates=4 rowHex=0x1 engine=0x2\n" +
                "  v3 host release: surface=qs row=MiuiStatusBatteryContainer#system_icons rowHex=0x1 engine=0x2 reason=surface_churn\n" +
                "  v3 host reap: surface=qs row=MiuiStatusBatteryContainer#system_icons rowHex=0x1 engine=0x2\n" +
                "  v3 surface_churn_stop: surface=qs creates=4 windowMs=10000\n" +
                "  ios verdict:"
        )
        assertEquals(facts(), facts(dump = withChurn))
        val out = facts(dump = withChurn)
        assertTrue(out.contains("v3 attach: surface=home creations=1"))
        assertTrue(out.contains("ios verdict: family=oxygenos route=v3 beta=on"))
        assertFalse(
            "internal churn log lines must not be printed as report facts",
            out.contains("surface_churn_stop")
        )
    }

    @Test
    fun `v3 facts are bounded even with many hide lines`() {
        val many = buildString {
            appendLine("Duo Status Bar diagnostic dump")
            appendLine("module:")
            repeat(20) { appendLine("  v3 hide: surface=home piece=wifi route=ignored_slots state=proven n=$it") }
        }
        val out = facts(dump = many)
        assertTrue("the first hide lines are printed", out.contains("v3 hide: surface=home piece=wifi"))
        assertTrue("the tail is summarised, not dropped silently", out.contains("v3 hide: truncated:"))
    }

    @Test
    fun `absent facts print a missing reason instead of disappearing`() {
        val out = facts(
            status = "",
            dump = "",
            settings = null,
            health = null,
            lastChange = null,
            revision = 0L,
            captureText = ""
        )
        assertTrue(out.contains("duo attach: attached=missing:"))
        assertTrue(out.contains("rive bind: missing:"))
        assertTrue(out.contains("v3 attach: missing:"))
        assertTrue(out.contains("v3 hide: missing:"))
        assertTrue(out.contains("ios verdict: missing:"))
        assertTrue(out.contains("mode: missing:"))
        assertTrue(out.contains("design: missing:"))
        assertTrue(out.contains("last settings change: ${SettingsHistory.ABSENT}"))
        assertTrue(out.contains("process: missing:"))
        assertTrue(out.contains("uptime: missing:"))
        assertTrue(out.contains("systemui deaths this boot: missing:"))
    }

    @Test
    fun `a failed capture makes uptime and deaths say the capture failed`() {
        val out = facts(captureText = "", captureFailure = "IllegalStateException: boom")
        assertTrue(out.contains("uptime: missing:capture failed: IllegalStateException: boom"))
        assertTrue(out.contains("systemui deaths this boot: missing:capture failed: IllegalStateException: boom"))
    }

    @Test
    fun `an empty module status falls back to the dump systemui line`() {
        val out = facts(status = "")
        assertTrue(out.contains("process=com.android.systemui"))
        assertTrue(out.contains("pid=7525"))
        assertTrue(out.contains("stage=2"))
    }

    // R37-A1: the dump's module section carries the Canvas reason, the last freeze, the StageTrace
    // stop ledger and the Duo host/row decisions. The report prints them verbatim, in dump order.
    @Test
    fun `renderer mode stage and duo facts come from the dump`() {
        val stageLine =
            "attach: stage=v3_home state=stop candidate=android.widget.FrameLayout#0 " +
                "size=1080x120 reason=no_seat"
        val hostLine =
            "duo host: stage=duo_host_home state=found candidate=android.widget.FrameLayout#0 " +
                "size=1080x120 row=1 reason=ok"
        val rowLine =
            "duo row: surface=home host=android.widget.FrameLayout#0 size=1080x120 " +
                "seat=56x56 draw=3 container=android.widget.FrameLayout"
        val dump = """
            Duo Status Bar diagnostic dump
            module:
              stage=0
              mode: frozen=duo requested=off
              rendererReason=init_failed
              $stageLine
              $hostLine
              $rowLine
              duo size: stage=duo_size state=ready side=56 height=56 base=168 cap=56 owner=home
        """.trimIndent()

        val out = facts(dump = dump)

        assertTrue(out.contains("renderer reason: init_failed"))
        assertTrue(out.contains("mode freeze: frozen=duo requested=off"))
        assertTrue(out.contains(stageLine))
        assertTrue(out.contains(hostLine))
        assertTrue(out.contains(rowLine))
        assertFalse("duo size stays in the dump, not the report summary:\n$out", out.contains("duo size:"))
    }

    // A healthy/old module has none of the R37 lines; each fact says missing:<why> instead of vanishing.
    @Test
    fun `absent renderer mode stage and duo facts say missing`() {
        val out = facts(dump = "Duo Status Bar diagnostic dump\nmodule:\n  stage=2")
        assertTrue(out.contains("renderer reason: missing:no renderer reason (not Canvas or old build)"))
        assertTrue(
            out.contains(
                "mode freeze: missing:no mode freeze line in dump (pre-freeze, off, or old build)"
            )
        )
        assertTrue(
            out.contains("attach stage: missing:no stopping stage recorded (module healthy or old build)")
        )
        assertTrue(
            out.contains("duo row: missing:no duo host/row line in dump (Duo inactive or old build)")
        )
    }

    @Test
    fun `stage and duo lines are bounded and the overflow is named`() {
        val dump = buildString {
            appendLine("Duo Status Bar diagnostic dump")
            appendLine("module:")
            repeat(9) { appendLine("  attach: stage=s$it state=stop candidate=- size=- reason=r$it") }
            repeat(11) {
                appendLine("  duo row: surface=home host=h$it size=- seat=0x0 draw=0 container=-")
            }
        }
        val out = facts(dump = dump)

        assertEquals(8, out.lineSequence().count { it.startsWith("attach: stage=s") })
        assertEquals(10, out.lineSequence().count { it.startsWith("duo row: surface=home") })
        assertTrue(out.contains("attach stage: truncated:1 more line(s)"))
        assertTrue(out.contains("duo row: truncated:1 more line(s)"))
    }

    // M1: a pending update is exactly the path that used to drop the R37 facts. The live status still
    // names the Canvas reason and the freeze request; the per-piece ledger says which dump is missing.
    @Test
    fun `a pending-update report still names the live why fields`() {
        val out = facts(
            status = "process=com.android.systemui pid=1 · owner=duo · stage=0 · renderer=none · " +
                "attached=false · rendererReason=init_failed · modePending=ios",
            dump = "",
            health = ModuleHealth(
                ModuleState.NEEDS_RESTART,
                100L,
                200L,
                ModuleMode.IOS,
                runningVersion = "2.1.1"
            ),
            appVersion = "2.1.2"
        )

        val why = "stored dump is from the previous build; restart System UI to load this build"
        assertTrue("the Canvas reason must survive the pending-update return:\n$out", out.contains("renderer reason: init_failed"))
        assertTrue(out.contains("mode freeze: frozen=duo requested=ios (live status)"))
        assertTrue(out.contains("attach stage: missing:$why"))
        assertTrue(out.contains("duo row: missing:$why"))
    }

    // M1: a stale dump is the other early return. Nothing per-piece comes from the old dump, but the
    // live status reason/freeze and an explicit missing reason for the ledger must still be printed.
    @Test
    fun `a stale-dump report still names the live why fields`() {
        val staleDump = """
            Duo Status Bar diagnostic dump
            version: 2.1.1 (code 111, debug=false)
            module:
              stage=0 renderer=none attached=false
        """.trimIndent()
        val out = facts(
            status = "process=com.android.systemui pid=25754 · owner=ios · stage=0 · renderer=none · " +
                "attached=false · rendererReason=engine_canvas · modePending=duo",
            dump = staleDump,
            health = ModuleHealth(
                ModuleState.OK,
                100L,
                50L,
                ModuleMode.IOS,
                runningVersion = "2.1.3"
            ),
            appVersion = "2.1.3"
        )

        val why = "stored dump is from 2.1.1; per-piece facts belong to that build"
        assertTrue("the Canvas reason must survive the stale-dump return:\n$out", out.contains("renderer reason: engine_canvas"))
        assertTrue(out.contains("mode freeze: frozen=ios requested=duo (live status)"))
        assertTrue(out.contains("attach stage: missing:$why"))
        assertTrue(out.contains("duo row: missing:$why"))
    }

    // R38-C: an early `settings state=retry reason=no_answer` is superseded by the real attach; it must
    // not be presented as the current stage (22 of 36 attached u1207 reports).
    @Test
    fun `an attached report hides a superseded settings retry`() {
        val dump = """
            Duo Status Bar diagnostic dump
            module:
              attach: stage=settings state=retry candidate=- size=- reason=no_answer
        """.trimIndent()
        val out = facts(dump = dump)

        assertFalse(out, out.contains("attach: stage=settings"))
        assertTrue(
            out,
            out.contains("attach stage: none:attached stage=2 (early settings retry superseded)")
        )
    }

    // A detached report's settings retry is the real stop, so it stays verbatim.
    @Test
    fun `a detached report keeps its real settings retry`() {
        val dump = """
            Duo Status Bar diagnostic dump
            module:
              attach: stage=settings state=retry candidate=- size=- reason=no_answer
        """.trimIndent()
        val out = facts(
            status = "process=com.android.systemui pid=7525 · owner=ios · stage=0 · attached=false",
            dump = dump
        )

        assertTrue(
            out,
            out.contains("attach: stage=settings state=retry candidate=- size=- reason=no_answer")
        )
    }

    // Only the latest attach line per surface is the current one; another surface's stop remains.
    @Test
    fun `only the latest attach line per surface is printed`() {
        val dump = """
            Duo Status Bar diagnostic dump
            module:
              attach: stage=v3_host_home state=stop candidate=- size=- reason=no_battery_node
              attach: stage=v3_home state=stop candidate=- size=- reason=no_battery_node
              attach: stage=v3_host_keyguard state=stop candidate=- size=- reason=no_battery_node
        """.trimIndent()
        val out = facts(
            status = "process=com.android.systemui pid=7525 · owner=ios · stage=0 · attached=false",
            dump = dump
        )

        assertTrue(out, out.contains("attach: stage=v3_home state=stop"))
        assertTrue(
            "another surface's stop must stay: $out",
            out.contains("attach: stage=v3_host_keyguard state=stop")
        )
        assertFalse(
            "the superseded home host line must be dropped:\n$out",
            out.contains("attach: stage=v3_host_home")
        )
    }

    // Dropping the superseded settings line must not drop a real stop on another surface.
    @Test
    fun `an attached report keeps a real stop on another surface`() {
        val dump = """
            Duo Status Bar diagnostic dump
            module:
              attach: stage=settings state=retry candidate=- size=- reason=no_answer
              attach: stage=v3_home state=stop candidate=- size=- reason=no_battery_node
        """.trimIndent()
        val out = facts(dump = dump)

        assertTrue(out, out.contains("attach: stage=v3_home state=stop"))
        assertFalse(out, out.contains("attach: stage=settings"))
        assertFalse(out, out.contains("none:attached"))
    }
}
