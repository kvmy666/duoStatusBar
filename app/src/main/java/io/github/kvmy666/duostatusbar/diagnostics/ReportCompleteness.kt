package io.github.kvmy666.duostatusbar.diagnostics

import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import io.github.kvmy666.duostatusbar.settings.ModuleHealth
import io.github.kvmy666.duostatusbar.settings.ModuleMode
import io.github.kvmy666.duostatusbar.settings.ModuleState
import io.github.kvmy666.duostatusbar.settings.SettingsHistory
import io.github.kvmy666.duostatusbar.ui.dumpVersion
import io.github.kvmy666.duostatusbar.ui.dumpVersionCode
import io.github.kvmy666.duostatusbar.ui.dumpWrittenAt
import io.github.kvmy666.duostatusbar.ui.formatTimestamp

/** How one report section ended. [MISSING] is for app-side inputs the report could not find. */
internal enum class ReportSectionState { PRESENT, EMPTY, UNREADABLE, SKIPPED, MISSING }

/** One line of the completeness header: `section=<name> state=<state> reason=<why>`. */
internal data class ReportSection(
    val name: String,
    val state: ReportSectionState,
    val reason: String
) {
    fun render(): String =
        "section=$name state=${state.name.lowercase()} reason=$reason"
}

/** A capture section as read from a [RootCapture] or parsed back out of its rendered text. */
internal data class CaptureInfo(
    val title: String,
    val state: SectionState,
    val reason: String,
    val text: String
)

/**
 * The automatic reporter's own ledger, as printed in every report. It is never personal data: consent
 * state, schedule facts and the last pulse result only.
 */
internal data class AutoReportFacts(
    val consent: String,
    /** Whether consent is effective right now (an unanswered state follows the default policy). */
    val consentEffective: Boolean,
    val onByDefault: Boolean,
    val baselineSentVersion: Int,
    val lastPulseAt: Long,
    val lastPulseResult: String,
    val lastFailure: String,
    val sendsToday: Int,
    val day: Long
)

/**
 * The one report schema shared by the manual and (later) automatic reports. Every section has a state
 * and a reason; nothing is silently absent. Capture sections keep the state/reason that
 * `RootLogs.collectSections()` produced; app-side inputs are judged here with an explicit reason.
 */
internal object ReportCompleteness {
    const val HEADER = "report completeness:"

    val REQUIRED: List<String> = listOf(
        "app environment",
        "module load",
        "module status",
        "history",
        "settings",
        "module log",
        "diagnostic dump",
        "capture route",
        "LSPosed/framework logs",
        "safe mode",
        "LSPosed enabled/scope",
        "crash records",
        "tombstones",
        "crash buffer",
        "anr records",
        "breadcrumb",
        "systemui deaths/uptime",
        "per-piece status",
        "auto report",
        // R37: System UI's own surfaces, readable even when the module never attached.
        SurfaceCapture.VIEW_TITLE,
        SurfaceCapture.WINDOWS_TITLE
    )

    private const val MODULE_LOG_MARKER =
        "=== module log (from the module, no root needed) ==="

    /**
     * The start of the module log section. The **last** marker wins, matching the app-side
     * `moduleLogFromDump`: a dump can quote an older header before the real section.
     */
    internal fun moduleLogMarkerIndex(dump: String): Int = dump.lastIndexOf(MODULE_LOG_MARKER)

