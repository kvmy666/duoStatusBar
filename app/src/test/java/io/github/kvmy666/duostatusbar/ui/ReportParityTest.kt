package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.diagnostics.CaptureSection
import io.github.kvmy666.duostatusbar.diagnostics.RootCapture
import io.github.kvmy666.duostatusbar.diagnostics.SectionState
import io.github.kvmy666.duostatusbar.settings.AutoReportLedger
import io.github.kvmy666.duostatusbar.settings.AutoReportState
import io.github.kvmy666.duostatusbar.settings.AutoReportStore
import io.github.kvmy666.duostatusbar.settings.ConsentGate
import io.github.kvmy666.duostatusbar.settings.ConsentState
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import io.github.kvmy666.duostatusbar.settings.ReportDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R24: the manual and automatic reports are one report. The only allowed difference is the user message
 * (and, in the automatic pulse, the `why sent` block). Both must carry the same completeness sections
 * and the same rendered device capture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportParityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val capture = RootCapture(
        "root via /system/bin/su",
        listOf(
            CaptureSection(
                "capture route",
                SectionState.PRESENT,
                "",
                "rootAttempted=true\nrootOutcome=granted"
            ),
            CaptureSection("safe mode", SectionState.PRESENT, "", "counter=0\nsafeMode=no"),
            CaptureSection(
                "systemui deaths",
                SectionState.PRESENT,
                "",
                "deaths=0\nuptime=42s"
            )
        )
    )
    private val logs = capture.render()

    private fun report(problem: String): String = buildFullReport(
        context = context,
        problem = problem,
        settings = DuoSettings(),
        status = "",
        history = emptyList(),
        dump = "",
        moduleLoadAt = 0L,
        logs = logs,
        capture = capture,
        dumpAt = 0L,
        evidenceLive = true
    )

    private fun sectionLines(report: String): List<String> =
        report.lineSequence().filter { it.startsWith("section=") }.toList()

    private fun captureBody(report: String): String =
        report.substringAfter("===== device capture =====", "")

    private fun markerCount(report: String): Int =
        Regex("===== device capture =====").findAll(report).count()

    private fun withoutUserMessage(report: String): String {
        val lines = report.lines()
        val at = lines.indexOfFirst { it.trim() == "user message:" }
        if (at < 0) return report
        return (lines.take(at) + lines.drop(at + 2)).joinToString("\n")
    }

    @Test
    fun `manual and automatic reports carry the same sections and capture`() {
        val manual = report("the ring does not draw")
        val automatic = report("")

        assertEquals(sectionLines(manual), sectionLines(automatic))
        assertEquals(captureBody(manual), captureBody(automatic))
        assertEquals(withoutUserMessage(manual), automatic)
        assertEquals("the manual report must carry exactly one capture", 1, markerCount(manual))
        assertEquals("the automatic report must carry exactly one capture", 1, markerCount(automatic))
        assertTrue(
            "the automatic capture body must be the rendered capture",
            captureBody(automatic).contains("capture route")
        )
    }

    @Test
    fun `auto report facts read the ledger and day-roll sendsToday`() {
        val now = 10L * AutoReportLedger.DAY_MS + 1_000L
        val today = AutoReportLedger.dayOf(now)
        val store = AutoReportStore.open(context)

        store.save(
            AutoReportState(
                consent = ConsentState.YES,
                day = today - 1,
                sendsToday = 3,
                lastPulseAt = 123L,
                lastPulseResult = "zip_sent",
                lastFailure = "upload:IOException"
            )
        )
        val staleDay = autoReportFacts(context, now)
        assertEquals("a stored day that is not today reads as zero", 0, staleDay.sendsToday)
        assertEquals("yes", staleDay.consent)
        assertEquals(123L, staleDay.lastPulseAt)
        assertEquals("zip_sent", staleDay.lastPulseResult)
        assertEquals("upload:IOException", staleDay.lastFailure)

        store.save(
            AutoReportState(consent = ConsentState.YES, day = today, sendsToday = 2)
        )
        assertEquals(2, autoReportFacts(context, now).sendsToday)
    }

    @Test
    fun `the auto report section is present and names the effective consent`() {
        autoReportFacts(context)
        val diagnostics = buildDiagnostics(
            context = context,
            settings = DuoSettings(),
            status = "",
            history = emptyList(),
            dump = "",
            moduleLoadAt = 0L,
            capture = capture,
            captureText = logs
        )
        assertTrue("the auto report block must be present", diagnostics.contains("=== auto report ==="))
        assertTrue("the block must name the effective consent", diagnostics.contains("consentEffective="))
        assertFalse("a readable store must not render unavailable", diagnostics.contains("state=unavailable"))
    }

    @Test
    fun `an unreadable store falls back to factual defaults`() {
        val facts = fallbackAutoReportFacts()
        assertEquals("unknown", facts.consent)
        assertEquals(
            "the effective consent is the default policy",
            ConsentGate.enabled(ConsentState.UNANSWERED, ReportDefaults.ON_BY_DEFAULT),
            facts.consentEffective
        )
        assertEquals(ReportDefaults.ON_BY_DEFAULT, facts.onByDefault)
        assertEquals(0, facts.baselineSentVersion)
        assertEquals(0L, facts.lastPulseAt)
        assertEquals(0, facts.sendsToday)
    }

    @Test
    fun `every manual report path guards the capture and clears its busy flag in a finally`() {
        val src = listOf(
            java.io.File("src/main/java/io/github/kvmy666/duostatusbar/ui/DuoSettingsScreen.kt"),
            java.io.File("app/src/main/java/io/github/kvmy666/duostatusbar/ui/DuoSettingsScreen.kt"),
            java.io.File("../app/src/main/java/io/github/kvmy666/duostatusbar/ui/DuoSettingsScreen.kt")
        ).firstOrNull { it.isFile }?.readText()
            ?: throw AssertionError("DuoSettingsScreen.kt not found")
        assertTrue("manual captures must be guarded", src.contains("runCatching { RootLogs.collectSections(context) }"))
        assertFalse("no manual path may call the throwing collect", src.contains("RootLogs.collect(context)"))
        val finallyCount = Regex("""finally\s*\{""").findAll(src).count()
        assertTrue("each manual path must reset its busy flag in a finally", finallyCount >= 4)
        assertTrue("buildFullReport must receive the structured capture", src.contains("capture = capture"))
        assertTrue("buildFullReport must receive the capture failure", src.contains("captureFailure = captureFailure"))
    }
}
