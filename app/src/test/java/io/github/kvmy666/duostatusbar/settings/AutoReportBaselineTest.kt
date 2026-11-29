package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R19: one baseline report per installed version for a consented install, even when no problem is
 * detected. A failed upload never stamps the version, a stale module defers until 48 h, and a pending
 * problem rides in the same ZIP instead of adding a second send.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoReportBaselineTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val identity = AutoReportIdentity("2.1.7", "OnePlus", "CPH2747", "oxygenos")
    private val nextIdentity = AutoReportIdentity("2.1.8", "OnePlus", "CPH2747", "oxygenos")
    private val attach = DetectedProblem("attach", "attach")

    private class FakeStore(
        var state: AutoReportState = AutoReportState(consent = ConsentState.YES)
    ) : AutoReportStateStore {
        override fun load(): AutoReportState = state
        override fun save(state: AutoReportState) {
            this.state = state
        }
    }

    /** Consent is revoked while the pulse collects; the second read must win and nothing is saved. */
    private class RevokingStore : AutoReportStateStore {
        var state = AutoReportState(consent = ConsentState.YES)
        var loads = 0
        var saves = 0

        override fun load(): AutoReportState {
            loads++
            return state.copy(consent = if (loads >= 2) ConsentState.NO else ConsentState.YES)
        }

        override fun save(state: AutoReportState) {
            saves++
            this.state = state
        }
    }

    private class RevokingAtStore(private val revokeAt: Int) : AutoReportStateStore {
        var state = AutoReportState(consent = ConsentState.YES)
        var loads = 0
        var saves = 0
        override fun load(): AutoReportState {
            loads++
            return state.copy(consent = if (loads >= revokeAt) ConsentState.NO else ConsentState.YES)
        }
        override fun save(state: AutoReportState) {
            saves++
            this.state = state
        }
    }

    private class FakeCollector(
        var problems: List<DetectedProblem> = emptyList(),
        var freshness: BaselineFreshness = BaselineFreshness.FRESH,
        var evidenceComplete: Boolean = true,
        var failure: Throwable? = null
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
                evidenceComplete = evidenceComplete
            )
        }
    }

    private class FakeZipper {
        var calls = 0
        val collected = mutableListOf<AutoReportCollected>()
        fun zip(input: AutoReportCollected): ZipArtifact {
            calls++
            collected += input
            return ZipArtifact(null, 512)
        }
    }

    private class FakeSender(var zipOutcome: SendOutcome = SendOutcome.Sent) : AutoReportSender {
        var zipCalls = 0
        var summaryCalls = 0
        val zipCaptions = mutableListOf<String>()

        override fun sendZip(artifact: ZipArtifact, caption: String): SendOutcome {
            zipCalls++
            zipCaptions += caption
            return zipOutcome
        }

        override fun sendSummary(text: String, caption: String): SendOutcome {
            summaryCalls++
            return SendOutcome.Sent
        }
    }

    private fun pulse(
        store: AutoReportStateStore,
        collector: FakeCollector = FakeCollector(),
        zipper: FakeZipper = FakeZipper(),
        sender: FakeSender = FakeSender(),
        identity: AutoReportIdentity = this.identity,
        versionCode: Int = 117,
        appUpdatedAt: Long = BASE,
        now: Long = BASE + HOUR,
        maxPerDay: Int = AutoReportLedger.MAX_SENDS_PER_DAY,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ) = AutoReportPulse(
        store = store,
        clock = { now },
        elapsedClock = { 0L },
        identity = identity,
        collector = collector::collect,
        zipper = { zipper.zip(it) },
        sender = sender,
        maxPerDay = maxPerDay,
        baseline = BaselineTarget(versionCode, appUpdatedAt),
        onByDefault = onByDefault
    )

    @Test
    fun `a consented install sends one baseline when no problem is detected`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()

        val result = pulse(store, FakeCollector(), zipper, sender).run()

        assertEquals(PulseAction.BASELINE_SENT, result.action)
        assertEquals(1, result.sends)
        assertEquals(1, sender.zipCalls)
        assertEquals(0, sender.summaryCalls)
        assertEquals(1, zipper.calls)
        assertEquals(117, store.state.baselineSentVersion)
        assertTrue(store.state.pending.isEmpty())
        assertEquals("BASELINE", sender.zipCaptions.single().lineSequence().first())
        assertTrue(zipper.collected.single().report.contains("baseline for 2.1.7 (117)"))
    }

    @Test
    fun `the same version never sends a second baseline`() {
        val store = FakeStore()
        val sender = FakeSender()

        pulse(store, sender = sender).run()
        val second = pulse(store, sender = sender).run()

        assertEquals(PulseAction.NOTHING, second.action)
        assertEquals(1, sender.zipCalls)
        assertEquals(117, store.state.baselineSentVersion)
    }

    @Test
    fun `a new version code sends a new baseline`() {
        val store = FakeStore()
        val sender = FakeSender()

        pulse(store, sender = sender).run()
        val next = pulse(
            store,
            sender = sender,
            identity = nextIdentity,
            versionCode = 118,
            appUpdatedAt = NEXT_BASE,
            now = NEXT_BASE + HOUR
        ).run()

        assertEquals(PulseAction.BASELINE_SENT, next.action)
        assertEquals(2, sender.zipCalls)
        assertEquals(118, store.state.baselineSentVersion)
    }

    @Test
    fun `a failed baseline upload does not stamp the version and is retried`() {
        val store = FakeStore()
        val sender = FakeSender(zipOutcome = SendOutcome.Failed("http-429"))

        val failed = pulse(store, sender = sender).run()

        assertEquals(PulseAction.FAILED, failed.action)
        assertEquals("a failed upload must not stamp the baseline", 0, store.state.baselineSentVersion)
        assertTrue(store.state.pending.any { it.fingerprint.startsWith("reporter|upload:http-429|") })

        sender.zipOutcome = SendOutcome.Sent
        val retried = pulse(store, sender = sender).run()

        assertEquals(PulseAction.ZIP_SENT, retried.action)
        assertEquals(1, retried.sends)
        assertEquals(117, store.state.baselineSentVersion)
        assertTrue(sender.zipCaptions.last().contains("baseline for 2.1.7 (117)"))
        assertTrue(store.state.pending.isEmpty())
    }

    @Test
    fun `pending problems and the baseline share one zip`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()

        val result = pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()

        assertEquals(PulseAction.ZIP_SENT, result.action)
        assertEquals("one send only", 1, sender.zipCalls)
        assertEquals(0, sender.summaryCalls)
        assertEquals(1, zipper.calls)
        assertEquals(117, store.state.baselineSentVersion)
        assertTrue(store.state.sent.any { it.startsWith("attach|attach|") })
        val caption = sender.zipCaptions.single()
        assertEquals("PROBLEM", caption.lineSequence().first())
        assertTrue(caption.contains("attach|attach"))
        val report = zipper.collected.single().report
        assertTrue(report.contains("baseline for 2.1.7 (117)"))
        assertTrue(report.contains("- attach|attach|2.1.7|CPH2747"))
    }

    @Test
    fun `known counts ride in the baseline zip instead of a second summary`() {
        val store = FakeStore(
            AutoReportState(
                consent = ConsentState.YES,
                counts = mapOf("attach|attach|2.1.7|CPH2747" to 2)
            )
        )
        val sender = FakeSender()

        val result = pulse(store, sender = sender).run()

        assertEquals(PulseAction.BASELINE_SENT, result.action)
        assertEquals(1, sender.zipCalls)
        assertEquals(0, sender.summaryCalls)
        assertTrue(sender.zipCaptions.single().contains("known:"))
        assertTrue(store.state.counts.isEmpty())
        assertEquals(117, store.state.baselineSentVersion)
    }

    /** R24 addendum A: a module that is not current sends no report, not even a counter summary. */
    @Test
    fun `a thin deferred baseline sends no summary and keeps the counts`() {
        val counts = mapOf("attach|attach|2.1.7|CPH2747" to 2)
        val store = FakeStore(
            AutoReportState(consent = ConsentState.YES, counts = counts)
        )
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.STALE, evidenceComplete = false),
            sender = sender,
            appUpdatedAt = BASE,
            now = BASE + HOUR
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals("evidence-thin", result.detail)
        assertEquals(0, sender.summaryCalls)
        assertEquals(0, sender.zipCalls)
        assertEquals("a deferred baseline must not stamp the version", 0, store.state.baselineSentVersion)
        assertFalse("a not-current module waits for boot/app-open", result.baselineDeferred)
        assertEquals("the counts must survive the deferral", counts, store.state.counts)
    }

    /** R24 addendum A/B: a FRESH module with a thin snapshot asks for the 2 h re-check. */
    @Test
    fun `a fresh thin snapshot defers with a recheck request`() {
        val store = FakeStore()
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.FRESH, evidenceComplete = false),
            sender = sender
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals("evidence-thin", result.detail)
        assertTrue("only a FRESH-thin snapshot gets the 2 h re-check", result.baselineDeferred)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
    }

    /** R24 addendum A: a pending restart waits forever; there is no 48 h send fallback. */
    @Test
    fun `a pending update never sends a baseline, however long it waits`() {
        val store = FakeStore()
        val sender = FakeSender()

        listOf(HOUR, 47L * HOUR, 49L * HOUR, 30L * 24L * HOUR).forEachIndexed { index, waited ->
            val result = pulse(
                store,
                FakeCollector(freshness = BaselineFreshness.STALE, evidenceComplete = false),
                sender = sender,
                appUpdatedAt = BASE,
                now = BASE + waited
            ).run()
            assertEquals("pulse $index must defer", PulseAction.DEFERRED, result.action)
            assertFalse("a pending restart waits for a boot/app-open", result.baselineDeferred)
        }
        assertEquals(0, sender.zipCalls)
        assertEquals(0, sender.summaryCalls)
        assertEquals(0, store.state.baselineSentVersion)
    }

    /** R24 addendum A: no report before activation — a stale module waits, however long it waits. */
    @Test
    fun `a stale module never sends a baseline after any wait`() {
        val store = FakeStore()
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.STALE),
            sender = sender,
            appUpdatedAt = BASE,
            now = BASE + 49L * HOUR
        ).run()

        assertEquals("no baseline before the current build loads", 0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
        assertFalse("a stale module waits for boot/app-open, not a 2 h timer", result.baselineDeferred)
    }

    /** R24 addendum A: a module that never loaded sends nothing at all. */
    @Test
    fun `a never-loaded module never sends a baseline after any wait`() {
        val store = FakeStore()
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.NOT_LOADED),
            sender = sender,
            appUpdatedAt = BASE,
            now = BASE + 49L * HOUR
        ).run()

        assertEquals("no baseline from a module that never ran", 0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
        assertFalse(result.baselineDeferred)
    }

    /** R24 addendum A: unreadable health is not evidence, so it sends nothing. */
    @Test
    fun `an unknown-health module never sends a baseline after any wait`() {
        val store = FakeStore()
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.UNKNOWN),
            sender = sender,
            appUpdatedAt = BASE,
            now = BASE + 49L * HOUR
        ).run()

        assertEquals("no baseline from unreadable health", 0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
        assertFalse(result.baselineDeferred)
    }

    /** R24 addendum A: a never-loaded module sends nothing and keeps the queue for later. */
    @Test
    fun `a never-loaded module keeps the queue and sends nothing`() {
        val queued = PendingProblem("attach|attach|2.1.7|CPH2747")
        val store = FakeStore(
            AutoReportState(consent = ConsentState.YES, pending = listOf(queued))
        )
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.NOT_LOADED, evidenceComplete = false),
            sender = sender,
            appUpdatedAt = BASE,
            now = BASE + HOUR
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertEquals("evidence-thin", result.detail)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, sender.summaryCalls)
        assertEquals("the queued problem must survive", listOf(queued), store.state.pending)
        assertEquals(0, store.state.baselineSentVersion)
    }

    @Test
    fun `an unanswered install sends the baseline by default`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.UNANSWERED))
        val sender = FakeSender()

        val result = pulse(store, sender = sender).run()

        assertEquals(PulseAction.BASELINE_SENT, result.action)
        assertEquals(1, sender.zipCalls)
        assertEquals(117, store.state.baselineSentVersion)
    }

    @Test
    fun `an unanswered install sends no baseline in the opt-in fallback`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.UNANSWERED))
        val collector = FakeCollector()
        val sender = FakeSender()

        val result = pulse(store, collector, sender = sender, onByDefault = false).run()

        assertEquals(PulseAction.SKIPPED_CONSENT, result.action)
        assertEquals(0, collector.calls)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
    }

    @Test
    fun `consent no never sends a baseline`() {
        val store = FakeStore(AutoReportState(consent = ConsentState.NO))
        val collector = FakeCollector()
        val sender = FakeSender()

        val result = pulse(store, collector, sender = sender).run()

        assertEquals(PulseAction.SKIPPED_CONSENT, result.action)
        assertEquals(0, collector.calls)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
    }

    @Test
    fun `the baseline counts toward the daily cap and waits for the next day`() {
        val day = AutoReportLedger.dayOf(BASE)
        val store = FakeStore(
            AutoReportState(consent = ConsentState.YES, day = day, sendsToday = 3)
        )
        val sender = FakeSender()

        val capped = pulse(store, sender = sender).run()
        assertEquals(PulseAction.CAPPED, capped.action)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)

        val nextDay = pulse(
            store,
            sender = sender,
            now = BASE + AutoReportLedger.DAY_MS + HOUR
        ).run()
        assertEquals(PulseAction.BASELINE_SENT, nextDay.action)
        assertEquals(117, store.state.baselineSentVersion)
    }

    @Test
    fun `baseline work is scheduled for an enabled new version after the first pulse`() {
        assertTrue(BaselineSchedule.shouldEnqueue(ConsentState.YES, 0, 117, firstPulseDone = true))
        assertFalse(
            "the same version must not schedule another baseline",
            BaselineSchedule.shouldEnqueue(ConsentState.YES, 117, 117, firstPulseDone = true)
        )
        assertFalse(BaselineSchedule.shouldEnqueue(ConsentState.NO, 0, 117, firstPulseDone = true))
        assertTrue(BaselineSchedule.shouldEnqueue(ConsentState.UNANSWERED, 0, 117, firstPulseDone = true))
        assertFalse(
            "the opt-in fallback does not schedule an unanswered baseline",
            BaselineSchedule.shouldEnqueue(
                ConsentState.UNANSWERED,
                0,
                117,
                firstPulseDone = true,
                onByDefault = false
            )
        )
        assertFalse(
            "the first pulse already carries the baseline",
            BaselineSchedule.shouldEnqueue(ConsentState.YES, 0, 117, firstPulseDone = false)
        )
    }

    @Test
    fun `the baseline version survives a store reopen`() {
        AutoReportStore.open(context).save(
            AutoReportState(consent = ConsentState.YES, baselineSentVersion = 117)
        )
        assertEquals(117, AutoReportStore.open(context).load().baselineSentVersion)
    }

    @Test
    fun `a deferred baseline is not a failed pulse`() {
        assertEquals(PulseAttempt.SUCCESS, pulseOutcome(PulseResult(action = PulseAction.DEFERRED)))
        assertEquals(PulseAttempt.SUCCESS, pulseOutcome(PulseResult(action = PulseAction.BASELINE_SENT)))
    }

    @Test
    fun `a consent revocation during collection sends nothing`() {
        val store = RevokingStore()
        val zipper = FakeZipper()
        val sender = FakeSender()

        val result = pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()

        assertEquals(PulseAction.SKIPPED_CONSENT, result.action)
        assertEquals("the revoked consent must win over the collector", 0, sender.zipCalls)
        assertEquals(0, sender.summaryCalls)
        assertEquals(0, zipper.calls)
        assertEquals(0, store.state.baselineSentVersion)
        assertEquals("a revoked consent must not persist progress", 0, store.saves)
    }

    @Test
    fun `a revoked consent during a failing collection is not persisted`() {
        val store = RevokingAtStore(2)
        val collector = FakeCollector(failure = IllegalStateException("boom"))
        val sender = FakeSender()

        val result = pulse(store, collector, sender = sender).run()

        assertEquals(PulseAction.SKIPPED_CONSENT, result.action)
        assertEquals(0, store.saves)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
    }

    @Test
    fun `a revocation just before the send skips the upload`() {
        val store = RevokingAtStore(3)
        val zipper = FakeZipper()
        val sender = FakeSender()

        val result = pulse(store, FakeCollector(problems = listOf(attach)), zipper, sender).run()

        assertEquals(PulseAction.SKIPPED_CONSENT, result.action)
        assertEquals(1, zipper.calls)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.saves)
        assertEquals(0, store.state.baselineSentVersion)
    }

    @Test
    fun `saving pulse progress never rewrites a revoked consent`() {
        val store = AutoReportStore.open(context)
        AutoReportStore.writeConsent(context, ConsentState.YES)
        val state = store.load()

        AutoReportStore.writeConsent(context, ConsentState.NO)
        store.saveProgress(state.copy(baselineSentVersion = 117))

        assertEquals(ConsentState.NO, store.load().consent)
        assertEquals(117, store.load().baselineSentVersion)
    }

    /** R24 addendum A: an unknown update time no longer starts a 48 h send clock. */
    @Test
    fun `a stale module with an unknown update time keeps waiting`() {
        val store = FakeStore()
        val zipper = FakeZipper()
        val sender = FakeSender()

        val result = pulse(
            store,
            FakeCollector(freshness = BaselineFreshness.STALE, evidenceComplete = false),
            zipper,
            sender,
            appUpdatedAt = 0L,
            now = BASE + HOUR
        ).run()

        assertEquals(PulseAction.DEFERRED, result.action)
        assertFalse("a stale module waits for boot/app-open", result.baselineDeferred)
        assertEquals("no send clock is recorded", 0L, store.state.baselineDeferSince)
        assertEquals(0, store.state.baselineDeferVersion)
        assertEquals(0, store.state.baselineSentVersion)
        assertEquals(0, zipper.calls)
        assertEquals(0, sender.zipCalls)
    }

    /** R24 addendum A: a future update time does not bound anything; stale evidence never ships. */
    @Test
    fun `a future update time never forces stale evidence`() {
        val store = FakeStore()
        val sender = FakeSender()
        val updatedAt = BASE + 10L * AutoReportLedger.DAY_MS

        listOf(HOUR, 49L * HOUR).forEach { waited ->
            val result = pulse(
                store,
                FakeCollector(freshness = BaselineFreshness.STALE, evidenceComplete = false),
                sender = sender,
                appUpdatedAt = updatedAt,
                now = BASE + waited
            ).run()
            assertEquals(PulseAction.DEFERRED, result.action)
            assertFalse(result.baselineDeferred)
        }
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
    }

    /** R24 addendum A: unreadable health is not evidence, so it waits instead of sending. */
    @Test
    fun `an unreadable health never sends a baseline`() {
        val store = FakeStore()
        val sender = FakeSender()
        val zipper = FakeZipper()

        listOf(HOUR, 49L * HOUR).forEach { waited ->
            val result = pulse(
                store,
                FakeCollector(freshness = BaselineFreshness.UNKNOWN, evidenceComplete = false),
                zipper,
                sender,
                appUpdatedAt = BASE,
                now = BASE + waited
            ).run()
            assertEquals(PulseAction.DEFERRED, result.action)
            assertFalse(result.baselineDeferred)
        }
        assertEquals(0, zipper.calls)
        assertEquals(0, sender.zipCalls)
        assertEquals(0, store.state.baselineSentVersion)
    }

    @Test
    fun `the baseline deferral marker survives a store reopen`() {
        AutoReportStore.open(context).save(
            AutoReportState(
                consent = ConsentState.YES,
                baselineDeferSince = 123L,
                baselineDeferVersion = 117
            )
        )
        val loaded = AutoReportStore.open(context).load()
        assertEquals(123L, loaded.baselineDeferSince)
        assertEquals(117, loaded.baselineDeferVersion)
    }

    /** R24 addendum A: only FRESH evidence may send; no elapsed time or consent shortcut exists. */
    @Test
    fun `the gate sends only fresh evidence`() {
        val target = BaselineTarget(117, BASE)
        assertEquals(
            BaselineDisposition.SEND,
            BaselineGate.decide(ConsentState.YES, 0, target, BaselineFreshness.FRESH)
        )
        listOf(
            BaselineFreshness.STALE,
            BaselineFreshness.NOT_LOADED,
            BaselineFreshness.UNKNOWN
        ).forEach { freshness ->
            assertEquals(
                freshness.name,
                BaselineDisposition.DEFER,
                BaselineGate.decide(ConsentState.YES, 0, target, freshness)
            )
        }
        assertEquals(
            BaselineDisposition.NONE,
            BaselineGate.decide(ConsentState.NO, 0, target, BaselineFreshness.FRESH)
        )
        assertEquals(
            BaselineDisposition.NONE,
            BaselineGate.decide(ConsentState.YES, 117, target, BaselineFreshness.FRESH)
        )
        assertEquals(
            BaselineDisposition.NONE,
            BaselineGate.decide(ConsentState.YES, 0, null, BaselineFreshness.FRESH)
        )
        assertEquals(
            BaselineDisposition.NONE,
            BaselineGate.decide(
                ConsentState.UNANSWERED, 0, target, BaselineFreshness.FRESH, onByDefault = false
            )
        )
    }

    /** R24 addendum C: a baseline and a problem in one ZIP stamp both, so neither is sent again. */
    @Test
    fun `a baseline and a problem in one zip are not sent again by the same build`() {
        val store = FakeStore()
        val sender = FakeSender()

        val first = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals(PulseAction.ZIP_SENT, first.action)
        assertEquals(117, store.state.baselineSentVersion)
        assertTrue(store.state.sent.any { it.startsWith("attach|attach|") })

        val second = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals("the repeat is only counted, never zipped again", 1, sender.zipCalls)
        assertEquals(117, store.state.baselineSentVersion)
        assertTrue(store.state.pending.isEmpty())
        assertEquals(1, second.sends)
        assertEquals(PulseAction.SUMMARY_SENT, second.action)
    }

    /**
     * R24 addendum C: a delivery-unknown upload is a delivered report, so the baseline and the
     * fingerprints are stamped and the next pulse does not re-send them.
     */
    @Test
    fun `a delivery-unknown upload is stamped and not resent`() {
        assertTrue(
            "delivery-unknown must map to sent for the automatic path",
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

        val first = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals(PulseAction.ZIP_SENT, first.action)
        assertEquals(117, store.state.baselineSentVersion)
        assertTrue(store.state.sent.any { it.startsWith("attach|attach|") })

        val second = pulse(store, FakeCollector(problems = listOf(attach)), sender = sender).run()
        assertEquals("a delivery-unknown report is never re-sent", 1, sender.zipCalls)
        assertEquals(117, store.state.baselineSentVersion)
        assertTrue(store.state.pending.isEmpty())
        assertEquals(PulseAction.SUMMARY_SENT, second.action)
    }

    private companion object {
        const val HOUR = 60L * 60L * 1000L
        val BASE = 10L * AutoReportLedger.DAY_MS
        val NEXT_BASE = 20L * AutoReportLedger.DAY_MS
    }
}