    fun build(
        status: String,
        history: List<String>,
        dump: String,
        moduleLoad: String,
        capture: RootCapture? = null,
        captureText: String = "",
        captureFailure: String? = null,
        settingsPresent: Boolean = true,
        autoReport: AutoReportFacts? = null
    ): List<ReportSection> {
        val failure = captureFailure?.takeIf { it.isNotBlank() }
        val infos = captureInfos(capture, captureText).associateBy { it.title }

        fun captureSection(name: String, title: String, vararg fallbacks: String): ReportSection {
            if (failure != null) {
                return ReportSection(name, ReportSectionState.UNREADABLE, "capture failed: $failure")
            }
            val info = infos[title] ?: fallbacks.firstNotNullOfOrNull { infos[it] }
            if (info == null) {
                val why = if (capture == null && captureText.isBlank()) {
                    "no capture supplied to the report builder"
                } else {
                    "section '$title' absent from capture"
                }
                return ReportSection(name, ReportSectionState.MISSING, why)
            }
            return info.toReportSection(name)
        }

        fun routeSection(): ReportSection {
            if (failure != null) {
                return ReportSection(
                    "capture route",
                    ReportSectionState.UNREADABLE,
                    "capture failed: $failure"
                )
            }
            val info = infos["capture route"]
                ?: return ReportSection(
                    "capture route",
                    ReportSectionState.MISSING,
                    if (capture == null && captureText.isBlank()) {
                        "no capture supplied to the report builder"
                    } else {
                        "capture route absent from capture"
                    }
                )
            val fail = Regex("""captureFailure=(.+)""").find(info.text)?.groupValues?.get(1)?.trim()
            val skip = Regex("""captureSkipped=(.+)""").find(info.text)?.groupValues?.get(1)?.trim()
            return when {
                !fail.isNullOrBlank() -> ReportSection(
                    "capture route", ReportSectionState.UNREADABLE, fail
                )
                !skip.isNullOrBlank() -> ReportSection(
                    "capture route", ReportSectionState.SKIPPED, skip
                )
                info.state != SectionState.PRESENT -> info.toReportSection("capture route")
                else -> ReportSection(
                    "capture route",
                    ReportSectionState.PRESENT,
                    info.reason.ifBlank { "capture text present" }
                )
            }
        }

        fun lsposedSection(): ReportSection {
            if (failure != null) {
                return ReportSection(
                    "LSPosed/framework logs",
                    ReportSectionState.UNREADABLE,
                    "capture failed: $failure"
                )
            }
            val candidates = listOf(
                "LSPosed log files",
                "LSPosed newest modules log",
                "framework manager"
            ).mapNotNull { infos[it] }
            if (candidates.isEmpty()) {
                return ReportSection(
                    "LSPosed/framework logs",
                    ReportSectionState.MISSING,
                    if (capture == null && captureText.isBlank()) {
                        "no capture supplied to the report builder"
                    } else {
                        "no LSPosed framework section in the capture"
                    }
                )
            }
            val chosen = candidates.firstOrNull { it.state == SectionState.PRESENT }
                ?: candidates.first()
            return chosen.toReportSection("LSPosed/framework logs")
        }

        fun breadcrumbSection(): ReportSection {
            if (failure != null) {
                return ReportSection(
                    "breadcrumb", ReportSectionState.UNREADABLE, "capture failed: $failure"
                )
            }
            val root = infos["breadcrumb"]
            val app = infos["breadcrumb (app fallback)"]
            return when {
                root?.state == SectionState.PRESENT ->
                    root.toReportSection("breadcrumb")
                app?.state == SectionState.PRESENT -> ReportSection(
                    "breadcrumb",
                    ReportSectionState.PRESENT,
                    "app fallback readable" +
                        (root?.let { "; privileged ${it.state.name.lowercase()}: ${it.reason}" } ?: "")
                )
                root != null -> {
                    val reason = root.reason.ifBlank { "no breadcrumb" }
                    if (app != null && app.state == SectionState.EMPTY) {
                        ReportSection(
                            "breadcrumb",
                            SectionState.EMPTY.toReportState(),
                            "${reason}; app fallback ${app.reason.ifBlank { "empty" }}"
                        )
                    } else {
                        root.toReportSection("breadcrumb")
                    }
                }
                app != null -> app.toReportSection("breadcrumb")
                else -> ReportSection(
                    "breadcrumb",
                    ReportSectionState.MISSING,
                    if (capture == null && captureText.isBlank()) {
                        "no capture supplied to the report builder"
                    } else {
                        "breadcrumb section absent from capture"
                    }
                )
            }
        }

        val load = moduleLoad.trim()
        val loadSection = when {
            // A pending update is a readable load: the old build is running, the new one is installed.
            load.startsWith("update installed") -> ReportSection(
                "module load",
                ReportSectionState.PRESENT,
                "update pending; restart System UI to load this build"
            )
            load.startsWith("never") -> ReportSection(
                "module load",
                ReportSectionState.MISSING,
                "LSPosed has not injected the module into System UI"
            )
            load.startsWith("unknown") -> ReportSection(
                "module load",
                ReportSectionState.EMPTY,
                "module reported but no load stamp exists"
            )
            load.contains("not running now") -> ReportSection(
                "module load",
                ReportSectionState.PRESENT,
                "last load; module not running now"
            )
            load.isBlank() -> ReportSection(
                "module load", ReportSectionState.MISSING, "no load stamp or heartbeat"
            )
            else -> ReportSection(
                "module load", ReportSectionState.PRESENT, "load stamp or fresh heartbeat present"
            )
        }

        val dumpSection = if (dump.isBlank()) {
            ReportSection(
                "diagnostic dump",
                ReportSectionState.EMPTY,
                "dump absent (module never reported or old build)"
            )
        } else {
            ReportSection(
                "diagnostic dump", ReportSectionState.PRESENT, "stored module dump present"
            )
        }

        val moduleLogSection = run {
            val index = moduleLogMarkerIndex(dump)
            when {
                dump.isBlank() -> ReportSection(
                    "module log", ReportSectionState.MISSING,
                    "no diagnostic dump; module never reported"
                )
                index < 0 -> ReportSection(
                    "module log", ReportSectionState.MISSING,
                    "module log section absent from dump (old build or provider unreachable)"
                )
                dump.substring(index + MODULE_LOG_MARKER.length).trim().isEmpty() ->
                    ReportSection("module log", ReportSectionState.EMPTY, "module log section is empty")
                else -> ReportSection(
                    "module log", ReportSectionState.PRESENT, "embedded in the diagnostic dump"
                )
            }
        }

        val perPiece = if (status.isNotBlank() || dump.isNotBlank()) {
            ReportSection(
                "per-piece status", ReportSectionState.PRESENT, "parsed from status and dump"
            )
        } else {
            ReportSection(
                "per-piece status", ReportSectionState.EMPTY,
                "module never reported; see module load/mode"
            )
        }

        return listOf(
            ReportSection(
                "app environment",
                ReportSectionState.PRESENT,
                "app/device/ROM facts always readable"
            ),
            loadSection,
            if (status.isBlank()) {
                ReportSection(
                    "module status",
                    ReportSectionState.MISSING,
                    "module never reported; see module load/mode"
                )
            } else {
                ReportSection(
                    "module status", ReportSectionState.PRESENT, "reported by the module"
                )
            },
            if (history.isEmpty()) {
                ReportSection("history", ReportSectionState.EMPTY, "no status history yet")
            } else {
                ReportSection(
                    "history", ReportSectionState.PRESENT, "${history.size} stored report(s)"
                )
            },
            if (settingsPresent) {
                ReportSection(
                    "settings", ReportSectionState.PRESENT, "app settings for this orientation"
                )
            } else {
                ReportSection(
                    "settings", ReportSectionState.MISSING, "settings store could not be read"
                )
            },
            moduleLogSection,
            dumpSection,
            routeSection(),
            lsposedSection(),
            captureSection("safe mode", "safe mode"),
            captureSection(
                "LSPosed enabled/scope", "LSPosed config (enabled / scope)"
            ),
            captureSection("crash records", "crash records"),
            captureSection("tombstones", "tombstones"),
            captureSection("crash buffer", "logcat crash buffer"),
            captureSection("anr records", "anr records"),
            breadcrumbSection(),
            captureSection("systemui deaths/uptime", "systemui deaths"),
            perPiece,
            if (autoReport == null) {
                ReportSection(
                    "auto report",
                    ReportSectionState.MISSING,
                    "auto report state unavailable"
                )
            } else {
                ReportSection(
                    "auto report",
                    ReportSectionState.PRESENT,
                    "automatic reporter ledger readable"
                )
            },
            captureSection(SurfaceCapture.VIEW_TITLE, SurfaceCapture.VIEW_TITLE),
            captureSection(SurfaceCapture.WINDOWS_TITLE, SurfaceCapture.WINDOWS_TITLE)
        )
    }

