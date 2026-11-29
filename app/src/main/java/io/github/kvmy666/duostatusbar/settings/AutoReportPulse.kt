package io.github.kvmy666.duostatusbar.settings

import java.io.File

/** What a pulse found and what it did. The log line is the measured cost of one pulse. */
internal enum class PulseAction {
    SKIPPED_CONSENT,
    NOTHING,
    ZIP_SENT,
    BASELINE_SENT,
    SUMMARY_SENT,
    CAPPED,
    FAILED,
    DEFERRED
}

internal data class PulseResult(
    val action: PulseAction,
    val problems: Int = 0,
    val sends: Int = 0,
    val zipBytes: Long = 0L,
    val elapsedMs: Long = 0L,
    val pending: Int = 0,
    /** How many capture sections the pulse read; measured by the cost test. */
    val sections: Int = 0,
    val detail: String = "",
    /** True when a stale module deferred its baseline and the worker must schedule a re-check. */
    val baselineDeferred: Boolean = false
) {
    /** The one line the worker logs, so a device run can report the real pulse cost. */
    fun logLine(): String = "auto report pulse: ms=$elapsedMs bytes=$zipBytes problems=$problems sends=$sends"
}

/** Version/device identity used for fingerprints and the report caption. No serial, IMEI or account. */
internal data class AutoReportIdentity(
    val version: String,
    val manufacturer: String,
    val model: String,
    val rom: String
)

/** The evidence one collection produced. [problems] already went through [ProblemDetector]. */
internal data class AutoReportCollected(
    val report: String,
    val logs: String,
    val status: String,
    val dump: String,
    val sections: Int,
    val problems: List<DetectedProblem>,
    /** When the dump was written, so the ZIP labels a stale one with its time. */
    val dumpAt: Long = 0L,
    /** False when the snapshot is a dead run's leftovers; the ZIP must not embed them. */
    val evidenceLive: Boolean = true,
    /** How current the module evidence is; a baseline decides whether to wait for a restart. */
    val baselineFreshness: BaselineFreshness = BaselineFreshness.FRESH
) {
    /** The status the ZIP may ship: none when the snapshot is a dead run's leftovers. */
    val evidenceStatus: String get() = if (evidenceLive) status else ""

    /** The dump the ZIP may ship: none when the snapshot is a dead run's leftovers. */
    val evidenceDump: String get() = if (evidenceLive) dump else ""

    /** The dump time the ZIP may print: 0 when the snapshot is a dead run's leftovers. */
    val evidenceDumpAt: Long get() = if (evidenceLive) dumpAt else 0L
}

internal data class ZipArtifact(val file: File?, val bytes: Long)

internal sealed interface SendOutcome {
    object Sent : SendOutcome
    data class Failed(val errorClass: String) : SendOutcome
}

internal interface AutoReportSender {
    fun sendZip(artifact: ZipArtifact, caption: String): SendOutcome
    fun sendSummary(text: String, caption: String): SendOutcome
}

/**
 * Builds the caption/summary with only version, device model, ROM id, fingerprints and counts. A
 * fingerprint is `type|location|version|model`; no serial, IMEI, SSID, carrier, phone or account can
 * appear here.
 */
internal object AutoReportCaption {

    private const val MAX_ITEMS = 10

    fun zipCaption(
        identity: AutoReportIdentity,
        newFingerprints: List<String>,
        counts: Map<String, Int>,
        overflow: Int,
        baselineReason: String? = null
    ): String = buildString {
        val kind = when {
            newFingerprints.isNotEmpty() -> "PROBLEM"
            baselineReason != null -> "BASELINE"
            else -> null
        }
        if (kind != null) appendLine(kind)
        append(identityText(identity))
        if (baselineReason != null) append("\n").append(baselineReason)
        if (newFingerprints.isNotEmpty()) {
            append("\nnew: ").append(bounded(newFingerprints))
        }
        if (counts.isNotEmpty()) {
            append("\nknown: ").append(bounded(counts.entries.map { "${it.key}=${it.value}" }))
        }
        if (overflow > 0) append("\nqueue_overflow=").append(overflow)
    }

