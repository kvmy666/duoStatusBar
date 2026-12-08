package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.diagnostics.AutoReportFacts
import io.github.kvmy666.duostatusbar.diagnostics.Redact
import io.github.kvmy666.duostatusbar.diagnostics.ReportCompleteness
import io.github.kvmy666.duostatusbar.diagnostics.ReportFacts
import io.github.kvmy666.duostatusbar.diagnostics.RootCapture
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.rom.RomMarkerSource
import io.github.kvmy666.duostatusbar.hook.rom.RomMarkers
import io.github.kvmy666.duostatusbar.hook.rom.RomProfiles
import io.github.kvmy666.duostatusbar.hook.rom.RomResolver
import io.github.kvmy666.duostatusbar.settings.AutoReportLedger
import io.github.kvmy666.duostatusbar.settings.AutoReportStore
import io.github.kvmy666.duostatusbar.settings.ConsentGate
import io.github.kvmy666.duostatusbar.settings.ConsentState
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import io.github.kvmy666.duostatusbar.settings.ModuleHealthCheck
import io.github.kvmy666.duostatusbar.settings.ModuleLoadDiagnosis
import io.github.kvmy666.duostatusbar.settings.ModuleLoadReport
import io.github.kvmy666.duostatusbar.settings.ModuleState
import io.github.kvmy666.duostatusbar.settings.ReportDefaults
import io.github.kvmy666.duostatusbar.settings.SettingsHistory
import io.github.kvmy666.duostatusbar.settings.TelegramLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** FR-28: where the support button goes. */
internal const val DONATE_URL = "https://paypal.me/kroomfahd"

/** Where a fallback report goes: the developer's Telegram, and the issue tracker. */
internal const val TELEGRAM_CHAT_URL = "https://t.me/kvmy1"
internal const val GITHUB_NEW_ISSUE = "https://github.com/kvmy666/duoStatusBar/issues/new"

/**
 * The header the module writes in front of its own log inside the diagnostic dump. The app process
 * cannot read the module's ring buffer, so this section is the real module log an automatic report has.
 */
internal const val MODULE_LOG_MARKER = "=== module log (from the module, no root needed) ==="

/**
 * The module log embedded in a stored diagnostic [dump], or null when the dump has no such section.
 * The last marker wins, because a dump can quote an older one; a blank section is "not present".
 */
internal fun moduleLogFromDump(dump: String): String? {
    val at = dump.lastIndexOf(MODULE_LOG_MARKER)
    if (at < 0) return null
    return dump.substring(at + MODULE_LOG_MARKER.length).trim().ifBlank { null }
}

internal val TELEGRAM_PACKAGES = listOf(
    "org.telegram.messenger",
    "org.telegram.messenger.web",
    "org.telegram.messenger.beta"
)

/**
 * Saves the diagnostics file and hands it to Telegram, so one press gets the log on its way. When
 * Telegram is not installed the chat is opened instead, and the file can be attached from
 * "Save status to a file".
 */
internal fun sendLogOnTelegram(context: Context, report: String) {
    val file = writeDiagnostics(context, report)
    // Preferred: the bot uploads it straight to the developer's chat, no user step.
    if (file != null &&
        TelegramLog.send(context, file, "Duo Status Bar fallback report") == TelegramLog.Result.SENT
    ) return
    // Bot not configured or offline: hand the file to Telegram if installed, else open the chat.
    val uri = file?.let { fileUri(context, it) }
    val telegram = TELEGRAM_PACKAGES.firstOrNull { pkg ->
        runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.isSuccess
    }
    if (uri != null && telegram != null) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, "Duo Status Bar log")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            setPackage(telegram)
        }
        if (runCatching { context.startActivity(send) }.isSuccess) return
    }
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM_CHAT_URL))) }
        .onFailure { L.w("telegram open: ${it.message}") }
}

/** Opens the developer's Telegram chat, for a user who cannot yet produce a module report. */
internal fun openTelegramChat(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM_CHAT_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure { L.w("telegram chat open: ${it.message}") }
}