    /** The `=== auto report ===` body block; [facts] null means the store could not be read. */
    fun autoReportBlock(facts: AutoReportFacts?): String = buildString {
        appendLine("=== auto report ===")
        if (facts == null) {
            appendLine("state=unavailable")
            return@buildString
        }
        appendLine("consent=${facts.consent}")
        appendLine("consentEffective=${facts.consentEffective}")
        appendLine("onByDefault=${facts.onByDefault}")
        appendLine("baselineSentVersion=${facts.baselineSentVersion}")
        appendLine("lastPulseAt=${facts.lastPulseAt}")
        appendLine("lastPulseAtText=${pulseAtText(facts.lastPulseAt)}")
        appendLine("lastPulseResult=${facts.lastPulseResult.ifBlank { "none" }}")
        appendLine("lastFailure=${facts.lastFailure.ifBlank { "none" }}")
        appendLine("sendsToday=${facts.sendsToday}")
        appendLine("day=${facts.day}")
    }.trimEnd()

    /** R24 finding 6: a readable timestamp next to the raw epoch; 0 means no pulse yet. */
    private fun pulseAtText(epochMs: Long): String =
        if (epochMs <= 0L) "none" else formatTimestamp(epochMs)

    fun render(sections: List<ReportSection>): String = buildString {
        appendLine(HEADER)
        sections.forEach { appendLine(it.render()) }
    }.trimEnd()

    /** Parses the header back into `name -> "state reason=…"` (used by the ZIP manifest). */
    fun parseHeader(report: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val pattern = Regex("""^section=(.+?) state=(\w+) reason=(.*)$""")
        for (line in report.lineSequence()) {
            val match = pattern.find(line.trim()) ?: continue
            out[match.groupValues[1]] =
                "${match.groupValues[2]} reason=${match.groupValues[3]}"
        }
        return out
    }

    /** Reads every `=== title === / state=… reason=…` block from a rendered capture. */
    fun captureSections(text: String): List<CaptureInfo> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<CaptureInfo>()
        var title: String? = null
        var state: SectionState? = null
        var reason = ""
        val body = StringBuilder()

