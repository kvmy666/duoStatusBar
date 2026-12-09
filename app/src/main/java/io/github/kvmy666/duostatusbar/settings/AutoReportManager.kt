package io.github.kvmy666.duostatusbar.settings

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.RootLogs
import io.github.kvmy666.duostatusbar.hook.rom.RomMarkerSource
import io.github.kvmy666.duostatusbar.hook.rom.RomProfiles
import io.github.kvmy666.duostatusbar.ui.buildFullReport
import io.github.kvmy666.duostatusbar.ui.dumpVersion
import io.github.kvmy666.duostatusbar.ui.moduleLogFromDump
import io.github.kvmy666.duostatusbar.ui.reportEvidence
import io.github.kvmy666.duostatusbar.ui.reportRom
import io.github.kvmy666.duostatusbar.ui.writeReportZip
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

/**
 * Owns the schedule and the real collector/zipper/sender for automatic reports.
 *
 * The schedule follows consent: one immediate/first pulse, one baseline per version, and the 24 h
 * periodic pulse, or nothing at all. Turning consent off cancels every unique work name immediately.
 * The baseline re-check triggers are boot, app open, package replace and the periodic pulse; there is
 * no private re-check chain. The collector reads only what the module already wrote; it never adds
 * work to the module's hot path.
 */
internal object AutoReportManager {

    const val FIRST_PULSE = "duo-auto-report-first"
    const val PERIODIC_PULSE = "duo-auto-report-24h"
    const val BASELINE_PULSE = "duo-auto-report-baseline"
    const val PERIOD_HOURS = 24L

