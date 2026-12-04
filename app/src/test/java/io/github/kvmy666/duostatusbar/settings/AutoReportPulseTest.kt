package io.github.kvmy666.duostatusbar.settings

import io.github.kvmy666.duostatusbar.diagnostics.CaptureSection
import io.github.kvmy666.duostatusbar.diagnostics.RootCapture
import io.github.kvmy666.duostatusbar.diagnostics.SectionState
import io.github.kvmy666.duostatusbar.ui.DuoReport
import io.github.kvmy666.duostatusbar.ui.DuoReportInputs
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * One pulse: consent gate, one ZIP for new problems, the daily cap, and reporter failures that become
 * retryable fingerprints. All collection/sending is faked; the cost and
 * the privacy of the real ZIP writer are measured here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoReportPulseTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val identity = AutoReportIdentity("2.1.2", "OnePlus", "CPH2747", "oxygenos")
    private val attach = DetectedProblem("attach", "attach")

    private class FakeStore(var state: AutoReportState = AutoReportState(consent = ConsentState.YES)) :
        AutoReportStateStore {
        override fun load(): AutoReportState = state
        override fun save(state: AutoReportState) {
            this.state = state
        }
    }

    private class FakeCollector(
        var problems: List<DetectedProblem> = emptyList(),
        var freshness: BaselineFreshness = BaselineFreshness.FRESH,
        var evidenceComplete: Boolean = true,
        var failure: Throwable? = null,
        var deferDetail: String = "",
        var settleReason: String = ""
    ) {
        var calls = 0
        fun collect(): AutoReportCollected {
            calls++
            failure?.let { throw it }
            return AutoReportCollected(
                report = "diagnostics body",
                logs = "capture body",
                status = "status body",
                dump = "dump body",
                sections = 3,
                problems = problems,
                baselineFreshness = freshness,
                evidenceComplete = evidenceComplete,
                deferDetail = deferDetail,
                settleReason = settleReason
            )
        }
    }

    private class FakeZipper(var bytes: Long = 512, var failure: Throwable? = null) {
        var calls = 0
        val collected = mutableListOf<AutoReportCollected>()
        fun zip(input: AutoReportCollected): ZipArtifact {
            calls++
            collected += input
            failure?.let { throw it }
            return ZipArtifact(null, bytes)
        }
    }

    private class FakeSender(var zipOutcome: SendOutcome = SendOutcome.Sent) : AutoReportSender {
        var zipCalls = 0
        val zipCaptions = mutableListOf<String>()
        override fun sendZip(artifact: ZipArtifact, caption: String): SendOutcome {
            zipCalls++
            zipCaptions += caption
            return zipOutcome
        }
    }

    private fun pulse(
        store: FakeStore,
        collector: FakeCollector = FakeCollector(),
        zipper: FakeZipper = FakeZipper(),
        sender: FakeSender = FakeSender(),
        maxPerDay: Int = AutoReportLedger.MAX_SENDS_PER_DAY,
        now: Long = 10L * AutoReportLedger.DAY_MS,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT,
        baseline: BaselineTarget? = null
    ) = AutoReportPulse(
        store = store,
        clock = { now },
        elapsedClock = { 0L },
        identity = identity,
        collector = collector::collect,
        zipper = { zipper.zip(it) },
        sender = sender,
        maxPerDay = maxPerDay,
        baseline = baseline,
        onByDefault = onByDefault
    )

    @Test
    fun `unanswered sends one zip by default`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.UNANSWERED))
        val collector = FakeCollector(problems = listOf(attach))
        val sender = FakeSender()
        val result = pulse(store, collector, sender = sender).run()
        assertEquals(PulseAction.ZIP_SENT, result.action)
        assertEquals(1, collector.calls)
        assertEquals(1, sender.zipCalls)
    }

    @Test
    fun `unanswered collects nothing in the opt-in fallback`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.UNANSWERED))
        val collector = FakeCollector(problems = listOf(attach))
        val sender = FakeSender()
        val result = pulse(store, collector, sender = sender, onByDefault = false).run()
        assertEquals(PulseAction.SKIPPED_CONSENT, result.action)
        assertEquals(0, collector.calls)
        assertEquals(0, sender.zipCalls)
    }

    @Test
    fun `consent off collects nothing and sends nothing`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.NO))
        val collector = FakeCollector(problems = listOf(attach))
        val sender = FakeSender()
        val result = pulse(store, collector, sender = sender).run()
        assertEquals(PulseAction.SKIPPED_CONSENT, result.action)
        assertEquals(0, collector.calls)
        assertEquals(0, sender.zipCalls)
        assertEquals(ConsentState.NO, store.state.consent)
    }

    @Test
    fun `a stored no sends nothing until the re-ask is answered yes`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.NO))
        val collector = FakeCollector(problems = listOf(attach))
        val sender = FakeSender()

        val before = pulse(store, collector, sender = sender).run()
        assertEquals(PulseAction.SKIPPED_CONSENT, before.action)
        assertEquals(0, collector.calls)
        assertEquals(0, sender.zipCalls)

        // The one re-ask was answered Yes.
        store.state = store.state.copy(consent = ConsentState.YES)
        val after = pulse(store, collector, sender = sender).run()
        assertEquals(PulseAction.ZIP_SENT, after.action)
        assertEquals(1, sender.zipCalls)
    }

    @Test
    fun `no problem sends nothing`() {
        val store = FakeStore()
        val sender = FakeSender()
        val result = pulse(store, sender = sender).run()
        assertEquals(PulseAction.NOTHING, result.action)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, result.sends)
    }

    @Test
    fun `a new problem sends exactly one zip`() {
        val store = FakeStore()
        val sender = FakeSender()
        val result = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals(PulseAction.ZIP_SENT, result.action)
        assertEquals(1, sender.zipCalls)
        assertEquals(1, result.sends)
        assertTrue(store.state.sent.any { it.startsWith("attach|attach|") })
        assertTrue(store.state.pending.isEmpty())
        assertTrue(sender.zipCaptions.first().contains("attach|attach"))
    }

    @Test
    fun `a zip report explains why it was sent`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()
        val result = pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()
        assertEquals(PulseAction.ZIP_SENT, result.action)
        assertEquals(1, zipper.calls)
        val report = zipper.collected.single().report
        assertTrue(report.contains("=== why sent ==="))
        assertTrue(report.contains("fingerprints that triggered this report:"))
        assertTrue(report.contains("- attach|attach|2.1.2|CPH2747 (count=1)"))
        assertTrue("the collected body is kept", report.startsWith("diagnostics body"))
    }

    @Test
    fun `a repeat of a sent fingerprint is counted but not uploaded`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()
        val first = pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()
        assertEquals(PulseAction.ZIP_SENT, first.action)
        assertEquals(1, sender.zipCalls)
        val repeat = pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()
        assertEquals(PulseAction.NOTHING, repeat.action)
        assertEquals(1, zipper.calls)
        assertEquals("no second zip", 1, sender.zipCalls)
        assertEquals(0, repeat.sends)
        assertEquals("the repeat is counted", 1, store.state.counts["attach|attach|2.1.2|CPH2747"])
        assertEquals("the daily cap is not consumed", 1, store.state.sendsToday)
        assertTrue(store.state.pending.isEmpty())
    }

    @Test
    fun `a later new problem zip still carries the known repeat count`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()
        pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()
        pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()

        val next = pulse(
            store,
            FakeCollector(problems = listOf(DetectedProblem("fallback", "rive"))),
            zipper,
            sender
        ).run()

        assertEquals(PulseAction.ZIP_SENT, next.action)
        assertEquals(2, sender.zipCalls)
        val caption = sender.zipCaptions.last()
        assertTrue(caption.contains("new: fallback|rive|2.1.2|CPH2747"))
        assertTrue("the known count rides in the new zip", caption.contains("known:"))
        assertTrue(caption.contains("attach|attach|2.1.2|CPH2747=1"))
    }

    @Test
    fun `a pulse with no problems stays silent twice`() {
        // Simulates detection yielding nothing (e.g. update-pending no longer a problem).
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()
        repeat(2) {
            val result = pulse(store, FakeCollector(problems = emptyList()), zipper, sender).run()
            assertEquals(PulseAction.NOTHING, result.action)
        }
        assertEquals(0, zipper.calls)
        assertEquals(0, sender.zipCalls)
        assertTrue(store.state.pending.isEmpty())
        assertTrue(store.state.sent.isEmpty())
    }

    @Test
    fun `why sent lists only the new pending fingerprint`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()
        pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()
        val second = pulse(
            store,
            FakeCollector(problems = listOf(attach, DetectedProblem("fallback", "rive"))),
            zipper,
            sender
        ).run()
        assertEquals(PulseAction.ZIP_SENT, second.action)
        assertEquals(2, zipper.calls)
        val report = zipper.collected.last().report
        assertTrue(report.contains("=== why sent ==="))
        assertTrue(report.contains("- fallback|rive|2.1.2|CPH2747 (count=1)"))
        assertFalse(
            "an already-sent fingerprint is not a new trigger again",
            report.contains("attach|attach|2.1.2|CPH2747")
        )
    }

    @Test
    fun `why sent reports the coalesced count`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()
        pulse(store, FakeCollector(problems = listOf(attach, attach)), zipper, sender).run()
        assertEquals(1, zipper.calls)
        assertTrue(
            zipper.collected.single().report
                .contains("- attach|attach|2.1.2|CPH2747 (count=2)")
        )
    }

    @Test
    fun `whySentSection renders the exact block for pending entries only`() {
        val section = whySentSection(
            listOf(
                PendingProblem("attach|attach|2.1.2|CPH2747"),
                PendingProblem("fallback|rive|2.1.2|CPH2747", 3)
            )
        )
        assertEquals(
            "=== why sent ===\n" +
                "fingerprints that triggered this report:\n" +
                "- attach|attach|2.1.2|CPH2747 (count=1): " +
                "Duo owns the bar but did not attach after its retries\n" +
                "- fallback|rive|2.1.2|CPH2747 (count=3): " +
                "Rive could not draw the element; the bar fell back to Canvas",
            section
        )
    }

    @Test
    fun `a repeat is counted and a quiet pulse sends nothing`() {
        val store = FakeStore()
        val sender = FakeSender()
        pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        val repeat = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals(PulseAction.NOTHING, repeat.action)
        assertEquals(1, sender.zipCalls)
        assertEquals(0, repeat.sends)
        assertEquals(1, store.state.counts["attach|attach|2.1.2|CPH2747"])
        assertEquals(1, store.state.sendsToday)
        val quiet = pulse(store, FakeCollector(problems = emptyList()), sender = sender).run()
        assertEquals(PulseAction.NOTHING, quiet.action)
        assertEquals(1, sender.zipCalls)
        assertEquals(0, quiet.sends)
    }

    @Test
    fun `the daily cap keeps new work queued`() {
        val store = FakeStore()
        val sender = FakeSender()
        pulse(store, FakeCollector(problems = listOf(attach)), sender = sender, maxPerDay = 1).run()
        val capped = pulse(
            store,
            FakeCollector(problems = listOf(DetectedProblem("fallback", "rive"))),
            sender = sender,
            maxPerDay = 1
        ).run()
        assertEquals(PulseAction.CAPPED, capped.action)
        assertEquals(1, sender.zipCalls)
        assertTrue(store.state.pending.isNotEmpty())
        // The next day the queued problem is sent.
        val nextDay = pulse(
            store,
            FakeCollector(problems = emptyList()),
            sender = sender,
            maxPerDay = 1,
            now = 11L * AutoReportLedger.DAY_MS
        ).run()
        assertEquals(PulseAction.ZIP_SENT, nextDay.action)
    }

    @Test
    fun `a send failure becomes a reporter fingerprint retried next pulse`() {
        val store = FakeStore()
        val sender = FakeSender(zipOutcome = SendOutcome.Failed("IOException"))
        val failed = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals(PulseAction.FAILED, failed.action)
        assertTrue(store.state.pending.any { it.fingerprint.startsWith("reporter|upload:IOException|") })
        assertEquals(2, store.state.pending.size)
        // The retry succeeds and the caption names the reporter failure too.
        sender.zipOutcome = SendOutcome.Sent
        val retried = pulse(store, FakeCollector(problems = emptyList()), sender = sender).run()
        assertEquals(PulseAction.ZIP_SENT, retried.action)
        assertTrue(sender.zipCaptions.last().contains("reporter|upload:IOException"))
        assertTrue(store.state.pending.isEmpty())
    }

    @Test
    fun `a failed upload does not consume the daily cap`() {
        val store = FakeStore()
        val sender = FakeSender(zipOutcome = SendOutcome.Failed("IOException"))
        val failed = pulse(
            store,
            FakeCollector(problems = listOf(attach)),
            sender = sender,
            maxPerDay = 1
        ).run()
        assertEquals(PulseAction.FAILED, failed.action)
        assertEquals("a failed send is not a send", 0, failed.sends)
        assertEquals("a failed send must not use the daily cap", 0, store.state.sendsToday)

        sender.zipOutcome = SendOutcome.Sent
        val retried = pulse(
            store,
            FakeCollector(problems = emptyList()),
            sender = sender,
            maxPerDay = 1
        ).run()
        assertEquals(PulseAction.ZIP_SENT, retried.action)
        assertEquals(1, retried.sends)
        assertEquals(1, store.state.sendsToday)
    }

    @Test
    fun `three successful sends cap the day`() {
        val store = FakeStore()
        val sender = FakeSender()
        val problems = listOf(
            DetectedProblem("attach", "attach"),
            DetectedProblem("fallback", "rive"),
            DetectedProblem("module", "module-load")
        )
        problems.forEach { problem ->
            val sent = pulse(
                store,
                FakeCollector(problems = listOf(problem)),
                sender = sender
            ).run()
            assertEquals(PulseAction.ZIP_SENT, sent.action)
            assertEquals(1, sent.sends)
        }
        assertEquals(3, store.state.sendsToday)
        assertEquals(3, sender.zipCalls)

        val capped = pulse(
            store,
            FakeCollector(problems = listOf(DetectedProblem("hook", "panel"))),
            sender = sender
        ).run()
        assertEquals(PulseAction.CAPPED, capped.action)
        assertEquals(0, capped.sends)
        assertEquals("a capped pulse sends nothing", 3, sender.zipCalls)
        assertTrue(store.state.pending.isNotEmpty())
    }

    @Test
    fun `a zip failure becomes a reporter fingerprint and sends no zip`() {
        val store = FakeStore()
        val sender = FakeSender()
        val result = pulse(
            store,
            FakeCollector(problems = listOf(attach)),
            FakeZipper(failure = IllegalStateException("no dir")),
            sender
        ).run()
        assertEquals(PulseAction.FAILED, result.action)
        assertEquals(0, sender.zipCalls)
        assertTrue(store.state.pending.any { it.fingerprint.startsWith("reporter|zip:IllegalStateException|") })
    }

    @Test
    fun `a zip unavailable stage is kept instead of the exception class`() {
        val store = FakeStore()
        val sender = FakeSender()
        val result = pulse(
            store,
            FakeCollector(problems = listOf(attach)),
            FakeZipper(failure = IllegalStateException("zip unavailable: write:IOException")),
            sender
        ).run()
        assertEquals(PulseAction.FAILED, result.action)
        assertEquals(0, sender.zipCalls)
        assertEquals("zip:write:IOException", store.state.lastFailure)
        assertTrue(
            "the reporter fingerprint must name the stage, not the class",
            store.state.pending.any { it.fingerprint.startsWith("reporter|zip:write:IOException|") }
        )
    }

    @Test
    fun `a collect failure becomes a reporter fingerprint with no send`() {
        val store = FakeStore()
        val sender = FakeSender()
        val result = pulse(
            store,
            FakeCollector(failure = IllegalStateException("boom")),
            sender = sender
        ).run()
        assertEquals(PulseAction.FAILED, result.action)
        assertEquals(0, sender.zipCalls)
        assertTrue(store.state.pending.any { it.fingerprint.startsWith("reporter|collect:IllegalStateException|") })
    }

    @Test
    fun `a collector that cannot read anything reports collector error`() {
        val store = FakeStore()
        val sender = FakeSender()
        val unreadable = ProblemDetector.detect(
            ProblemInputs(
                capture = RootCapture(
                    "none",
                    listOf(
                        CaptureSection("capture route", SectionState.UNREADABLE, "no route"),
                        CaptureSection("logcat (DuoSB)", SectionState.UNREADABLE, "permission denied")
                    )
                )
            )
        )
        val result = pulse(store, FakeCollector(problems = unreadable), sender = sender).run()
        assertEquals(PulseAction.ZIP_SENT, result.action)
        assertTrue(sender.zipCaptions.first().contains("collector|capture"))
    }

    @Test
    fun `the pulse cost is reported and logged`() {
        var nanos = 0L
        val store = FakeStore()
        val sender = FakeSender()
        val pulse = AutoReportPulse(
            store = store,
            clock = { 10L * AutoReportLedger.DAY_MS },
            elapsedClock = { val value = nanos; nanos += 7; value },
            identity = identity,
            collector = {
                AutoReportCollected(
                    "diag", "logs", "status", "dump", 4,
                    listOf(attach, DetectedProblem("fallback", "rive"))
                )
            },
            zipper = { ZipArtifact(null, 1234) },
            sender = sender
        )
        val result = pulse.run()
        assertEquals(7L, result.elapsedMs)
        assertEquals(1234L, result.zipBytes)
        assertEquals(2, result.problems)
        assertEquals(4, result.sections)
        assertEquals(1, result.sends)
        assertEquals(
            "auto report pulse: ms=7 bytes=1234 problems=2 sends=1",
            result.logLine()
        )
    }

    @Test
    fun `a dead collection exposes no status or dump to the zip`() {
        val collected = AutoReportCollected(
            report = "diag",
            logs = "logs",
            status = "STATUS-MARKER",
            dump = "DUMP-MARKER",
            sections = 0,
            problems = emptyList(),
            dumpAt = 123L,
            evidenceLive = false
        )
        assertEquals("", collected.evidenceStatus)
        assertEquals("", collected.evidenceDump)
        assertEquals(0L, collected.evidenceDumpAt)
    }

    /** R24 addendum B: thin evidence must never be zipped, and the queue must survive. */
    @Test
    fun `thin evidence with a pending problem sends nothing and keeps the queue`() {
        val queued = PendingProblem("attach|attach|2.1.2|CPH2747", 2)
        val counts = mapOf("fallback|rive|2.1.2|CPH2747" to 3)
        val store = FakeStore(
            AutoReportState(consent = ConsentState.YES, pending = listOf(queued), counts = counts)
        )
        val zipper = FakeZipper()
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.FRESH, evidenceComplete = false),
            zipper,
            sender
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals("evidence-thin", result.detail)
        assertEquals(0, result.sends)
        assertEquals(0, zipper.calls)
        assertEquals(0, sender.zipCalls)
        assertEquals("the queue must be kept", listOf(queued), store.state.pending)
        assertEquals("the counts must be kept", counts, store.state.counts)
        assertEquals(0, store.state.baselineSentVersion)
    }

    @Test
    fun `the queued problem is sent once the evidence is complete`() {
        val queued = PendingProblem("attach|attach|2.1.2|CPH2747", 2)
        val store = FakeStore(
            AutoReportState(consent = ConsentState.YES, pending = listOf(queued))
        )
        val sender = FakeSender()

        pulse(
            store,
            FakeCollector(evidenceComplete = false),
            sender = sender
        ).run()
        assertEquals(0, sender.zipCalls)

        val sent = pulse(
            store,
            FakeCollector(evidenceComplete = true, problems = emptyList()),
            sender = sender
        ).run()
        assertEquals(PulseAction.ZIP_SENT, sent.action)
        assertEquals(1, sender.zipCalls)
        assertTrue(store.state.pending.isEmpty())

        val quiet = pulse(store, FakeCollector(), sender = sender).run()
        assertEquals(PulseAction.NOTHING, quiet.action)
        assertEquals("the queue is never sent twice", 1, sender.zipCalls)
    }

    @Test
    fun `a never-loaded thin collection returns no zip and keeps counts`() {
        val counts = mapOf("attach|attach|2.1.2|CPH2747" to 2)
        val store = FakeStore(AutoReportState(consent = ConsentState.YES, counts = counts))
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.NOT_LOADED, evidenceComplete = false),
            sender = sender
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals(0, sender.zipCalls)
        assertEquals(counts, store.state.counts)
    }

    @Test
    fun `a stale thin collection returns no zip and keeps counts`() {
        val counts = mapOf("attach|attach|2.1.2|CPH2747" to 2)
        val store = FakeStore(AutoReportState(consent = ConsentState.YES, counts = counts))
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.STALE, evidenceComplete = false),
            sender = sender
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals(0, sender.zipCalls)
        assertEquals(counts, store.state.counts)
    }

    @Test
    fun `a fresh thin pulse with nothing owed defers without a re-check`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.YES))
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(
                freshness = BaselineFreshness.FRESH,
                evidenceComplete = false,
                deferDetail = "evidence-thin:fresh-no-dump"
            ),
            sender = sender
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals("evidence-thin:fresh-no-dump", result.detail)
        assertEquals(0, sender.zipCalls)
    }

    @Test
    fun `a fresh thin pulse with an unpaid baseline defers without sending or re-checking`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.YES))
        val sender = FakeSender()

        val result = AutoReportPulse(
            store = store,
            clock = { 10L * AutoReportLedger.DAY_MS },
            elapsedClock = { 0L },
            identity = identity,
            collector = {
                AutoReportCollected(
                    report = "diag",
                    logs = "logs",
                    status = "status",
                    dump = "dump",
                    sections = 0,
                    problems = emptyList(),
                    baselineFreshness = BaselineFreshness.FRESH,
                    evidenceComplete = false,
                    deferDetail = "evidence-thin:fresh-no-dump"
                )
            },
            zipper = { ZipArtifact(null, 0) },
            sender = sender,
            baseline = BaselineTarget(117, 0L)
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals(0, sender.zipCalls)
    }

    @Test
    fun `a fresh thin pulse with a queued problem defers without sending or re-checking`() {
        val queued = PendingProblem("attach|attach|2.1.2|CPH2747", 2)
        val store = FakeStore(AutoReportState(consent = ConsentState.YES, pending = listOf(queued)))
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.FRESH, evidenceComplete = false),
            sender = sender
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals(0, sender.zipCalls)
    }

    @Test
    fun `a thin collection records the specific defer detail as the last failure`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.YES))
        val now = 10L * AutoReportLedger.DAY_MS
        val result = pulse(
            store,
            FakeCollector(
                freshness = BaselineFreshness.STALE,
                evidenceComplete = false,
                deferDetail = "evidence-thin:stale"
            ),
            sender = FakeSender(),
            now = now
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals("evidence-thin:stale", result.detail)
        assertEquals("evidence-thin:stale", store.state.lastFailure)
    }

    @Test
    fun `a successful pulse records its result and time`() {
        val store = FakeStore()
        val now = 10L * AutoReportLedger.DAY_MS
        val result = pulse(
            store,
            FakeCollector(problems = listOf(attach)),
            sender = FakeSender(),
            now = now
        ).run()
        assertEquals(PulseAction.ZIP_SENT, result.action)
        assertEquals(now, store.state.lastPulseAt)
        assertEquals("zip_sent", store.state.lastPulseResult)
        assertTrue(store.state.lastFailure.isEmpty())
    }

    @Test
    fun `a failure is recorded and a later success keeps the failure`() {
        val store = FakeStore()
        val sender = FakeSender(zipOutcome = SendOutcome.Failed("IOException"))
        val firstNow = 10L * AutoReportLedger.DAY_MS
        pulse(store, FakeCollector(problems = listOf(attach)), sender = sender, now = firstNow).run()
        assertEquals("failed", store.state.lastPulseResult)
        assertEquals("upload:IOException", store.state.lastFailure)
        assertEquals(firstNow, store.state.lastPulseAt)

        sender.zipOutcome = SendOutcome.Sent
        val secondNow = 11L * AutoReportLedger.DAY_MS
        val retry = pulse(
            store,
            FakeCollector(problems = emptyList()),
            sender = sender,
            now = secondNow
        ).run()
        assertEquals(PulseAction.ZIP_SENT, retry.action)
        assertEquals("zip_sent", store.state.lastPulseResult)
        assertEquals(secondNow, store.state.lastPulseAt)
        assertEquals("a success must not erase the previous failure", "upload:IOException", store.state.lastFailure)
    }

    @Test
    fun `a thin collection records evidence-thin and stamps nothing`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.YES))
        val now = 10L * AutoReportLedger.DAY_MS
        val deferred = AutoReportPulse(
            store = store,
            clock = { now },
            elapsedClock = { 0L },
            identity = identity,
            collector = {
                AutoReportCollected(
                    report = "diag",
                    logs = "logs",
                    status = "status",
                    dump = "dump",
                    sections = 0,
                    problems = emptyList(),
                    baselineFreshness = BaselineFreshness.STALE,
                    evidenceComplete = false
                )
            },
            zipper = { ZipArtifact(null, 0) },
            sender = FakeSender(),
            baseline = BaselineTarget(117, 0L)
        ).run()
        assertEquals(PulseAction.DEFERRED, deferred.action)
        assertEquals("deferred", store.state.lastPulseResult)
        assertEquals("evidence-thin", store.state.lastFailure)
        assertEquals(now, store.state.lastPulseAt)
    }

    @Test
    fun `the reporter fingerprint names the upload phase`() {
        val store = FakeStore()
        val sender = FakeSender(zipOutcome = SendOutcome.Failed("SocketTimeoutException:body"))
        val result = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals(PulseAction.FAILED, result.action)
        assertTrue(
            "the fingerprint must distinguish body from connect: ${store.state.pending}",
            store.state.pending.any {
                it.fingerprint.startsWith("reporter|upload:SocketTimeoutException:body|")
            }
        )
        assertEquals("upload:SocketTimeoutException:body", store.state.lastFailure)
    }

    @Test
    fun `a delivery-unknown upload is treated as sent and never queued again`() {
        assertTrue(
            "delivery-unknown maps to sent on the automatic path",
            TelegramLog.relayResult(
                TelegramLog.UploadOutcome(
                    body = null,
                    delivered = true,
                    error = "",
                    deliveryUnknown = true
                )
            ).sent
        )
        val store = FakeStore()
        val sender = FakeSender(zipOutcome = SendOutcome.Sent)
        pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        val repeat = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals(PulseAction.NOTHING, repeat.action)
        assertEquals("a delivery-unknown report is never re-sent", 1, sender.zipCalls)
        assertTrue(store.state.pending.none { it.fingerprint.startsWith("reporter|upload:") })
    }

    @Test
    fun `planted private values never reach the automatic zip`() {
        // The automatic path writes through the same DuoReport writer (and C2's redaction choke point).
        val destination = File(tmp.root, "auto.zip")
        val planted = listOf(
            "ssid=HomeNetwork",
            "carrierName=Vodafone",
            "account=alice@example.com",
            "+44 20 7946 0958",
            "imei=123456789012345",
            "serial=ABC123456",
            "text='Alice sent a message'"
        ).joinToString("\n")
        DuoReport.writeZip(
            destination,
            DuoReportInputs(
                generatedAt = "2026-01-01T00:00:00",
                appVersion = "2.1.2",
                buildType = "release",
                device = mapOf("model" to "CPH2747"),
                adapter = mapOf("id" to "oxygenos"),
                diagnostics = planted,
                moduleLog = planted,
                logcat = planted,
                diagnosticsDump = planted
            )
        )
        ZipFile(destination).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertTrue(names.containsAll(listOf("manifest.json", "diagnostics.txt", "module-log.txt", "logcat.txt")))
            names.filter { it.endsWith(".txt") }.forEach { name ->
                val text = zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }
                assertFalse("$name leaked the SSID", text.contains("HomeNetwork"))
                assertFalse("$name leaked the carrier", text.contains("Vodafone"))
                assertFalse("$name leaked the email", text.contains("alice@example.com"))
                assertFalse("$name leaked the phone", text.contains("7946"))
                assertFalse("$name leaked the IMEI", text.contains("123456789012345"))
                assertFalse("$name leaked the serial", text.contains("ABC123456"))
                assertFalse("$name leaked the view text", text.contains("Alice sent a message"))
            }
        }
    }

    @Test
    fun `the baseline caption and why-sent name the settle reason`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()
        val collector = FakeCollector(settleReason = "surface_not_observed")

        val result = pulse(
            store,
            collector,
            zipper,
            sender,
            baseline = BaselineTarget(117, 0L)
        ).run()

        assertEquals(PulseAction.BASELINE_SENT, result.action)
        val caption = sender.zipCaptions.last()
        assertTrue(caption, caption.contains("baseline for 2.1.2 (117) settle=surface_not_observed"))
        assertTrue(zipper.collected.last().report.contains("settle=surface_not_observed"))
    }

    @Test
    fun `an empty or none settle reason adds no token to the baseline`() {
        listOf("", "none").forEach { reason ->
            val store = FakeStore()
            val sender = FakeSender()
            val zipper = FakeZipper()

            val result = pulse(
                store,
                FakeCollector(settleReason = reason),
                zipper,
                sender,
                baseline = BaselineTarget(117, 0L)
            ).run()

            assertEquals(PulseAction.BASELINE_SENT, result.action)
            assertFalse("reason='$reason'", sender.zipCaptions.last().contains("settle="))
            assertFalse("reason='$reason'", zipper.collected.last().report.contains("settle="))
        }
    }
}