        fun flush() {
            val name = title ?: return
            out.add(
                CaptureInfo(
                    title = name,
                    state = state ?: SectionState.EMPTY,
                    reason = reason,
                    text = body.toString().trim('\n')
                )
            )
        }

        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("=== ") && trimmed.endsWith(" ===")) {
                flush()
                body.setLength(0)
                title = trimmed.removePrefix("=== ").removeSuffix(" ===")
                state = null
                reason = ""
                continue
            }
            if (title == null) continue
            if (state == null && trimmed.startsWith("state=")) {
                val stateName = trimmed.removePrefix("state=").substringBefore(' ').trim()
                state = runCatching {
                    SectionState.valueOf(stateName.uppercase())
                }.getOrDefault(SectionState.EMPTY)
                val parsed = Regex("""reason=(.*)$""")
                    .find(trimmed)?.groupValues?.get(1).orEmpty().trim()
                reason = if (parsed == "-") "" else parsed
                continue
            }
            body.appendLine(line)
        }
        flush()
        return out
    }
}

private fun captureInfos(capture: RootCapture?, text: String): List<CaptureInfo> =
    capture?.sections?.map {
        CaptureInfo(it.title, it.state, it.reason, it.text)
    } ?: ReportCompleteness.captureSections(text)

private fun CaptureInfo.toReportSection(name: String): ReportSection =
    when (state) {
        SectionState.PRESENT -> ReportSection(
            name, ReportSectionState.PRESENT, reason.ifBlank { "readable" }
        )
        SectionState.EMPTY -> ReportSection(
            name, ReportSectionState.EMPTY, reason.ifBlank { "no output" }
        )
        SectionState.UNREADABLE -> ReportSection(
            name, ReportSectionState.UNREADABLE, reason.ifBlank { "unreadable" }
        )
        SectionState.SKIPPED -> ReportSection(
            name, ReportSectionState.SKIPPED, reason.ifBlank { "skipped" }
        )
    }

private fun SectionState.toReportState(): ReportSectionState = when (this) {
    SectionState.PRESENT -> ReportSectionState.PRESENT
    SectionState.EMPTY -> ReportSectionState.EMPTY
    SectionState.UNREADABLE -> ReportSectionState.UNREADABLE
    SectionState.SKIPPED -> ReportSectionState.SKIPPED
}

/**
 * Selects the attach line a report should present as the *current* stage, app-side only. The module's
 * dump keeps every `attach: …` line in order (frozen: the hook package stays byte-identical); this
 * picks the latest one per surface/stage, so an early `stage=settings state=retry reason=no_answer`
 * that a later attach superseded does not read as the current state (22 of 36 attached u1207 reports).
 */
internal object AttachTrace {

    private val SURFACES = setOf("home", "keyguard", "shade", "qs")

    fun stageOf(line: String): String? =
        Regex("""\bstage=(\S+)""").find(line)?.groupValues?.get(1)

    fun stateOf(line: String): String? =
        Regex("""\bstate=(\S+)""").find(line)?.groupValues?.get(1)

    fun reasonOf(line: String): String? =
        Regex("""\breason=(\S+)""").find(line)?.groupValues?.get(1)

    /** A settings connect attempt the real attach later superseded. */
    fun isSupersededSettings(line: String): Boolean =
        stageOf(line) == "settings" &&
            stateOf(line) == "retry" &&
            reasonOf(line) in setOf("no_answer", "provider_unreachable")

    /**
     * The last line per key, in latest-occurrence order. A surface key is the last underscore token
     * (`home`/`keyguard`/`shade`/`qs`); any other stage is keyed by its stage name. Lines without a
     * stage are ignored. When [attached] is true, a superseded settings retry is dropped: the attach
     * it precedes proves it is no longer the current state.
     */
    fun select(lines: List<String>, attached: Boolean): List<String> {
        val selected = LinkedHashMap<String, String>()
        for (line in lines) {
            val stage = stageOf(line) ?: continue
            val surface = stage.substringAfterLast('_')
            val key = if (surface in SURFACES) "surface:$surface" else "stage:$stage"
            // remove+put: a later line for the same key replaces the earlier one and moves to the end.
            selected.remove(key)
            selected[key] = line
        }
        if (attached) {
            selected.entries.removeAll { isSupersededSettings(it.value) }
        }
        return selected.values.toList()
    }
}

/**
 * The per-piece evidence block. It only parses facts the module already wrote (status line and the
 * diagnostic dump); it never re-runs the Rive/iOS engines. Any absent fact prints `missing:<why>`.
 */
internal object ReportFacts {

    /** Bound on how many `v3 attach:`/`v3 hide:` lines one report prints. */
    private const val MAX_V3_LINES = 12

    /** Bound on how many StageTrace stop lines and Duo host/row lines one report prints. */
    private const val MAX_ATTACH_LINES = 8
    private const val MAX_DUO_LINES = 10