/** Opens the LSPosed manager, where the module is enabled and System UI is added to its scope. */
internal fun openLsposed(context: Context): Boolean {
    val launch = context.packageManager.getLaunchIntentForPackage("org.lsposed.manager")
        ?: return false
    return runCatching {
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}

/** Opens a new GitHub issue with the device and status pre-filled; the report file can be attached there. */
internal fun openGitHubIssue(context: Context, fallback: String, status: String) {
    val body = buildString {
        appendLine("Duo Status Bar fallback report")
        appendLine()
        appendLine("fallback: $fallback")
        appendLine("status: $status")
        appendLine(
            "device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, " +
                "Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})"
        )
        append("Attach the log from the About section.")
    }
    val url = "$GITHUB_NEW_ISSUE?body=${Uri.encode(body)}"
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        .onFailure { L.w("github open: ${it.message}") }
}

/**
 * The `module load:` value for a report.
 *
 * The screen that builds a report can only pass 0 for the load time, so trusting that alone printed
 * "never" on devices where the module was demonstrably running. The load stamp and the heartbeat are
 * both readable from `Settings.Global`, so they are consulted instead of claiming the module never
 * loaded. An explicit [moduleLoadAt] still wins when a caller has it.
 */
internal fun moduleLoadLine(
    moduleLoadAt: Long,
    status: String,
    history: List<String>,
    lastLoadAt: Long,
    heartbeatAt: Long,
    nowMs: Long,
    liveContact: Boolean = false
): String = when {
    moduleLoadAt > 0L -> formatTimestamp(moduleLoadAt)
    lastLoadAt > 0L -> {
        // A load stamp alone does not prove the module is still here: after an unscope and a System UI
        // restart, the old stamp survives. Pair it with a fresh heartbeat, or the report would present
        // the previous run's load as current. A live contact (a snapshot the module answered now) is
        // the proof, so an old build that writes no heartbeat is not called stopped.
        val fresh = liveContact || (heartbeatAt > 0L &&
            (nowMs <= 0L || nowMs - heartbeatAt <= DuoPrefs.HEARTBEAT_STALE_MS))
        if (fresh) {
            formatTimestamp(lastLoadAt)
        } else {
            formatTimestamp(lastLoadAt) + " (last load; module not running now)"
        }
    }
    heartbeatAt > 0L -> {
        val stamp = "${formatTimestamp(heartbeatAt)} (heartbeat)"
        // An old beat means the module was unscoped and System UI restarted without it.
        if (!liveContact && nowMs - heartbeatAt > DuoPrefs.HEARTBEAT_STALE_MS) {
            "$stamp, module not running now"
        } else {
            stamp
        }
    }
    status.isNotBlank() || history.isNotEmpty() -> "unknown (module reported, no load stamp)"
    else -> "never (LSPosed has not injected the module into System UI)"
}

/**
 * The `module load:` value when the installed APK is newer than the module that System UI runs.
 *
 * A pending update is one fact, not a load failure: the previous build is loaded and drawing, it just
 * cannot be the new build until System UI restarts. Naming both builds makes the next step obvious
 * without ever printing "never" or "module not running now".
 */
internal fun updatePendingLine(runningVersion: String?, appVersion: String): String {
    val old = runningVersion?.trim()?.takeIf { it.isNotEmpty() } ?: "the previous build"
    return "update installed; System UI still runs $old; " +
        "restart System UI or reboot to load $appVersion"
}

/**
 * The status/dump evidence a report may ship. A timed-out snapshot taken while the module is not live
 * is the previous run's leftovers; it contributes no status, dump or dump time to a text or ZIP report.
 */
internal data class ReportEvidence(
    val status: String,
    val dump: String,
    val dumpAt: Long
)

internal fun reportEvidence(
    status: String,
    dump: String,
    dumpAt: Long,
    evidenceLive: Boolean
): ReportEvidence = if (evidenceLive) {
    ReportEvidence(status, dump, dumpAt)
} else {
    ReportEvidence("", "", 0L)
}

/**
 * The dump time a report may print. A blank dump has no timestamp, even when the stored stamp is left
 * over from the status-only snapshot that replaced it (B1); only a non-blank live dump may fall back
 * to [DuoPrefs.dumpAt].
 */
internal fun evidenceDumpTime(
    context: Context,
    evidence: ReportEvidence,
    evidenceLive: Boolean
): Long = if (evidenceLive && evidence.dump.isNotBlank()) {
    evidence.dumpAt.takeIf { it > 0L }
        ?: runCatching { DuoPrefs.dumpAt(context) }.getOrDefault(0L)
} else {
    0L
}

/** The report the About buttons send — one text, shared or written to a file. */
internal fun buildDiagnostics(
    context: Context,
    settings: DuoSettings,
    status: String,
    history: List<String>,
    dump: String,
    moduleLoadAt: Long,
    /** When [dump] was written (see [DuoPrefs.dumpAt]); 0 falls back to the stored stamp. */
    dumpAt: Long = 0L,
    /** The structured capture, when the caller has it. Its section states feed the completeness header. */
    capture: RootCapture? = null,
    /** The rendered capture, for callers that only kept the text. */
    captureText: String = "",
    /** Set when the capture itself threw; every capture section then says so. */
    captureFailure: String? = null,
    /** The user's own description; printed right after the completeness header. */
    userMessage: String? = null,
    evidenceLive: Boolean = true,
    liveContact: Boolean = evidenceLive,
    /** R37: the stable token naming what triggered this report; blank for callers that do not know. */
    trigger: String = "",
    /** R37: the dedup key, or blank to print `none`. Hex only. */
    dedupKey: String = "",
    /** R41-B3: the settle token (`ready`, or `timeout surfaces=…`), blank when the report did not wait. */
    settle: String = ""
): String {
    val loadAt = DuoPrefs.moduleLoadTime(context)
    val heartbeatAt = DuoPrefs.heartbeat(context)
    val now = System.currentTimeMillis()
    val health = runCatching { ModuleHealthCheck.of(context) }.getOrNull()
    // Guidance for the never-loaded case: read from the same capture the header describes, so the
    // "likely cause" matches the facts below instead of guessing from the package list alone.
    val loadDiagnosis = runCatching {
        ModuleLoadDiagnosis.of(context, health, capture, captureFailure)
    }.getOrNull()
    // One gate for every report path: after an unscope and a System UI restart the refresh times out,
    // but the stored same-build status/dump from the dead run survive and carry no stale version label.
    // Dropping them here keeps every fact below from describing a process that is gone.
    val evidence = reportEvidence(status, dump, dumpAt, evidenceLive)
    val evidenceStatus = evidence.status
    val evidenceHistory = if (evidenceLive) history else emptyList()
    val evidenceDump = evidence.dump
    val evidenceDumpAt = evidenceDumpTime(context, evidence, evidenceLive)
    // An installed update is the one clear state: the old build is loaded, and only a restart loads
    // this one. The moduleLoadLine stale-heartbeat wording would wrongly say it is not running.
    val loadLine = if (health?.state == ModuleState.NEEDS_RESTART) {
        updatePendingLine(health.runningVersion, BuildConfig.VERSION_NAME)
    } else {
        moduleLoadLine(
            moduleLoadAt,
            evidenceStatus,
            evidenceHistory,
            loadAt,
            heartbeatAt,
            now,
            liveContact = liveContact
        )
    }
    val autoFacts = autoReportFacts(context, now)
    val sections = ReportCompleteness.build(
        status = evidenceStatus,
        history = evidenceHistory,
        dump = evidenceDump,
        moduleLoad = loadLine,
        capture = capture,
        captureText = captureText,
        captureFailure = captureFailure,
        autoReport = autoFacts
    )
    val lastChange = runCatching { SettingsHistory.read(context) }.getOrNull()
    val revision = runCatching { DuoPrefs.revision(context) }.getOrDefault(0L)
    val perPiece = ReportFacts.perPieceStatus(
        status = evidenceStatus,
        dump = evidenceDump,
        settings = settings,
        health = health,
        lastChange = lastChange,
        revision = revision,
        capture = capture,
        captureText = captureText,
        captureFailure = captureFailure,
        formatTimestamp = ::formatTimestamp,
        appVersion = BuildConfig.VERSION_NAME,
        dumpAt = evidenceDumpAt
    )
    val raw = buildString {
        appendLine("Duo Status Bar diagnostics")
        appendLine(ReportCompleteness.render(sections))
        // R37: name what caused this report and the dedup key, after the completeness header and before
        // settings. The auto block below shows the previous pulse; this line is the current one.
        trigger.trim().takeIf { it.isNotEmpty() }?.let { appendLine("report trigger: $it") }
        appendLine("dedup=${dedupKey.trim().ifBlank { "none" }}")
        // R41-B3: the settle result belongs next to the dedup key: both describe this pulse, not the
        // module's stored state. Omitted entirely when nothing waited.
        settle.trim().takeIf { it.isNotEmpty() }?.let { appendLine("report settle: $it") }
        // The user's message follows the header immediately, so a reader sees the complaint before the
        // settings; the completeness header stays the first block of the report.
        val message = userMessage?.trim().orEmpty()
        if (message.isNotEmpty()) {
            appendLine("user message:")
            appendLine(message)
        }
        appendLine("settings: $settings")
        appendLine("module load: $loadLine")
        // App-side companion to the module's own dump: the one line a never-loaded device can still
        // report. Always present, exact-token vocabulary, never throws.
        appendLine(
            ModuleLoadReport.of(
                context = context,
                health = health,
                capture = capture,
                captureText = captureText,
                captureFailure = captureFailure,
                // The caller's value is 0 on the auto-report path; a stored stamp read here still
                // proves the load. ReportFacts already read this stamp, so a health read failure
                // must not discard it.
                moduleLoadAt = if (moduleLoadAt > 0L) moduleLoadAt else loadAt,
                heartbeatAt = heartbeatAt,
                now = now,
                status = evidenceStatus
            )
        )
        // Only a never-loaded module needs an explanation; every other state keeps the old header.
        // This is guidance for the reader, not an automatic-report trigger.
        if (health?.state == ModuleState.NEVER_LOADED) {
            loadDiagnosis?.reportCause()?.let { appendLine("likely cause: $it") }
            loadDiagnosis?.reportStep()?.let { appendLine("next step: $it") }
            if (loadDiagnosis?.reportCannotReadFrameworkLogs == true) {
                appendLine(
                    "report capability: root or Shizuku is not granted, so LSPosed and framework " +
                        "logs were not read."
                )
            }
        }
        append("module: ")
        appendLine(evidenceStatus.ifEmpty { "no report yet" })
        if (evidenceHistory.isNotEmpty()) {
            appendLine("history:")
            evidenceHistory.forEach { appendLine("  $it") }
        }
        appendLine()
        append(perPiece)
        appendLine()
        // Always present, so even a report with no module log says exactly which build, device and
        // module state it came from - the facts that fix a "nothing happens" report.
        append(appEnvironment(context, evidenceDump))
        appendLine()
        append(ReportCompleteness.autoReportBlock(autoFacts))
        // The full dump (build identity, id probes, view tree, readers). Release dumps are present; a
        // never-loaded report has no dump to print.
        if (evidenceDump.isNotEmpty()) {
            appendLine()
            append(
                labelStaleDump(
                    evidenceDump,
                    BuildConfig.VERSION_NAME,
                    dumpAt = evidenceDumpAt,
                    now = now
                )
            )
        }
    }
    // Defense in depth: the builders return redacted text, and the ZIP/document writers redact again.
    return Redact.text(raw)
}

/**
 * The automatic reporter facts printed in every report. The store read is guarded; an unreadable or
 * missing store gets a factual fallback instead of null, so the automatic-report section is never
 * missing. `sendsToday` is day-rolled: a stored count from another day reads as 0, exactly as the
 * pulse would treat it.
 */
internal fun autoReportFacts(
    context: Context,
    now: Long = System.currentTimeMillis()
): AutoReportFacts = runCatching {
    val state = AutoReportStore.open(context).load()
    AutoReportFacts(
        consent = state.consent.name.lowercase(),
        consentEffective = ConsentGate.enabled(state.consent, ReportDefaults.ON_BY_DEFAULT),
        onByDefault = ReportDefaults.ON_BY_DEFAULT,
        baselineSentVersion = state.baselineSentVersion,
        lastPulseAt = state.lastPulseAt,
        lastPulseResult = state.lastPulseResult,
        lastFailure = state.lastFailure,
        sendsToday = if (state.day == AutoReportLedger.dayOf(now)) state.sendsToday else 0,
        day = state.day
    )
}.getOrElse { fallbackAutoReportFacts() }

/**
 * R24 finding 6: a store that cannot be read still prints a factual section. Consent is `unknown` and
 * the effective consent is the default policy; every counter/string is zero/blank. No personal data.
 */
internal fun fallbackAutoReportFacts(): AutoReportFacts = AutoReportFacts(
    consent = "unknown",
    consentEffective = ConsentGate.enabled(ConsentState.UNANSWERED, ReportDefaults.ON_BY_DEFAULT),
    onByDefault = ReportDefaults.ON_BY_DEFAULT,
    baselineSentVersion = 0,
    lastPulseAt = 0L,
    lastPulseResult = "",
    lastFailure = "",
    sendsToday = 0,
    day = 0L
)

/**
 * The ROM adapter for this device, with the SDK gate applied. Both the app environment and the report
 * ZIP go through here so they cannot disagree; omitting the SDK is what let a profile measured on one
 * Android version claim `measured=true` on another. [markers] is the SystemUI proof that keeps a
 * Xiaomi-brand custom ROM from being reported as HyperOS. This goes through [RomResolver] so the report
 * path and the hook cannot assemble the same inputs differently (R15).
 */
internal fun reportRom(
    manufacturer: String,
    brand: String,
    product: String,
    display: String,
    profiles: List<RomAdapter>,
    sdk: Int,
    markers: RomMarkers = RomMarkers.UNKNOWN
): RomAdapter =
    RomResolver.resolve(
        manufacturer = manufacturer,
        brand = brand,
        product = product,
        display = display,
        api = sdk,
        markers = markers,
        profiles = profiles
    )

/**
 * The one-line adapter summary shared by the app environment and the report. `unknown` stays the null
 * spelling; the runtime marker is appended only when a marker actually selected the adapter (R17D).
 */
internal fun adapterSummary(rom: RomAdapter?): String {
    val marker = rom?.marker.orEmpty()
    return "rom adapter: ${rom?.id ?: "unknown"} (measured=${rom?.measured ?: false}" +
        if (marker.isBlank()) ")" else ", marker=$marker)"
}

/**
 * R25: the module's own adapter id from its diagnostic dump.
 *
 * The dump carries the block form:
 * ```
 * rom adapter:
 *   id=coloros label=... marker=...
 * ```
 * The app-side line `rom adapter: aosp (measured=false)` must not match, so the regex requires the
 * colon to end the line. The app process used to print its own (wrong) `aosp` on a device the module
 * had already resolved to `coloros` (`.pm/evidence/u1130/duo-report-20261130-103421/diagnostics.txt:49`
 * vs `:72`); preferring this id makes the report agree with the module. No vendor literal is used.
 */
private val MODULE_ADAPTER_BLOCK = Regex("(?m)^rom adapter:[ \\t]*\\r?\\n[ \\t]*id=(\\S+)")

internal fun moduleAdapterId(dump: String): String? =
    MODULE_ADAPTER_BLOCK.find(dump)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

/**
 * R25: the module's own marker from the same block line as [moduleAdapterId].
 *
 * The marker is the reason the module chose the adapter (`marker=class:...` / `marker=id:...`); the
 * app process must not keep printing its own local marker when the module already recorded the proof.
 * The token has no spaces, so reading it up to the next whitespace stays on the dump's `id=` line.
 */
private val MODULE_ADAPTER_MARKER =
    Regex("(?m)^rom adapter:[ \\t]*\\r?\\n[ \\t]*id=\\S+[^\\r\\n]*?\\bmarker=(\\S+)")

internal fun moduleAdapterMarker(dump: String): String? =
    MODULE_ADAPTER_MARKER.find(dump)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

/**
 * R37: the module's own `measured=true|false` token from the same `rom adapter:` id line. The module
 * lane adds it; an old dump without the token returns null so the caller falls back to the local
 * adapter. The inline app line `rom adapter: aosp (measured=false)` is not the block form.
 */
private val MODULE_ADAPTER_MEASURED =
    Regex("(?m)^rom adapter:[ \\t]*\\r?\\n[ \\t]*id=\\S+[^\\r\\n]*?\\bmeasured=(true|false)")

internal fun moduleAdapterMeasured(dump: String): Boolean? =
    MODULE_ADAPTER_MEASURED.find(dump)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull()

/**
 * R41-B3: the module's panel facts from the `shadeMeasured=… coverHook=… panelExpansionKind=…`
 * line. The app's own resolved adapter can disagree with the module that is actually drawing; when
 * the dump is this build, those measured facts win.
 */
internal data class ModulePanelFacts(
    val shadeMeasured: Boolean,
    val coverHook: Boolean,
    val panelExpansionKind: String,
    val panelHookMeasured: Boolean,
    val panelOwnerAvailable: Boolean
)

private val MODULE_PANEL_LINE = Regex(
    """(?m)^\s*shadeMeasured=(true|false)\s+coverHook=(true|false)\s+""" +
        """panelExpansionKind=(\S+)\s+panelHookMeasured=(true|false)\s+""" +
        """panelOwnerAvailable=(true|false)"""
)

internal fun modulePanelFacts(dump: String): ModulePanelFacts? {
    val match = MODULE_PANEL_LINE.find(dump) ?: return null
    val values = match.groupValues
    return ModulePanelFacts(
        shadeMeasured = values[1].toBooleanStrictOrNull() ?: return null,
        coverHook = values[2].toBooleanStrictOrNull() ?: return null,
        panelExpansionKind = values[3],
        panelHookMeasured = values[4].toBooleanStrictOrNull() ?: return null,
        panelOwnerAvailable = values[5].toBooleanStrictOrNull() ?: return null
    )
}

/** The adapter id the report should print/ZIP: the module's when present, else the local one. */
internal fun reportAdapterId(rom: RomAdapter?, dump: String): String =
    moduleAdapterId(dump) ?: rom?.id ?: "unknown"

/**
 * Facts the app can always read, even when the module never loaded and there is no root. This is what
 * turns a ~1 KB "module load: never" report into something actionable: the app build, the device identity,
 * the ROM adapter and, above all, whether LSPosed actually has the module enabled and scoped.
 */
internal fun appEnvironment(context: Context, dump: String = ""): String = buildString {
    appendLine("=== app environment ===")
    appendLine("app: ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}, debug=${BuildConfig.DEBUG})")
    appendLine(
        "device: ${android.os.Build.MANUFACTURER} ${android.os.Build.BRAND} " +
            "${android.os.Build.MODEL} / ${android.os.Build.DEVICE} / ${android.os.Build.PRODUCT}"
    )
    appendLine("android: SDK ${android.os.Build.VERSION.SDK_INT} RELEASE ${android.os.Build.VERSION.RELEASE}")
    // R37: the exact ROM build, so a report from an unmeasured ROM names the firmware it came from.
    appendLine(
        runCatching {
            "build: fingerprint=${android.os.Build.FINGERPRINT} display=${android.os.Build.DISPLAY} " +
                "incremental=${android.os.Build.VERSION.INCREMENTAL} " +
                "securityPatch=${android.os.Build.VERSION.SECURITY_PATCH}"
        }.getOrElse { "build: unreadable (${it.javaClass.simpleName})" }
    )
    val sysui = packageVersion(context, "com.android.systemui") ?: "not visible"
    appendLine("systemui: $sysui")
    val rom = runCatching {
        reportRom(
            android.os.Build.MANUFACTURER.orEmpty(), android.os.Build.BRAND.orEmpty(),
            android.os.Build.PRODUCT.orEmpty(), android.os.Build.DISPLAY.orEmpty(),
            RomProfiles.load(context), android.os.Build.VERSION.SDK_INT,
            RomMarkerSource.read(context)
        )
    }.getOrNull()
    // R25: prefer the module's own id from the dump; without a dump the local adapter is the only fact.
    val moduleId = moduleAdapterId(dump)
    val moduleMarker = moduleAdapterMarker(dump)
    // R37: the module's measured token wins when the dump carries it; an old dump falls back to local.
    val measured = moduleAdapterMeasured(dump) ?: rom?.measured ?: false
    appendLine(
        if (moduleId != null) {
            val markerSuffix =
                if (!moduleMarker.isNullOrBlank()) ", marker=$moduleMarker" else ""
            "rom adapter: $moduleId (measured=$measured$markerSuffix)"
        } else {
            adapterSummary(rom)
        }
    )
    val lsposed = installedLsposedManager(context) != null
    appendLine("lsposed manager installed: $lsposed")
    // R37: LSPosed fork identity (official LSPosed vs a maintainer's build), bounded to one safe line.
    appendLine(lsposedManagerLine(context))
    val health = runCatching { ModuleHealthCheck.of(context) }.getOrNull()
    append(
        "module state: " + if (health != null) {
            "${health.state} (${health.mode.label})"
        } else {
            "unknown (off)"
        }
    )
}

private fun packageVersion(context: Context, pkg: String): String? = try {
    val info = context.packageManager.getPackageInfo(pkg, 0)
    "${info.versionName} (code ${@Suppress("DEPRECATION") info.versionCode})"
} catch (_: Throwable) {
    null
}

/**
 * R37: one known LSPosed manager package and the fork it identifies.
 *
 * Evidence: `/home/abdulkarim/duoStatusBar/.pm/evidence/r37-rel/REPORT.md:63` — the R37-REL e2e bench
 * ran Vector (`org.matrix.vector.manager`) while the report probed only the official package, so it
 * printed `installed=false` and lost the fork identity. This table is the only place those ids live.
 */
internal data class LsposedManagerFork(val packageName: String, val fork: String)

internal val LSPOSED_MANAGER_FORKS = listOf(
    LsposedManagerFork("org.lsposed.manager", "lsposed"),
    LsposedManagerFork("org.matrix.vector.manager", "vector")
)

/** The first installed manager from [LSPOSED_MANAGER_FORKS], or null. Every probe is guarded. */
internal fun installedLsposedManager(context: Context): LsposedManagerFork? {
    val pm = context.packageManager
    return LSPOSED_MANAGER_FORKS.firstOrNull {
        runCatching { pm.getPackageInfo(it.packageName, 0) }.isSuccess
    }
}

/**
 * R37: one bounded identity line for the LSPosed manager, so a report can tell the official manager
 * from a maintainer's fork. Pure and bounded (fork ≤ 16, label ≤ 64, version ≤ 32, no newline/control
 * chars), so a hostile or noisy label can never break the report's line format. Absent is an explicit
 * `package=none installed=false`, not a missing line.
 */
internal fun lsposedManagerLine(
    installed: Boolean,
    packageName: String = "org.lsposed.manager",
    fork: String = "lsposed",
    label: String? = null,
    versionName: String? = null,
    versionCode: Long = 0L
): String {
    if (!installed) return "lsposed manager: package=none installed=false"
    return "lsposed manager: package=$packageName fork=${safeField(fork, 16)} " +
        "label=${safeField(label, 64)} version=${safeField(versionName, 32)} (code $versionCode)"
}

private fun lsposedManagerLine(context: Context): String {
    val manager = installedLsposedManager(context)
        ?: return lsposedManagerLine(installed = false)
    val info = runCatching {
        context.packageManager.getPackageInfo(manager.packageName, 0)
    }.getOrNull()
    val label = runCatching {
        info?.applicationInfo?.let { context.packageManager.getApplicationLabel(it).toString() }
    }.getOrNull()
    return lsposedManagerLine(
        installed = true,
        packageName = manager.packageName,
        fork = manager.fork,
        label = label,
        versionName = info?.versionName,
        versionCode = info?.longVersionCode ?: 0L
    )
}

/** Collapse whitespace/control runs to one space and cap at [max]; blank reads `unknown`. */
private fun safeField(raw: String?, max: Int): String =
    raw.orEmpty().replace(Regex("[\\p{Cntrl}\\s]+"), " ").trim().take(max).ifBlank { "unknown" }

/** The complete bug report: the user's description, the diagnostics, then the device capture. */
internal fun buildFullReport(
    context: Context,
    problem: String,
    settings: DuoSettings,
    status: String,
    history: List<String>,
    dump: String,
    moduleLoadAt: Long,
    logs: String,
    /** The structured capture, when the caller kept it; otherwise [logs] is parsed. */
    capture: RootCapture? = null,
    /** Set when collecting the capture threw. */
    captureFailure: String? = null,
    /** When [dump] was written (see [DuoPrefs.dumpAt]); 0 falls back to the stored stamp. */
    dumpAt: Long = 0L,
    evidenceLive: Boolean = true,
    /** R37: the trigger token; see [ReportTrigger]. */
    trigger: String = "",
    /** R37: the dedup key shared with the relay caption. */
    dedupKey: String = "",
    /** R41-B3: the settle token printed after `dedup=`; blank when the report did not wait. */
    settle: String = ""
): String {
    val raw = buildString {
        append(
            buildDiagnostics(
                context,
                settings,
                status,
                history,
                dump,
                moduleLoadAt,
                dumpAt = dumpAt,
                capture = capture,
                captureText = logs,
                captureFailure = captureFailure,
                userMessage = problem,
                evidenceLive = evidenceLive,
                trigger = trigger,
                dedupKey = dedupKey,
                settle = settle
            )
        )
        append("\n\n===== device capture =====\n")
        append(logs)
    }
    return Redact.text(raw)
}

internal fun formatTimestamp(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

internal fun shareText(context: Context, report: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, report)
    }
    context.startActivity(Intent.createChooser(send, "Share log"))
}

