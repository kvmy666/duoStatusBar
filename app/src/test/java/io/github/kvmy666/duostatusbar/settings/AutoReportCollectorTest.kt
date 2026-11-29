package io.github.kvmy666.duostatusbar.settings

import io.github.kvmy666.duostatusbar.diagnostics.CaptureSection
import io.github.kvmy666.duostatusbar.diagnostics.RootCapture
import io.github.kvmy666.duostatusbar.diagnostics.SectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A collector read that throws must become a recorded failure, never a silent `null` that reads as
 * "nothing to report". The label and the exception class travel to ProblemDetector as `collector|capture`.
 */
class AutoReportCollectorTest {

    @Test
    fun `a failed health read is recorded as health with its class`() {
        val failures = mutableListOf<String>()
        val health: ModuleHealth? = AutoReportManager.collectorRead("health", failures) {
            throw IllegalStateException("boom")
        }
        assertNull(health)
        assertEquals(listOf("health:IllegalStateException"), failures)
    }

    @Test
    fun `a failed module log read is recorded as module-log with its class`() {
        val failures = mutableListOf<String>()
        val log: String? = AutoReportManager.collectorRead("module-log", failures) {
            throw IllegalArgumentException("broken")
        }
        assertNull(log)
        assertEquals(listOf("module-log:IllegalArgumentException"), failures)
    }

    @Test
    fun `a recorded read failure queues a collector capture problem`() {
        val failures = mutableListOf("IllegalStateException: capture")
        AutoReportManager.collectorRead("health", failures) {
            throw IllegalStateException("boom")
        }
        val problems = ProblemDetector.detect(
            ProblemInputs(
                moduleEnabled = true,
                moduleState = ModuleState.OK,
                captureFailure = failures.joinToString("; "),
                capture = RootCapture(
                    "test",
                    listOf(
                        CaptureSection(
                            "app-side facts (no privilege)",
                            SectionState.PRESENT,
                            "",
                            "MODEL=test"
                        )
                    )
                )
            )
        )
        val collector = problems.firstOrNull { it.type == "collector" && it.location == "capture" }
        assertTrue("collector problem missing: $problems", collector != null)
        assertTrue(
            "failure class missing from detail: ${collector!!.detail}",
            collector.detail.contains("health:IllegalStateException")
        )
    }

    /**
     * R24: both report paths are one builder. The automatic collector must call [buildFullReport], so
     * `diagnostics.txt` carries the rendered capture instead of losing it; a second, capture-less
     * builder call is exactly the regression this guards.
     */
    @Test
    fun `the automatic collector uses the one full report builder`() {
        val src = sourceOf("settings/AutoReportManager.kt")
        assertTrue("the automatic collector must call buildFullReport", src.contains("buildFullReport("))
        assertFalse("the automatic collector must not use the capture-less builder", src.contains("buildDiagnostics("))
    }

    /**
     * Finding 1: a loaded module whose stored dump still names the previous build must be refreshed
     * before the collector classifies freshness, or the stored dump can be STALE forever.
     */
    @Test
    fun `the automatic collector refreshes a loaded module before classifying freshness`() {
        val src = sourceOf("settings/AutoReportManager.kt")
        val refreshAt = src.indexOf("SnapshotRefresh.refresh(context)")
        val classifyAt = src.lastIndexOf("AutoReportEligibility.freshnessFor(")
        assertTrue("the collector must refresh the snapshot", refreshAt > 0)
        assertTrue("freshness must be classified after the refresh", classifyAt > refreshAt)
        assertTrue(
            "the loaded-module gate must be a pure rule",
            src.contains("AutoReportEligibility.shouldRefresh(")
        )
    }

    @Test
    fun `the automatic collector passes the background flag to the root capture`() {
        val src = sourceOf("settings/AutoReportManager.kt")
        assertTrue(
            "the worker must not prompt for root again after a measured failure",
            src.contains("RootLogs.collectSections(context, background = true)")
        )
    }

    private fun sourceOf(relative: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/$relative"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel"))
            .firstOrNull { it.isFile }
            ?: throw AssertionError("$relative not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