    fun perPieceStatus(
        status: String,
        dump: String,
        settings: DuoSettings?,
        health: ModuleHealth?,
        lastChange: SettingsHistory.Record?,
        revision: Long,
        capture: RootCapture? = null,
        captureText: String = "",
        captureFailure: String? = null,
        formatTimestamp: (Long) -> String = { it.toString() },
        appVersion: String = "",
        dumpAt: Long = 0L,
        appCode: Int = BuildConfig.VERSION_CODE
    ): String = buildString {
        appendLine("=== per-piece status ===")

        // Report-only version identity. It is printed before the NEEDS_RESTART/stale-dump early returns
        // so a pending-update report still says whether the app and the running module share a code.
        // The live status carries `hookCode=` when the module reports its own build; older modules fall
        // back to the dump's `version: … (code N, …)` header only when that dump is from the running
        // build (appVersion, or the previous build named by a NEEDS_RESTART health row). A stale dump
        // proves nothing about the current hook, so it yields `unknown`, never a guessed match.
        val dumpBuild = dumpVersion(dump)?.trim()?.takeIf { it.isNotEmpty() }
        val statusHookCode = field(status, "hookCode")?.toIntOrNull()
        val dumpTrusted =
            dumpBuild != null &&
                (dumpBuild == appVersion ||
                    (health?.state == ModuleState.NEEDS_RESTART &&
                        health.runningVersion?.trim() == dumpBuild))
        val hookCode = statusHookCode ?: dumpVersionCode(dump).takeIf { dumpTrusted }
        val match = if (hookCode != null && hookCode == appCode) "yes" else "no"
        appendLine("versions: app=$appCode hook=${hookCode ?: "unknown"} match=$match")

        // A pending update makes every stored status/dump line evidence from the previous build. The
        // report states the one true fact and does not print per-piece `missing:` for code that has
        // not loaded yet (2.1.2 app, 2.1.1 module in the field report).
        if (health?.state == ModuleState.NEEDS_RESTART) {
            val old = health.runningVersion?.trim()?.takeIf { it.isNotEmpty() }
                ?: dumpVersion(dump)
                ?: "the previous build"
            val new = appVersion.ifBlank { "this build" }
            appendLine(
                "update pending: System UI still runs $old; app is $new; " +
                    "restart System UI or reboot to load $new"
            )
            appendLine("mode: ${health.state} (${health.mode.label})")
            appendR37Unavailable(
                status,
                "stored dump is from the previous build; restart System UI to load this build"
            )
            return@buildString
        }

        // A loaded/current module whose stored dump is from another build (the owner field case:
        // app 2.1.3, dump 2.1.1). The live status is still this run, so it is printed; nothing is taken
        // from the old dump, and the mode comes from the live owner rather than a stale health state.
        // The app version decides staleness: an unreadable update stamp leaves runningVersion null, but
        // that must not turn an old dump into current evidence.
        val runningBuild = health?.runningVersion?.trim()?.takeIf { it.isNotEmpty() }
        if (dumpBuild != null && appVersion.isNotBlank() && dumpBuild != appVersion) {
            val currentBuild = runningBuild ?: appVersion
            appendLine(liveStatusBlock(status))
            // The module's own dump stamp survives a missing/truncated embedded log; prefer it.
            val writtenAt = (dumpAt.takeIf { it > 0L } ?: dumpWrittenAt(dump))
                ?.coerceAtMost(System.currentTimeMillis())
            val written = writtenAt?.let { " written ${formatTimestamp(it)}" }
                ?: " written at an unknown time"
            appendLine(
                "dump: STALE diagnostic dump from $dumpBuild$written; per-piece facts unavailable " +
                    "(report build $currentBuild)"
            )
            appendLine("mode: ${reportedState(status, health)} (${liveMode(status, health).label})")
            appendR37Unavailable(
                status,
                "stored dump is from $dumpBuild; per-piece facts belong to that build"
            )
            return@buildString
        }

        // R41-B3: the live status and the stored dump can come from two different System UI
        // processes (a stale dump from a killed pid). Compare them before printing the per-piece
        // facts: a differing pid is stale evidence, so nothing below is taken from it.
        val statusPid = field(status, "pid")
        val dumpPid = dumpSystemUiPid(dump)
        val epochLine = epochMismatchLine(status, dump)
        if (statusPid != null && dumpPid != null && statusPid != dumpPid) {
            appendLine(liveStatusBlock(status))
            appendLine("dump: stale pid=$dumpPid current=$statusPid")
            epochLine?.let { appendLine(it) }
            appendLine("mode: ${reportedState(status, health)} (${liveMode(status, health).label})")
            appendR37Unavailable(
                status,
                "stored dump is from pid $dumpPid; current System UI pid is $statusPid"
            )
            return@buildString
        }

        val process = field(status, "process") ?: dumpField(dump, "process")
        val pid = statusPid ?: dumpField(dump, "pid")
        if (process == null && pid == null) {
            appendLine("process: missing:no module status or dump systemui line (module never reported)")
        } else {
            appendLine(
                "process: process=${process ?: "missing:not in status/dump"} " +
                    "pid=${pid ?: "missing:not in status/dump"}"
            )
        }
        epochLine?.let { appendLine(it) }

        val attached = field(status, "attached")
        val stage = field(status, "stage") ?: dumpField(dump, "stage")
        val renderer = field(status, "renderer") ?: dumpField(dump, "renderer")
        val owner = field(status, "owner")
        val root = dumpField(dump, "stageSource")
        val provider = dumpField(dump, "provider")
        appendLine(
            "duo attach: " +
                "attached=${attached ?: "missing:status absent"} " +
                "stage=${stage ?: "missing:status/dump absent"} " +
                "renderer=${renderer ?: "missing:status/dump absent"} " +
                "owner=${owner ?: "missing:status absent"} " +
                "root=${root ?: "missing:dump absent"} " +
                "provider=${provider ?: "missing:dump absent"}"
        )

        // R37: the module dump carries why the element is on Canvas, the last real freeze, the StageTrace
        // stop ledger and the Duo host/row decisions. They are read from the dump only (the app's own
        // `mode:` summary is added later); each absent fact is an explicit `missing:<why>` token.
        val rendererReason = field(status, "rendererReason") ?: dumpField(dump, "rendererReason")
        appendLine(
            "renderer reason: " + (rendererReason?.takeIf { it.isNotBlank() }
                ?: "missing:no renderer reason (not Canvas or old build)")
        )

        val freeze = dump.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("mode:") }
            ?.removePrefix("mode:")?.trim()
        appendLine(
            "mode freeze: " + (freeze?.takeIf { it.isNotBlank() }
                ?: "missing:no mode freeze line in dump (pre-freeze, off, or old build)")
        )