    fun summary(identity: AutoReportIdentity, counts: Map<String, Int>, overflow: Int): String = buildString {
        appendLine("Duo Status Bar automatic problem summary")
        appendLine(identityText(identity))
        if (counts.isNotEmpty()) {
            appendLine("known counts:")
            counts.entries.take(MAX_ITEMS).forEach { appendLine("  ${it.key}=${it.value}") }
            if (counts.size > MAX_ITEMS) appendLine("  (+${counts.size - MAX_ITEMS} more)")
        }
        if (overflow > 0) appendLine("queue_overflow=$overflow")
    }.trimEnd()

    private fun identityText(identity: AutoReportIdentity): String = buildString {
        append("Duo Status Bar ").append(identity.version)
        append(" · ").append(identity.manufacturer).append(' ').append(identity.model)
        append(" · ROM ").append(identity.rom)
    }

    private fun bounded(items: List<String>): String = buildString {
        append(items.take(MAX_ITEMS).joinToString(", "))
        if (items.size > MAX_ITEMS) append(" (+${items.size - MAX_ITEMS} more)")
    }
}

/**
 * The block appended to a ZIP report body naming the pending fingerprints that caused this send.
 * Only new/unsent entries are listed: an already-sent count is not a trigger for this report. A
 * [baselineReason] names the build a baseline describes, independent of any pending fingerprint.
 */
internal fun whySentSection(
    pending: List<PendingProblem>,
    baselineReason: String? = null
): String = buildString {
    appendLine("=== why sent ===")
    if (baselineReason != null) appendLine(baselineReason)
    if (pending.isNotEmpty()) {
        appendLine("fingerprints that triggered this report:")
        pending.forEach {
            appendLine(
                "- ${it.fingerprint} (count=${it.count}): " +
                    ProblemDetector.humanReason(it.fingerprint)
            )
        }
    }
}.trimEnd()

/**
 * One automatic-report pulse: consent gate, detection ledger, one ZIP for new problems, one compact
 * summary for counter-only pulses, the daily cap and reporter-failure retry.
 *
 * A consented install now sends one baseline per app version — one full diagnostic ZIP even when no
 * problem is detected — plus one ZIP per new problem. A stale module defers the baseline until its
 * evidence describes the running build (or 48 h have passed and the pending restart is the evidence).
 * Nothing else is sent.
 *
 * Nothing is collected when consent is off, and nothing is sent when there is no problem and no
 * baseline is owed. Every failure of the reporter itself is persisted as a `reporter` fingerprint, so
 * it is retried on the next pulse instead of reading as "no problems".
 */