/**
 * Hands the collected log to a share sheet, where the user picks Telegram (the developer, @kvmy1),
 * another app, or "Save to Files" — one button, "send it" or "keep it", as the user prefers.
 */
internal fun shareLog(context: Context, file: Uri) {
    val share = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, file)
        putExtra(Intent.EXTRA_TEXT, "Duo Status Bar log, @kvmy1")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        Intent.createChooser(share, context.getString(R.string.settings_log_share_title))
    )
}

/**
 * FR-28: writes the report to the app's own diagnostics directory and returns a shareable Uri.
 *
 * A bug report needs the whole log, and a shared string gets truncated by chat apps. The file lives in
 * the app's external files dir and is handed out through a FileProvider, so nothing else is exposed.
 * Returns null (and the caller shares nothing) if the directory is unavailable.
 */
internal fun writeDiagnostics(context: Context, report: String): File? = try {
    val dir = context.getExternalFilesDir("diagnostics") ?: return null
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    File(dir, "duo-diagnostics-$stamp.txt").apply { writeText(Redact.text(report)) }
} catch (t: Throwable) {
    L.w("diagnostics file: ${t.javaClass.simpleName}: ${t.message}")
    null
}

/** A shareable Uri for a written diagnostics [file], or null if the FileProvider cannot serve it. */
internal fun fileUri(context: Context, file: File): Uri? = try {
    FileProvider.getUriForFile(context, "${context.packageName}.files", file)
} catch (t: Throwable) {
    L.w("diagnostics uri: ${t.javaClass.simpleName}: ${t.message}")
    null
}