        val stages = dump.lineSequence().map { it.trim() }
            .filter { it.startsWith("attach: ") }
            .toList()
        val selected = AttachTrace.select(stages, attached == "true")
        if (stages.isEmpty()) {
            appendLine("attach stage: missing:no stopping stage recorded (module healthy or old build)")
        } else if (selected.isNotEmpty()) {
            selected.take(MAX_ATTACH_LINES).forEach { appendLine(it) }
            if (selected.size > MAX_ATTACH_LINES) {
                appendLine("attach stage: truncated:${selected.size - MAX_ATTACH_LINES} more line(s)")
            }
        } else if (attached == "true" && stages.any { AttachTrace.isSupersededSettings(it) }) {
            appendLine(
                "attach stage: none:attached stage=${stage ?: "?"} " +
                    "(early settings retry superseded)"
            )
        } else {
            appendLine("attach stage: missing:no stopping stage recorded (module healthy or old build)")
        }

        val duoLines = dump.lineSequence().map { it.trim() }
            .filter { it.startsWith("duo host: ") || it.startsWith("duo row: ") }
            .toList()
        if (duoLines.isEmpty()) {
            appendLine("duo row: missing:no duo host/row line in dump (Duo inactive or old build)")
        } else {
            duoLines.take(MAX_DUO_LINES).forEach { appendLine(it) }
            if (duoLines.size > MAX_DUO_LINES) {
                appendLine("duo row: truncated:${duoLines.size - MAX_DUO_LINES} more line(s)")
            }
        }
        hostTruthLines(dump).forEach { appendLine(it) }

        val bind = field(status, "riveBind")
            ?: dumpLine(dump, "rive bind:")?.removePrefix("rive bind:")?.trim()
        appendLine(
            "rive bind: " + when {
                bind.isNullOrBlank() ->
                    "missing:no Rive bind failure recorded (bound or not attempted)"
                bind.startsWith("reason=") -> bind
                else -> "reason=$bind"
            }
        )

        // v3 replaces the retired V2 timing/coverage/delivery/miss/order block. The engine's own
        // `v3 attach:` lines carry surface/creations/verdict/hide, `v3 hide:` lines carry the route
        // decision per piece, and `ios verdict:` summarises the run. Missing evidence is an explicit
        // `missing:...` token, never a blank line.
        val attaches = v3Lines(dump, "v3 attach:")
        if (attaches.isEmpty()) {
            appendLine("v3 attach: missing:no v3 attach line in dump (iOS inactive or old build)")
        } else {
            attaches.take(MAX_V3_LINES).forEach { appendLine(it) }
            if (attaches.size > MAX_V3_LINES) {
                appendLine("v3 attach: truncated:${attaches.size - MAX_V3_LINES} more line(s)")
            }
        }

        val hides = v3Lines(dump, "v3 hide:")
        if (hides.isEmpty()) {
            appendLine("v3 hide: missing:no v3 hide line in dump (iOS inactive or no replaced stock)")
        } else {
            hides.take(MAX_V3_LINES).forEach { appendLine(it) }
            if (hides.size > MAX_V3_LINES) {
                appendLine("v3 hide: truncated:${hides.size - MAX_V3_LINES} more line(s)")
            }
        }

