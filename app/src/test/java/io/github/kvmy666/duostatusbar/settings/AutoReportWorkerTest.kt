package io.github.kvmy666.duostatusbar.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A thrown pulse is retried through WorkManager backoff, its failure is persisted for the next pulse,
 * and the first-pulse stamp stays pending so the retry is not pushed to the 24 h periodic run.
 */
class AutoReportWorkerTest {

    @Test
    fun `a successful pulse marks the first pulse done`() {
        var markings = 0
        var persisted = 0
        val outcome = finishPulse(
            failure = null,
            markFirstPulseDone = { markings++ },
            persistFailure = { persisted++ },
            log = { }
        )
        assertEquals(PulseAttempt.SUCCESS, outcome)
        assertEquals(1, markings)
        assertEquals(0, persisted)
    }

    @Test
    fun `a failed pulse is retried, persisted and never marked done`() {
        var markings = 0
        val persisted = mutableListOf<Throwable>()
        val failure = IllegalStateException("pulse")
        val outcome = finishPulse(
            failure = failure,
            markFirstPulseDone = { markings++ },
            persistFailure = { persisted += it },
            log = { }
        )
        assertEquals(PulseAttempt.RETRY, outcome)
        assertEquals("a failed pulse must be retried, not hidden", 0, markings)
        assertEquals(listOf(failure), persisted)
    }

    @Test
    fun `a persistence failure is logged and the pulse still retries`() {
        var markings = 0
        val logs = mutableListOf<String>()
        val outcome = finishPulse(
            failure = IllegalStateException("pulse"),
            markFirstPulseDone = { markings++ },
            persistFailure = { throw IllegalArgumentException("store") },
            log = { logs += it }
        )
        assertEquals(PulseAttempt.RETRY, outcome)
        assertEquals(0, markings)
        assertTrue(
            "the nested persistence failure must be logged: $logs",
            logs.any { it.contains("IllegalArgumentException") }
        )
        assertTrue(
            "the pulse failure must still be logged: $logs",
            logs.any { it.contains("IllegalStateException") }
        )
    }

    @Test
    fun `only a returned FAILED pulse is retried`() {
        val expected = mapOf(
            PulseAction.FAILED to PulseAttempt.RETRY,
            PulseAction.NOTHING to PulseAttempt.SUCCESS,
            PulseAction.ZIP_SENT to PulseAttempt.SUCCESS,
            PulseAction.CAPPED to PulseAttempt.SUCCESS,
            PulseAction.SKIPPED_CONSENT to PulseAttempt.SUCCESS
        )
        for ((action, attempt) in expected) {
            assertEquals(
                "action=$action must map to $attempt",
                attempt,
                pulseOutcome(PulseResult(action = action))
            )
        }
    }

    /**
     * Owner addendum A: the re-check triggers are boot, app open, package replaced and the periodic
     * pulse. A thin pulse only defers; it must not chain a private baseline re-check or carry a
     * `baselineDeferred` flag the worker can act on.
     */
    @Test
    fun `a thin pulse never schedules a private baseline re-check`() {
        val sources = listOf(
            "settings/AutoReportPulse.kt",
            "settings/AutoReportWorker.kt",
            "settings/AutoReportManager.kt",
            "settings/AutoReportBaseline.kt"
        ).joinToString("\n") { sourceOf(it) }
        assertFalse(
            "the 2 h re-check chain and its flag must be gone",
            sources.contains("scheduleBaselineRecheck") || sources.contains("baselineDeferred")
        )
        assertFalse("the re-check delay constant must be gone", sources.contains("RECHECK_MS"))
    }

    @Test
    fun `the retry chain is bounded by the hard cap`() {
        assertTrue(shouldRetryPulse(0))
        assertTrue(shouldRetryPulse(MAX_PULSE_ATTEMPTS - 1))
        assertFalse(shouldRetryPulse(MAX_PULSE_ATTEMPTS))
        assertFalse("an attempt past the cap must not retry", shouldRetryPulse(MAX_PULSE_ATTEMPTS + 3))
    }

    @Test
    fun `the worker result rule uses the cap`() {
        assertEquals(PulseVerdict.RETRY, pulseResultFor(0, PulseAttempt.RETRY))
        assertEquals(
            PulseVerdict.RETRY,
            pulseResultFor(MAX_PULSE_ATTEMPTS - 1, PulseAttempt.RETRY)
        )
        assertEquals(
            PulseVerdict.FAIL,
            pulseResultFor(MAX_PULSE_ATTEMPTS, PulseAttempt.RETRY)
        )
    }

    /**
     * R37: the four automatic enqueues (first, baseline, periodic and the consent-toggle first pulse)
     * each carry the trigger input so the report can name what caused it. This source pin is weak: it
     * proves the call exists, not that it runs on every enqueue. [ReportTriggerTest] pins the tokens.
     */
    @Test
    fun `all four automatic enqueues carry the trigger input`() {
        val src = sourceOf("settings/AutoReportManager.kt")
        val calls = Regex(Regex.escape("setInputData(workDataOf(ReportTrigger.KEY")).findAll(src).count()
        assertEquals("expected one trigger input per enqueue: $calls", 4, calls)
    }

    private fun sourceOf(relative: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/$relative"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel"))
            .firstOrNull { it.isFile }
            ?: throw AssertionError("$relative not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