internal class AutoReportPulse(
    private val store: AutoReportStateStore,
    private val clock: () -> Long,
    private val elapsedClock: () -> Long,
    private val identity: AutoReportIdentity,
    private val collector: () -> AutoReportCollected,
    private val zipper: (AutoReportCollected) -> ZipArtifact,
    private val sender: AutoReportSender,
    private val maxPerDay: Int = AutoReportLedger.MAX_SENDS_PER_DAY,
    private val baseline: BaselineTarget? = null,
    private val onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
) {

    fun run(): PulseResult {
        val start = elapsedClock()
        val initial = store.load()
        if (!ConsentGate.enabled(initial.consent, onByDefault)) {
            return finish(initial, PulseAction.SKIPPED_CONSENT, start)
        }
        val now = clock()
        var state = AutoReportLedger.rollDay(initial, AutoReportLedger.dayOf(now))

        val collected = try {
            collector()
        } catch (t: Throwable) {
            if (!ConsentGate.enabled(store.load().consent, onByDefault)) {
                return finish(initial, PulseAction.SKIPPED_CONSENT, start, detail = "consent-revoked", persist = false)
            }
            state = queueFailure(state, "collect", t.javaClass.simpleName)
            store.saveProgress(state)
            return finish(state, PulseAction.FAILED, start, detail = "collect:${t.javaClass.simpleName}")
        }

        val problems = collected.problems
        problems.forEach {
            state = AutoReportLedger.sight(state, it, identity.version, identity.model)
        }

        // Consent is a separate key the pulse never writes; re-read it before deciding or sending so a
        // revocation during collection wins over the copy loaded at the start.
        if (!ConsentGate.enabled(store.load().consent, onByDefault)) {
            return finish(
                initial,
                PulseAction.SKIPPED_CONSENT,
                start,
                problems = problems.size,
                sections = collected.sections,
                detail = "consent-revoked",
                persist = false
            )
        }

        val disposition = BaselineGate.decide(
            state.consent,
            state.baselineSentVersion,
            baseline,
            collected.baselineFreshness,
            now,
            state.baselineDeferSince,
            state.baselineDeferVersion,
            onByDefault
        )
        // Bound every deferral: remember when this build first waited, so an unknown or future
        // lastUpdateTime still ends after 48 h instead of deferring forever.
        if (disposition == BaselineDisposition.DEFER && baseline != null &&
            (state.baselineDeferVersion != baseline.versionCode || state.baselineDeferSince <= 0L)
        ) {
            state = state.copy(
                baselineDeferSince = now,
                baselineDeferVersion = baseline.versionCode
            )
        }
        val baselineDeferred = disposition == BaselineDisposition.DEFER
        val sendBaseline = disposition == BaselineDisposition.SEND
        val baselineNote = if (sendBaseline) {
            baselineReason(collected.baselineFreshness, now, state.baselineDeferSince)
        } else {
            null
        }

        // A stale module with nothing queued and no counts waits: the evidence is not current yet.
        // A deferred baseline must not suppress the existing counts-only summary (2.1.6 behaviour);
        // the baseline ZIP sent once the module is current carries the full evidence, so the counts
        // still flow to the summary branch below while baselineDeferred keeps the 2 h re-check and
        // leaves the baseline unstamped.
        if (baselineDeferred && state.pending.isEmpty() && state.counts.isEmpty()) {
            store.saveProgress(state)
            return finish(
                state,
                PulseAction.DEFERRED,
                start,
                problems = collected.problems.size,
                sections = collected.sections,
                detail = "baseline-stale",
                baselineDeferred = true
            )
        }

        var sends = 0
        var zipBytes = 0L
        var action = PulseAction.NOTHING
        var detail = ""

        if (state.pending.isNotEmpty() || sendBaseline) {
            if (!AutoReportLedger.canSend(state, maxPerDay)) {
                action = PulseAction.CAPPED
                detail = "cap=$maxPerDay"
            } else {
                var zipError: String? = null
                val artifact = try {
                    val enriched = collected.copy(
                        report = collected.report.trimEnd() + "\n\n" +
                            whySentSection(state.pending, baselineNote)
                    )
                    zipper(enriched)
                } catch (t: Throwable) {
                    zipError = t.javaClass.simpleName
                    null
                }
                if (artifact == null) {
                    state = queueFailure(state, "zip", zipError ?: "unavailable")
                    action = PulseAction.FAILED
                    detail = "zip:${zipError ?: "unavailable"}"
                } else {
                    val fingerprints = state.pending.map { it.fingerprint }
                    val caption = AutoReportCaption.zipCaption(
                        identity,
                        fingerprints,
                        state.counts,
                        state.overflow,
                        baselineNote
                    )
                    if (!ConsentGate.enabled(store.load().consent, onByDefault)) {
                        artifact.file?.delete()
                        return finish(
                            state,
                            PulseAction.SKIPPED_CONSENT,
                            start,
                            problems = problems.size,
                            sections = collected.sections,
                            detail = "consent-revoked",
                            persist = false
                        )
                    }
                    val outcome = try {
                        sender.sendZip(artifact, caption)
                    } catch (t: Throwable) {
                        SendOutcome.Failed(t.javaClass.simpleName)
                    } finally {
                        artifact.file?.delete()
                    }
                    when (outcome) {
                        SendOutcome.Sent -> {
                            // Only a delivered upload uses the daily cap; a failed one can retry.
                            state = AutoReportLedger.delivered(state, fingerprints)
                            if (sendBaseline && baseline != null) {
                                state = AutoReportLedger.baselineDelivered(state, baseline.versionCode)
                            }
                            state = AutoReportLedger.noteAttempt(state)
                            sends = 1
                            zipBytes = artifact.bytes
                            action = if (sendBaseline && fingerprints.isEmpty()) {
                                PulseAction.BASELINE_SENT
                            } else {
                                PulseAction.ZIP_SENT
                            }
                        }
                        is SendOutcome.Failed -> {
                            state = queueFailure(state, "upload", outcome.errorClass)
                            action = PulseAction.FAILED
                            detail = "upload:${outcome.errorClass}"
                        }
                    }
                }
            }
        } else if (state.counts.isNotEmpty()) {
            if (!AutoReportLedger.canSend(state, maxPerDay)) {
                action = PulseAction.CAPPED
                detail = "cap=$maxPerDay"
            } else {
                val caption = AutoReportCaption.zipCaption(
                    identity,
                    emptyList(),
                    state.counts,
                    state.overflow
                )
                val text = AutoReportCaption.summary(identity, state.counts, state.overflow)
                if (!ConsentGate.enabled(store.load().consent, onByDefault)) {
                    return finish(
                        state,
                        PulseAction.SKIPPED_CONSENT,
                        start,
                        problems = problems.size,
                        sections = collected.sections,
                        detail = "consent-revoked",
                        persist = false
                    )
                }
                val outcome = try {
                    sender.sendSummary(text, caption)
                } catch (t: Throwable) {
                    SendOutcome.Failed(t.javaClass.simpleName)
                }
                when (outcome) {
                    SendOutcome.Sent -> {
                        // Only a delivered summary uses the daily cap; a failed one can retry.
                        state = AutoReportLedger.noteAttempt(
                            AutoReportLedger.summaryDelivered(state)
                        )
                        sends = 1
                        action = PulseAction.SUMMARY_SENT
                    }
                    is SendOutcome.Failed -> {
                        state = queueFailure(state, "upload", outcome.errorClass)
                        action = PulseAction.FAILED
                        detail = "upload:${outcome.errorClass}"
                    }
                }
            }
        }

        store.saveProgress(state)
        return finish(state, action, start, problems = problems.size, sends = sends,
            zipBytes = zipBytes, sections = collected.sections, detail = detail,
            baselineDeferred = baselineDeferred)
    }

    private fun queueFailure(state: AutoReportState, stage: String, errorClass: String): AutoReportState =
        AutoReportLedger.queueReporterFailure(
            state,
            stage,
            errorClass,
            identity.version,
            identity.model
        )

    private fun baselineReason(freshness: BaselineFreshness, now: Long, deferSince: Long): String {
        val target = baseline ?: return ""
        val reason = "baseline for ${identity.version} (${target.versionCode})"
        val staleExpired = target.appUpdatedAt > 0L && now >= target.appUpdatedAt &&
            now - target.appUpdatedAt >= BaselineGate.MAX_STALE_MS
        val deferExpired = deferSince > 0L && now >= deferSince &&
            now - deferSince >= BaselineGate.MAX_STALE_MS
        return when {
            freshness == BaselineFreshness.STALE && (staleExpired || deferExpired) ->
                "$reason; update still pending after 48 h"
            freshness == BaselineFreshness.UNKNOWN && (staleExpired || deferExpired) ->
                "$reason; module state still unreadable after 48 h"
            else -> reason
        }
    }

    private fun finish(
        state: AutoReportState,
        action: PulseAction,
        start: Long,
        problems: Int = 0,
        sends: Int = 0,
        zipBytes: Long = 0L,
        sections: Int = 0,
        detail: String = "",
        baselineDeferred: Boolean = false,
        persist: Boolean = true
    ): PulseResult {
        // Every pulse stamps its result and time, including a skipped/failed one, so the next report can
        // say what the automatic path last did. Only a failure/deferral updates the failure detail; a
        // later success keeps the previous failure visible instead of erasing it.
        val recorded = state.copy(
            lastPulseAt = clock(),
            lastPulseResult = action.name.lowercase(),
            lastFailure = when (action) {
                PulseAction.FAILED, PulseAction.DEFERRED -> detail.ifBlank { state.lastFailure }
                else -> state.lastFailure
            }
        )
        // A pulse that races a consent revocation writes nothing: the user's "no" must not be
        // followed by a progress write. Every other pulse records its result/time.
        if (persist) store.saveProgress(recorded)
        return PulseResult(
            action = action,
            problems = problems,
            sends = sends,
            zipBytes = zipBytes,
            elapsedMs = (elapsedClock() - start).coerceAtLeast(0L),
            pending = recorded.pending.size,
            sections = sections,
            detail = detail,
            baselineDeferred = baselineDeferred
        )
    }
}