        val verdict = dump.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("ios verdict:") }
        appendLine(
            verdict
                ?: "ios verdict: missing:no ios verdict line in dump (iOS inactive or old build)"
        )
        appendLine(visibilityLine(dump))

        appendLine(
            "mode: " + if (health != null || status.isNotBlank()) {
                "${reportedState(status, health)} (${liveMode(status, health).label})"
            } else {
                "missing:module health unavailable"
            }
        )
        appendLine("design: " + (settings?.designStyle ?: "missing:settings unavailable"))
        appendLine(
            "last settings change: " + SettingsHistory.render(lastChange, revision, formatTimestamp)
        )

        val deaths = captureInfo(capture, captureText, "systemui deaths")
        when {
            captureFailure != null -> {
                appendLine("uptime: missing:capture failed: $captureFailure")
                appendLine("systemui deaths this boot: missing:capture failed: $captureFailure")
            }
            deaths == null -> {
                appendLine("uptime: missing:capture section systemui deaths absent")
                appendLine(
                    "systemui deaths this boot: missing:capture section systemui deaths absent"
                )
            }
            deaths.state != SectionState.PRESENT -> {
                val why = "${deaths.state.name.lowercase()}: " +
                    deaths.reason.ifBlank { "no reason" }
                appendLine("uptime: missing:$why")
                appendLine("systemui deaths this boot: missing:$why")
            }
            else -> {
                val uptime = deaths.text.lineSequence().map { it.trim() }
                    .firstOrNull { it.startsWith("uptime=") }
                    ?.removePrefix("uptime=")?.trim()
                val count = deaths.text.lineSequence().map { it.trim() }
                    .firstOrNull { it.startsWith("deaths=") }
                    ?.removePrefix("deaths=")?.trim()
                appendLine(
                    "uptime: " + uptime?.takeIf { it.isNotBlank() }
                        .orEmpty().ifBlank { "missing:no uptime line in capture" }
                )
                when {
                    count.isNullOrBlank() ->
                        appendLine("systemui deaths this boot: missing:no deaths line in capture")
                    count.startsWith("unreadable:") -> appendLine(
                        "systemui deaths this boot: " +
                            "missing:${count.removePrefix("unreadable:")}"
                    )
                    // R41-B3: an unprivileged capture honestly knows the count is unknown; that is a
                    // readable fact, not a missing section.
                    count.startsWith("unknown") -> {
                        val shown = if (count.contains('(')) count else "$count(no-root)"
                        appendLine("systemui deaths this boot: deaths=$shown")
                    }
                    else -> appendLine("systemui deaths this boot: deaths=$count")
                }
            }
        }
    }
}

/**
 * The two live facts lines for a stale-dump report. Only the status is read, so no fact here comes from
 * the previous build's dump; a field the status does not carry says `unknown`, never `missing:`.
 */
private fun liveStatusBlock(status: String): String {
    val process = field(status, "process") ?: "unknown"
    val pid = field(status, "pid") ?: "unknown"
    val attached = field(status, "attached") ?: "unknown"
    val stage = field(status, "stage") ?: "unknown"
    val renderer = field(status, "renderer") ?: "unknown"
    val owner = field(status, "owner") ?: "unknown"
    return "process: process=$process pid=$pid\n" +
        "duo attach: attached=$attached stage=$stage renderer=$renderer owner=$owner"
}

/**
 * The four R37 facts for a report path that cannot read them from a trusted dump (pending update or a
 * stale dump). The live status still names the owner and the Canvas reason; the freeze request and the
 * per-piece ledger are named absent with [why] instead of being silently dropped.
 */
private fun StringBuilder.appendR37Unavailable(status: String, why: String) {
    val owner = field(status, "owner") ?: "unknown"
    val pending = field(status, "modePending")
    val reason = field(status, "rendererReason")
    appendLine("renderer reason: " + (reason ?: "missing:no renderer reason in live status"))
    appendLine(
        "mode freeze: frozen=$owner" +
            (if (pending != null) " requested=$pending" else "") +
            " (live status)"
    )
    appendLine("attach stage: missing:$why")
    appendLine("duo row: missing:$why")
}

/**
 * The state printed next to the live owner. A non-blank status proves the module runs; the heartbeat
 * states (NEVER_LOADED/NOT_REPORTING) and an unreadable health describe the channel, not that status,
 * so they must not contradict it in the same report. Otherwise the health state stands.
 */
private fun reportedState(status: String, health: ModuleHealth?): ModuleState =
    if (status.isNotBlank() &&
        (health?.state == null ||
            health.state == ModuleState.NEVER_LOADED ||
            health.state == ModuleState.NOT_REPORTING)
    ) {
        ModuleState.OK
    } else {
        health?.state ?: ModuleState.OK
    }

/** The live owner from the status line, falling back to the configured mode when it is absent. */
private fun liveMode(status: String, health: ModuleHealth?): ModuleMode =
    when (field(status, "owner")) {
        "duo" -> ModuleMode.DUO
        "ios" -> ModuleMode.IOS
        "none" -> ModuleMode.OFF
        else -> health?.mode ?: ModuleMode.OFF
    }

private fun field(line: String, key: String): String? =
    Regex("""(?:^|[\s·])${Regex.escape(key)}=([^\s·]+)""")
        .find(line)?.groupValues?.get(1)