/**
 * T3b2a: builds a self-contained bug-report ZIP (manifest + diagnostics + module log + logcat) in the
 * app's diagnostics directory, prunes old reports and text dumps, and returns the file (or null on
 * failure). UI wiring is intentionally not part of this function.
 *
 * The directory is the external files dir, falling back to `filesDir/diagnostics` when the external one
 * is unavailable (the LM-G820 ZIP failure was a null external dir). [onFailure] names the failing stage
 * (`dir`, `dest`, `inputs`, `write:<Class>`, `prune`) so the caller's report says the cause instead of
 * a bare class. A `prune` failure is best-effort and still returns the written ZIP.
 *
 * [writer] and [prune] are test seams; production uses [DuoReport.writeZip] and [DuoReport.prune].
 */
internal fun writeReportZip(
    context: Context,
    report: String,
    logs: String,
    status: String,
    dump: String,
    /** When [dump] was written (see [DuoPrefs.dumpAt]); 0 falls back to the stored stamp. */
    dumpAt: Long = 0L,
    evidenceLive: Boolean = true,
    writer: (File, DuoReportInputs) -> Unit = { file, inputs -> DuoReport.writeZip(file, inputs) },
    prune: (File, String, Int) -> Unit = { dir, prefix, keep -> DuoReport.prune(dir, prefix, keep) },
    onFailure: (String) -> Unit = {}
): File? {
    val dir = context.getExternalFilesDir("diagnostics") ?: File(context.filesDir, "diagnostics")
    dir.mkdirs()
    if (!dir.isDirectory || !dir.canWrite()) {
        onFailure("dir")
        L.w("report zip: dir: not a writable directory: ${dir.absolutePath}")
        return null
    }
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val destination = try {
        // Reserve a unique name: two reports in the same second must not collide, and writeZip
        // refuses an existing destination. Remove the placeholder so writeZip may create the file.
        val placeholder = File.createTempFile("duo-report-$stamp-", ".zip", dir)
        if (!placeholder.delete()) {
            onFailure("dest")
            L.w("report zip: dest: could not clear placeholder ${placeholder.name}")
            return null
        }
        placeholder
    } catch (t: Throwable) {
        onFailure("dest")
        L.w("report zip: dest: ${t.javaClass.simpleName}: ${t.message}")
        return null
    }

    val inputs = try {
        // Same gate as buildDiagnostics: a dead-run status/dump must not be embedded in the ZIP either.
        val evidence = reportEvidence(status, dump, dumpAt, evidenceLive)
        val evidenceStatus = evidence.status
        val evidenceDump = evidence.dump
        val evidenceDumpAt = evidenceDumpTime(context, evidence, evidenceLive)

        val rom = runCatching {
            reportRom(
                android.os.Build.MANUFACTURER.orEmpty(), android.os.Build.BRAND.orEmpty(),
                android.os.Build.PRODUCT.orEmpty(), android.os.Build.DISPLAY.orEmpty(),
                RomProfiles.load(context), android.os.Build.VERSION.SDK_INT,
                RomMarkerSource.read(context)
            )
        }.getOrNull()
        // A module line is trusted only while the dump is this build; an old build's panel facts
        // describe another System UI.
        val dumpCurrent = dumpVersion(evidenceDump)?.trim() == BuildConfig.VERSION_NAME
        val panel = if (dumpCurrent) modulePanelFacts(evidenceDump) else null

        val device = mapOf(
            "manufacturer" to android.os.Build.MANUFACTURER.orEmpty(),
            "brand" to android.os.Build.BRAND.orEmpty(),
            "model" to android.os.Build.MODEL.orEmpty(),
            "device" to android.os.Build.DEVICE.orEmpty(),
            "product" to android.os.Build.PRODUCT.orEmpty(),
            "sdk" to android.os.Build.VERSION.SDK_INT.toString(),
            "release" to android.os.Build.VERSION.RELEASE.orEmpty()
        )
        val adapter = mapOf(
            // R25: the module's own id wins when the dump carries it, so manifest.json and the printed
            // environment cannot disagree with the module (103421 used to say aosp while the module said
            // coloros).
            "id" to reportAdapterId(rom, evidenceDump),
            // R37: the module's measured token wins when the dump carries it; an old dump falls back.
            "measured" to (moduleAdapterMeasured(evidenceDump) ?: rom?.measured ?: false).toString(),
            "marker" to (moduleAdapterMarker(evidenceDump) ?: rom?.marker ?: ""),
            // R41-B3: the module's panel facts win only when the dump is this build; otherwise the
            // app's adapter values stand and the manifest says which source it used.
            "shadeMeasured" to (panel?.shadeMeasured ?: rom?.shadeMeasured ?: false).toString(),
            "coverHook" to (panel?.coverHook ?: rom?.coverHook ?: false).toString(),
            "panelExpansionKind" to (panel?.panelExpansionKind
                ?: rom?.panelExpansionKind ?: "unknown"),
            "panelHookMeasured" to (panel?.panelHookMeasured
                ?: rom?.panelHookMeasured ?: false).toString(),
            "panelOwnerAvailable" to (panel?.panelOwnerAvailable
                ?: rom?.panelOwnerAvailable ?: false).toString(),
            "panelFactsSource" to if (panel != null) "module" else "app"
        )

        // The module pushed its own log inside the dump; the app's ring here is only this process.
        val moduleLog = moduleLogFromDump(evidenceDump)
            ?: "[app-process log; module log not present]\n" +
                runCatching { L.recentText() }.getOrElse { evidenceStatus }

        DuoReportInputs(
            generatedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date()),
            appVersion = "${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
            buildType = BuildConfig.BUILD_TYPE,
            // An id-read failure must never lose the ZIP: the manifest simply carries no id then.
            installId = runCatching { DuoPrefs.installId(context) }.getOrDefault(""),
            device = device,
            adapter = adapter,
            diagnostics = report,
            moduleLog = moduleLog,
            logcat = logs,
            diagnosticsDump = evidenceDump.takeIf { it.isNotBlank() }
                ?.let {
                    labelStaleDump(
                        it,
                        BuildConfig.VERSION_NAME,
                        dumpAt = evidenceDumpAt
                    )
                },
            screenshotPng = null,
            // The header is the one schema both the manual and the automatic report understand.
            completeness = ReportCompleteness.parseHeader(report)
        )
    } catch (t: Throwable) {
        onFailure("inputs")
        L.w("report zip: inputs: ${t.javaClass.simpleName}: ${t.message}")
        return null
    }

    try {
        writer(destination, inputs)
    } catch (t: Throwable) {
        // DuoReport.writeZip deletes its own partial file; delete here too so a seam/future writer
        // cannot leave a partial ZIP that poisons the next attempt.
        destination.delete()
        onFailure("write:${t.javaClass.simpleName}")
        L.w("report zip: write:${t.javaClass.simpleName}: ${t.message}")
        return null
    }

    // Best-effort: a prune failure must not throw away a ZIP that was written successfully.
    try {
        prune(dir, "duo-report-", 10)
        prune(dir, "duo-diagnostics-", 10)
    } catch (t: Throwable) {
        onFailure("prune")
        L.w("report zip: prune: ${t.javaClass.simpleName}: ${t.message}")
    }
    return destination
}

/**
 * Shares a report ZIP through a chooser: MIME `application/zip`, captioned for the developer, with read
 * permission granted to the chosen app.
 */
internal fun shareReportZip(context: Context, file: Uri) {
    val share = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, file)
        putExtra(Intent.EXTRA_TEXT, "Duo Status Bar report, @kvmy1")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        Intent.createChooser(share, context.getString(R.string.settings_log_share_title))
    )
}