    /** Schedules or cancels work to match the stored consent. Idempotent; never throws. */
    fun apply(context: Context, cause: String = "app-open") {
        val app = context.applicationContext
        try {
            val workManager = WorkManager.getInstance(app)
            val state = AutoReportStore.open(app).load()
            if (!ConsentGate.enabled(state.consent, ReportDefaults.ON_BY_DEFAULT)) {
                cancel(workManager)
                return
            }
            val constraints = constraints()
            val firstToken = ReportTrigger.first(cause)
            val firstDone = AutoReportStore.firstPulseDone(app)
            if (!firstDone) {
                // KEEP: an app start must not replace a first pulse that is still waiting/running.
                workManager.enqueueUniqueWork(
                    FIRST_PULSE,
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<AutoReportWorker>()
                        .setConstraints(constraints)
                        .setInputData(workDataOf(ReportTrigger.KEY to firstToken))
                        .build()
                )
            }
            if (BaselineSchedule.shouldEnqueue(
                    state.consent,
                    state.baselineSentVersion,
                    BuildConfig.VERSION_CODE,
                    firstDone,
                    ReportDefaults.ON_BY_DEFAULT
                )
            ) {
                // KEEP: one baseline per version; an app start must not replace a waiting one.
                workManager.enqueueUniqueWork(
                    BASELINE_PULSE,
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<AutoReportWorker>()
                        .setConstraints(constraints)
                        .setInputData(workDataOf(ReportTrigger.KEY to ReportTrigger.BASELINE))
                        .build()
                )
            }
            // KEEP: app starts must not reset the 24 h cadence. The first run is one full period later,
            // so consent produces exactly one immediate pulse and then the periodic one.
            workManager.enqueueUniquePeriodicWork(
                PERIODIC_PULSE,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<AutoReportWorker>(PERIOD_HOURS, TimeUnit.HOURS)
                    .setInitialDelay(PERIOD_HOURS, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .setInputData(workDataOf(ReportTrigger.KEY to ReportTrigger.PERIODIC))
                    .build()
            )
        } catch (t: Throwable) {
            L.w("auto report schedule: ${t.javaClass.simpleName}: ${t.message}")
            recordScheduleFailure(app, t)
        }
    }

    /** Stores the dialog/toggle answer and immediately starts or cancels the schedule. */
    fun answerConsent(context: Context, allow: Boolean) {
        val app = context.applicationContext
        AutoReportStore.writeConsent(app, if (allow) ConsentState.YES else ConsentState.NO)
        if (!allow) {
            // A user who just turned it off must never see the no-re-ask for this build.
            AutoReportStore.markReasked(app, BuildConfig.VERSION_CODE)
            try {
                cancel(WorkManager.getInstance(app))
            } catch (t: Throwable) {
                L.w("auto report cancel: ${t.javaClass.simpleName}: ${t.message}")
                recordScheduleFailure(app, t)
            }
            return
        }
        // A toggle-on asks for a fresh immediate pulse even if one already ran.
        AutoReportStore.markFirstPulsePending(app)
        try {
            WorkManager.getInstance(app).enqueueUniqueWork(
                FIRST_PULSE,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<AutoReportWorker>()
                    .setConstraints(constraints())
                    .setInputData(workDataOf(ReportTrigger.KEY to ReportTrigger.first("consent-toggle")))
                    .build()
            )
        } catch (t: Throwable) {
            L.w("auto report first pulse: ${t.javaClass.simpleName}: ${t.message}")
            recordScheduleFailure(app, t)
        }
        apply(app)
    }

    /** WorkManager can run the periodic and baseline workers together; one pulse at a time means the
     *  second loads the first's stamp, so one version can never send two baselines. */
    private val pulseLock = java.util.concurrent.locks.ReentrantLock()

    /** Schedule failures can arrive on the main thread; never let them wait for a mid-upload pulse. */
    private val failureWriter = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "duo-report-failure").apply { isDaemon = true }
    }

    /** Runs one pulse synchronously; the worker calls this on its IO dispatcher. */
    fun runPulse(
        context: Context,
        trigger: String = ReportTrigger.LEGACY
    ): PulseResult = pulseLock.withLock {
        val app = context.applicationContext
        val identity = identity(app)
        val now = System.currentTimeMillis()
        // R27/D11: only a baseline that is actually owed waits for the module to settle; a problem
        // ZIP is not delayed. The same target/state feed the pulse, so the two reads cannot disagree.
        val target: BaselineTarget? = baselineTarget(app)
        val state = AutoReportStore.open(app).load()
        val baselineOwed = target != null &&
            ConsentGate.enabled(state.consent, ReportDefaults.ON_BY_DEFAULT) &&
            state.baselineSentVersion != target.versionCode
        // R42/HOTFIX: the first pulse is the other pre-attach window. Even when its baseline was already
        // sent, it must not ship a `surface: … verdict=pending reason=not_attached` snapshot before the
        // post-settings attach timer fires. An already-attached snapshot settles on the first decision.
        val firstPulse = trigger.startsWith("first:")
        AutoReportPulse(
            store = AutoReportStore.open(app),
            clock = { now },
            elapsedClock = { System.nanoTime() / 1_000_000L },
            identity = identity,
            collector = {
                collect(
                    app,
                    waitForSettle = baselineOwed || firstPulse,
                    // ITEM 5: only the automatic baseline adds the first-user-present + current-pid
                    // gate. The first pulse keeps its existing 12 s settle, and a manual report is
                    // immediate.
                    baselineWait = baselineOwed,
                    trigger = trigger,
                    baselineVersion = target?.versionCode ?: BuildConfig.VERSION_CODE
                )
            },
            zipper = { zip(app, it) },
            sender = RelaySender(),
            baseline = target
        ).run()
    }

    /**
     * One guarded collector read: a thrown read is recorded as `label:<class>` so it can reach the
     * detector/build as a `collector|capture` problem instead of becoming a silent null.
     */
    internal fun <T> collectorRead(
        label: String,
        failures: MutableList<String>,
        read: () -> T
    ): T? = try {
        read()
    } catch (t: Throwable) {
        failures += "$label:${t.javaClass.simpleName}"
        null
    }

    /**
     * A failed schedule is not silent: it is queued like any other reporter failure, so the next pulse
     * retries it. Recording is itself guarded — reporting must never be the reason a schedule dies.
     */
    internal fun recordScheduleFailure(context: Context, error: Throwable) {
        val app = context.applicationContext
        if (pulseLock.tryLock()) {
            try {
                recordFailureLocked(app, "schedule", error)
            } catch (t: Throwable) {
                L.w("auto report schedule failure not recorded: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                pulseLock.unlock()
            }
        } else {
            // A pulse is uploading; a boot/package broadcast must not block on it.
            runCatching {
                failureWriter.execute {
                    runCatching { recordReporterFailure(app, "schedule", error) }
                        .onFailure {
                            L.w("auto report schedule failure not recorded: ${it.javaClass.simpleName}: ${it.message}")
                        }
                }
            }.onFailure {
                L.w("auto report schedule failure queue: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    private fun recordFailureLocked(app: Context, stage: String, error: Throwable) {
        val identity = identity(app)
        val store = AutoReportStore.open(app)
        store.saveProgress(
            AutoReportLedger.queueReporterFailure(
                store.load(),
                stage,
                error.javaClass.simpleName,
                identity.version,
                identity.model
            )
        )
    }

    /** Persists a failure of the reporter itself so the next pulse retries it. */
    fun recordReporterFailure(context: Context, stage: String, error: Throwable): Unit =
        pulseLock.withLock { recordFailureLocked(context.applicationContext, stage, error) }

    private fun constraints(): Constraints = Constraints.Builder()
        .setRequiresBatteryNotLow(true)
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    private fun cancel(workManager: WorkManager) {
        workManager.cancelUniqueWork(FIRST_PULSE)
        workManager.cancelUniqueWork(PERIODIC_PULSE)
        workManager.cancelUniqueWork(BASELINE_PULSE)
    }

    private fun baselineTarget(context: Context): BaselineTarget {
        val updatedAt = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (_: Throwable) {
            0L
        }
        return BaselineTarget(BuildConfig.VERSION_CODE, updatedAt)
    }

    private fun identity(context: Context): AutoReportIdentity {
        val rom = runCatching {
            reportRom(
                Build.MANUFACTURER.orEmpty(),
                Build.BRAND.orEmpty(),
                Build.PRODUCT.orEmpty(),
                Build.DISPLAY.orEmpty(),
                RomProfiles.load(context),
                Build.VERSION.SDK_INT,
                RomMarkerSource.read(context)
            ).id
        }.getOrDefault("unknown")
        return AutoReportIdentity(
            version = BuildConfig.VERSION_NAME,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            rom = rom
        )
    }

    /**
     * The module log the detector should read: the section the module embedded in the stored dump,
     * else [fallback] (the app's own ring). The app process cannot see the module's buffer, so reading
     * only the ring made every automatic report's module log empty.
     */
    internal fun detectorModuleLog(dump: String, fallback: String = ""): String =
        moduleLogFromDump(dump) ?: fallback

    /**
     * The one collector for manual and automatic reports: the same shared capture, the same diagnostics
     * builder. The automatic path adds no module work and no continuous collection.
     */
    private fun collect(
        context: Context,
        waitForSettle: Boolean = false,
        baselineWait: Boolean = false,
        trigger: String = ReportTrigger.LEGACY,
        baselineVersion: Int = BuildConfig.VERSION_CODE
    ): AutoReportCollected {
        // R24 addendum A: no report before activation. Health is read before every other input because
        // it decides whether the module has really run this build. A never-loaded, restart-pending,
        // unreadable or not-reporting module returns a thin result the pulse defers without building a
        // ZIP and without asking a process that cannot answer.
        val failures = ArrayList<String>()
        val healthBefore = collectorRead("health", failures) { ModuleHealthCheck.of(context) }
        if (!AutoReportEligibility.shouldRefresh(healthBefore)) {
            val freshness = AutoReportEligibility.freshnessFor(healthBefore, null, BuildConfig.VERSION_NAME)
            return thinCollected(freshness, failures)
        }
        // R24 finding 1: a loaded module is refreshed FIRST. A stored dump that still names the previous
        // build must not be classified STALE and returned thin before the refresh can replace it.
        var snapshot = collectorRead("snapshot", failures) {
            SnapshotRefresh.refresh(context)
        } ?: SnapshotRefresh.stored(context)
        // Re-read health after the refresh, so the classification and every downstream fact use the
        // state that actually answered the request (manual reports already read health after refresh).
        var health = collectorRead("health", failures) { ModuleHealthCheck.of(context) } ?: healthBefore
        var status = snapshot.status
        var dump = snapshot.dump
        var dumpBuild = dumpVersion(snapshot.dump)?.trim()?.takeIf { it.isNotEmpty() }
        var baselineFreshness = AutoReportEligibility.freshnessFor(
            health,
            dumpBuild,
            BuildConfig.VERSION_NAME
        )
        var updatePending = health?.state == ModuleState.NEEDS_RESTART
        var evidenceLive = SnapshotRefresh.evidenceUsable(snapshot, health?.state)
        // R24 addendum B: the report must carry this build's status and full dump. A FRESH module with
        // a missing/blank/previous-build dump is thin, so the pulse defers it and asks again next pulse.
        var evidenceComplete = AutoReportEligibility.evidenceComplete(
            evidenceLive = evidenceLive,
            status = status,
            dump = dump,
            dumpBuild = dumpBuild,
            currentVersion = BuildConfig.VERSION_NAME,
            updatePending = updatePending
        )
        if (!evidenceComplete) {
            return thinCollected(
                baselineFreshness,
                failures,
                status,
                dump,
                evidenceLive,
                thinCause(evidenceLive, status, dump)
            )
        }
        // R27/D11: a baseline that is owed waits for attach + first draw + (iOS) a surface sample, then
        // sends anyway with the reason. Bounded by MAX_WAIT_MS and a 1.2 s refresh timeout per step.
        var settleReason = ""
        var settlePending: List<String> = emptyList()
        if (waitForSettle) {
            val startedAt = System.nanoTime() / 1_000_000L
            // ITEM 5: the automatic baseline is bounded at two minutes; the first pulse keeps the
            // existing 12 s settle rule.
            val maxWaitMs =
                if (baselineWait) BaselineWait.MAX_WAIT_MS else AutoReportSettle.MAX_WAIT_MS
            while (true) {
                val waited = (System.nanoTime() / 1_000_000L - startedAt).coerceAtLeast(0L)
                // The status history is written by the module as it goes; its newest attach line can be
                // fresher than the snapshot read above (u1210: attach landed 1.3 s after the dump). Feeding
                // it in keeps a stale pre-attach dump from being read as the current state.
                val history = runCatching { DuoPrefs.statusHistory(context) }
                    .getOrDefault(emptyList())
                val settleFacts = AutoReportSettle.facts(status, dump, history)
                // ITEM 5: for the baseline, the module settle must not hit its own 12 s deadline --
                // BaselineWait owns the two-minute bound -- so `waitedMs` stays 0 and asks only "is it
                // settled right now". The first pulse keeps the original waitedMs-driven timeout.
                val moduleDecision = if (baselineWait) {
                    AutoReportSettle.decide(settleFacts)
                } else {
                    AutoReportSettle.decide(settleFacts.copy(waitedMs = waited))
                }
                val decision = if (baselineWait) {
                    val locked = keyguardLocked(context)
                    val wait = BaselineWait.decide(
                        // Unlocked => user present; `null` is unreadable and must not block.
                        userPresent = locked?.let { !it },
                        statusPid = AutoReportSettle.statusPid(status),
                        dumpPid = AutoReportSettle.dumpPid(dump),
                        settleReady = moduleDecision.ready,
                        settleReason = moduleDecision.reason,
                        waitedMs = waited
                    )
                    SettleDecision(wait.ready, wait.reason, moduleDecision.pendingSurfaces)
                } else {
                    moduleDecision
                }
                settleReason = decision.reason.token
                settlePending = decision.pendingSurfaces
                if (decision.ready || waited >= maxWaitMs) break
                // Keep the whole wait inside the two-minute bound: the refresh and the pacing sleep
                // must never spend more than the budget that is left, so the final step cannot
                // overshoot by one refresh + one sleep (~2.2 s).
                val remaining = (maxWaitMs - waited).coerceAtLeast(0L)
                snapshot = collectorRead("snapshot", failures) {
                    SnapshotRefresh.refresh(context, timeoutMs = minOf(1_200L, remaining))
                } ?: snapshot
                health = collectorRead("health", failures) { ModuleHealthCheck.of(context) } ?: health
                status = snapshot.status
                dump = snapshot.dump
                dumpBuild = dumpVersion(snapshot.dump)?.trim()?.takeIf { it.isNotEmpty() }
                baselineFreshness = AutoReportEligibility.freshnessFor(
                    health,
                    dumpBuild,
                    BuildConfig.VERSION_NAME
                )
                updatePending = health?.state == ModuleState.NEEDS_RESTART
                evidenceLive = SnapshotRefresh.evidenceUsable(snapshot, health?.state)
                evidenceComplete = AutoReportEligibility.evidenceComplete(
                    evidenceLive = evidenceLive,
                    status = status,
                    dump = dump,
                    dumpBuild = dumpBuild,
                    currentVersion = BuildConfig.VERSION_NAME,
                    updatePending = updatePending
                )
                if (!evidenceComplete) {
                    return thinCollected(
                        baselineFreshness,
                        failures,
                        status,
                        dump,
                        evidenceLive,
                        thinCause(evidenceLive, status, dump)
                    )
                }
                // ITEM 5: pace the baseline's extra gates; the refresh above is its own bounded call.
                // Recompute the budget after the refresh/status/dump updates so the sleep uses only
                // what is left after the refresh, never the stale pre-refresh `remaining`.
                // Never sleep(0): once the budget is spent the next loop top breaks.
                val leftMs = (maxWaitMs - (System.nanoTime() / 1_000_000L - startedAt)).coerceAtLeast(0L)
                if (baselineWait && leftMs > 0L) {
                    try {
                        Thread.sleep(minOf(AutoReportSettle.POLL_MS, leftMs))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        val captureAttempt = runCatching { RootLogs.collectSections(context, background = true) }
        val capture = captureAttempt.getOrNull()
        captureAttempt.exceptionOrNull()?.let {
            failures += "${it.javaClass.simpleName}: ${it.message}"
        }
        val fallback = DuoPrefs.fallback(context)
        val moduleLoadAt = health?.loadedAt
            ?: runCatching { DuoPrefs.moduleLoadTime(context) }.getOrDefault(0L)
        val detectedAt = System.currentTimeMillis()
        val evidence = reportEvidence(status, dump, snapshot.dumpAt, evidenceLive)
        val current = DuoPrefs.read(context)
        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
        val duoEnabled = portrait.enabled || landscape.enabled
        val moduleEnabled = duoEnabled || portrait.iosMode || landscape.iosMode
        // While an update is pending the stored dump/status belong to the previous build; after a
        // timeout on a dead run they belong to a process that is gone. iOS cannot be judged from either,
        // so no ios_miss report is raised from stale evidence.
        val iosActive = (portrait.iosMode || landscape.iosMode) && !updatePending && evidenceLive
        val moduleLog = if (evidenceLive) {
            collectorRead("module-log", failures) {
                detectorModuleLog(dump, L.recentText())
            } ?: ""
        } else {
            ""
        }
        val captureFailure = failures.joinToString("; ").ifBlank { null }
        val storedSuppressed = updatePending || !evidenceLive
        // The report keeps live evidence (buildDiagnostics labels an old build's dump), but the detector
        // must not treat a previous build's or a dead run's attach/hook/iOS lines as this run's problems.
        val problems = ProblemDetector.detect(
            ProblemInputs(
                status = if (storedSuppressed) "" else status,
                dump = if (storedSuppressed) "" else dump,
                fallback = if (storedSuppressed) "" else fallback,
                moduleLog = if (storedSuppressed) "" else moduleLog,
                moduleState = health?.state,
                moduleEnabled = moduleEnabled,
                duoEnabled = duoEnabled,
                iosActive = iosActive,
                updatePending = updatePending,
                capture = capture,
                captureFailure = captureFailure,
                moduleLoadAt = moduleLoadAt,
                now = detectedAt
            )
        )
        val logs = capture?.render().orEmpty()
        // R37: the dedup key is built from this pulse's detected fingerprints and the baseline target,
        // so it can never include a model or a free-text problem.
        val dedupKey = ReportDedup.automatic(
            versionName = BuildConfig.VERSION_NAME,
            model = Build.MODEL.orEmpty(),
            fingerprints = problems.map {
                ProblemDetector.fingerprint(it, BuildConfig.VERSION_NAME, Build.MODEL.orEmpty())
            },
            baselineVersion = baselineVersion
        )
        val settle = AutoReportSettle.reportSettle(
            waiting = waitForSettle,
            reason = settleReason,
            pending = settlePending
        )
        val report = buildFullReport(
            context = context,
            problem = "",
            settings = current,
            status = evidence.status,
            history = DuoPrefs.statusHistory(context),
            dump = evidence.dump,
            moduleLoadAt = 0L,
            logs = logs,
            capture = capture,
            captureFailure = captureFailure,
            dumpAt = evidence.dumpAt,
            evidenceLive = evidenceLive,
            trigger = trigger,
            dedupKey = dedupKey,
            settle = settle
        )
        return AutoReportCollected(
            report = report,
            logs = logs,
            status = evidence.status,
            dump = evidence.dump,
            dumpAt = evidence.dumpAt,
            sections = capture?.sections?.size ?: 0,
            problems = problems,
            evidenceLive = evidenceLive,
            baselineFreshness = baselineFreshness,
            settleReason = settleReason,
            dedupKey = dedupKey
        )
    }

    /**
     * R24 finding 4: the specific reason a FRESH snapshot is thin, in the order the evidence checks
     * fail. Only these causes are reachable: a differing dump is classified STALE and a pending update
     * never passes `shouldRefresh`, so both are rejected before this FRESH-only cause list.
     */
    private fun thinCause(evidenceLive: Boolean, status: String, dump: String): String = when {
        !evidenceLive -> "dead-evidence"
        status.isBlank() -> "status-blank"
        dump.isBlank() -> "dump-blank"
        else -> ""
    }

    /** ITEM 5: the keyguard lock state; `null` is unreadable and must not block the baseline. */
    private fun keyguardLocked(context: Context): Boolean? = runCatching {
        (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked
    }.getOrNull()

    /** The class of the first guarded read that failed, so a thin detail names the real cause. */
    private fun failureClass(failures: List<String>): String? =
        failures.firstOrNull()?.substringAfter(':', "")?.trim()?.takeIf { it.isNotEmpty() }

    /** A thin collection: no report, no ZIP, the exact reason the pulse keeps waiting. */
    private fun thinCollected(
        freshness: BaselineFreshness,
        failures: List<String>,
        status: String = "",
        dump: String = "",
        evidenceLive: Boolean = false,
        cause: String = ""
    ): AutoReportCollected = AutoReportCollected(
        report = "",
        logs = "",
        status = status,
        dump = dump,
        sections = 0,
        problems = emptyList(),
        evidenceLive = evidenceLive,
        baselineFreshness = freshness,
        evidenceComplete = false,
        deferDetail = AutoReportEligibility.deferDetail(freshness, false, failureClass(failures), cause)
    )

    internal fun zip(context: Context, collected: AutoReportCollected): ZipArtifact {
        var stage = "unknown"
        val file = writeReportZip(
            context,
            collected.report,
            collected.logs,
            collected.evidenceStatus,
            collected.evidenceDump,
            collected.evidenceDumpAt,
            evidenceLive = collected.evidenceLive,
            onFailure = { stage = it }
        ) ?: throw IllegalStateException("zip unavailable: $stage")
        return ZipArtifact(file, file.length())
    }

    /** Relay-only sender: never the direct bot-token route, never a notification. */
    private class RelaySender : AutoReportSender {

        override fun sendZip(artifact: ZipArtifact, caption: String): SendOutcome {
            val file = artifact.file ?: return SendOutcome.Failed("no-file")
            return toOutcome(TelegramLog.sendRelayOnly(file, caption))
        }

        private fun toOutcome(result: TelegramLog.RelaySendResult): SendOutcome =
            if (result.sent) {
                SendOutcome.Sent
            } else {
                SendOutcome.Failed(result.error.ifBlank { "upload" })
            }
    }
}