private fun dumpSystemUiPid(dump: String): String? {
    val lines = dump.lineSequence().map { it.trim() }.toList()
    val preferred = lines.firstOrNull {
        it.startsWith("uid=") && it.contains("process=com.android.systemui")
    } ?: lines.firstOrNull { it.contains("process=com.android.systemui") }
    return preferred?.let { Regex("""\bpid=(\d+)""").find(it)?.groupValues?.get(1) }
}

/** One `epoch:` line only when both revisions are present and differ; absent means no claim. */
private fun epochMismatchLine(status: String, dump: String): String? {
    val statusRev = field(status, "rev")?.takeIf { it.isNotEmpty() } ?: return null
    val dumpRev = dumpSettingsRev(dump) ?: return null
    if (statusRev == dumpRev) return null
    return "epoch: statusRev=$statusRev dumpRev=$dumpRev mismatch=yes"
}

/** The settings block's `rev=…` (the line after `settings: enabled=…`), never a log timestamp. */
private fun dumpSettingsRev(dump: String): String? {
    val lines = dump.lineSequence().map { it.trim() }.toList()
    val start = lines.indexOfFirst { it.startsWith("settings: enabled=") }
    if (start < 0) return null
    for (index in start until minOf(start + 4, lines.size)) {
        Regex("""\brev=(\d+)""").find(lines[index])?.groupValues?.get(1)?.let { return it }
    }
    return null
}

/**
 * R41-B3: the dump can write the same v3 fact many times (75 repeats in the field). Deduplicate by
 * the payload after the marker so one report line survives per distinct fact, and never print
 * `missing` while a real line exists.
 */
private fun v3Lines(dump: String, marker: String): List<String> {
    val seen = LinkedHashSet<String>()
    val out = ArrayList<String>()
    for (raw in dump.lineSequence()) {
        val line = raw.trim()
        val at = line.indexOf(marker)
        if (at < 0) continue
        val payload = line.substring(at + marker.length).trim()
        if (seen.add(payload)) out.add(line)
    }
    return out
}

/**
 * R41-B3: `duo host:` names the discovery candidate while `duo row:` names the live host. When they
 * disagree for one surface the report says so once instead of printing two lines that look like the
 * same fact.
 */
private fun hostTruthLines(dump: String): List<String> {
    val discovery = LinkedHashMap<String, String>()
    val live = HashMap<String, String>()
    for (raw in dump.lineSequence()) {
        val line = raw.trim()
        when {
            line.startsWith("duo host: ") -> {
                val surface = Regex("""\bstage=duo_host_(\w+)""")
                    .find(line)?.groupValues?.get(1) ?: continue
                val candidate = Regex("""\bcandidate=(\S+)""")
                    .find(line)?.groupValues?.get(1)?.takeIf { it != "-" } ?: continue
                discovery.putIfAbsent(surface, candidate)
            }
            line.startsWith("duo row: ") -> {
                val surface = Regex("""\bsurface=(\S+)""")
                    .find(line)?.groupValues?.get(1) ?: continue
                val host = Regex("""\bhost=(\S+)""")
                    .find(line)?.groupValues?.get(1)?.takeIf { it != "-" } ?: continue
                live[surface] = host
            }
        }
    }
    return discovery.entries.mapNotNull { (surface, candidate) ->
        val host = live[surface] ?: return@mapNotNull null
        if (host == candidate) return@mapNotNull null
        "duo host truth: surface=$surface discovery=$candidate live=$host state=stale_discovery"
    }.take(4)
}

/**
 * R41-B3: the new surface-fact line is the only visibility vocabulary. An old dump has none, so the
 * report says so instead of deriving visibility from `ios verdict`.
 */
private fun visibilityLine(dump: String): String {
    val verdicts = LinkedHashMap<String, String>()
    for (raw in dump.lineSequence()) {
        val line = raw.trim()
        if (!line.startsWith("surface: surface=")) continue
        val surface = Regex("""\bsurface=(\S+)""").find(line)?.groupValues?.get(1) ?: continue
        val verdict = Regex("""\bverdict=(\S+)""").find(line)?.groupValues?.get(1) ?: continue
        verdicts[surface] = verdict
    }
    if (verdicts.isEmpty()) return "visibility: unknown:no surface facts (old build)"
    val names = listOf("home", "keyguard", "shade", "qs")
    return "visibility: " + names.joinToString(",") { "$it=${verdicts[it] ?: "unknown"}" }
}

private fun dumpField(dump: String, key: String): String? =
    dump.lineSequence().map { it.trim() }
        .firstNotNullOfOrNull { field(it, key) }

private fun dumpLine(dump: String, prefix: String): String? =
    dump.lineSequence().map { it.trim() }.firstOrNull { it.startsWith(prefix) }

private fun captureInfo(
    capture: RootCapture?,
    text: String,
    title: String
): CaptureInfo? =
    capture?.sections?.firstOrNull { it.title == title }?.let {
        CaptureInfo(it.title, it.state, it.reason, it.text)
    } ?: ReportCompleteness.captureSections(text).firstOrNull { it.title == title }
