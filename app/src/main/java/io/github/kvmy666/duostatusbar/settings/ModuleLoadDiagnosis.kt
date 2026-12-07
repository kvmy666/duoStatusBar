package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import android.os.Build
import io.github.kvmy666.duostatusbar.RootLogs
import io.github.kvmy666.duostatusbar.diagnostics.RootCapture
import io.github.kvmy666.duostatusbar.diagnostics.SectionState
import io.github.kvmy666.duostatusbar.ui.installedLsposedManager

/**
 * Why LSPosed never injected the module, as far as the app can prove it without guessing.
 *
 * The inputs are the two facts a never-loaded report can still obtain: whether the LSPosed manager
 * package is visible to the phone, and what LSPosed's own `modules_config.db` said about Duo (enabled
 * and the scope list), which the privileged capture reads when it can. When neither is readable the
 * answer stays [LoadCause.ENABLE_OR_SCOPE_UNKNOWN] instead of blaming the wrong step.
 */
internal enum class LoadCause {
    /** The module is not in the never-loaded state, or there is nothing to explain. */
    NOT_NEEDED,

    /** The LSPosed manager app is not installed (or not visible), so nothing can inject the module. */
    LSPOSED_MISSING,

    /** LSPosed is present and read Duo's row, but the module is switched off there. */
    NOT_ENABLED,

    /** Duo is enabled, but `com.android.systemui` is not in its scope list. */
    NOT_SCOPED,

    /** Enabled and scoped, yet the module never reported: the running System UI predates the change. */
    SCOPED_BUT_NOT_LOADED,

    /** The manager is present but its enabled/scope answer could not be read, so both are possible. */
    ENABLE_OR_SCOPE_UNKNOWN
}

/**
 * The diagnosis plus the two facts the report header states next to it. [reportCannotReadFrameworkLogs]
 * is true when this report had no root/Shizuku route, so it also has no LSPosed or framework logs to
 * back the conclusion. It is guidance only: it never triggers an automatic report.
 */
internal data class LoadDiagnosis(
    val cause: LoadCause,
    val lsposedInstalled: Boolean?,
    val reportCannotReadFrameworkLogs: Boolean
) {
    /** The `likely cause:` wording for the report, or null when there is nothing to explain. */
    fun reportCause(): String? = when (cause) {
        LoadCause.NOT_NEEDED -> null
        LoadCause.LSPOSED_MISSING ->
            "LSPosed not detected: its manager app is not installed or not visible."
        LoadCause.NOT_ENABLED -> "Duo Status Bar is not enabled in LSPosed."
        LoadCause.NOT_SCOPED -> "System UI is not in Duo Status Bar's LSPosed scope."
        LoadCause.SCOPED_BUT_NOT_LOADED ->
            "LSPosed has Duo enabled and System UI in scope, but the module did not load."
        LoadCause.ENABLE_OR_SCOPE_UNKNOWN ->
            "The module is not enabled in LSPosed, or System UI is not in its scope."
    }

    /** The `next step:` wording for the report, or null when there is nothing to fix. */
    fun reportStep(): String? = when (cause) {
        LoadCause.NOT_NEEDED -> null
        LoadCause.LSPOSED_MISSING ->
            "Install LSPosed (Zygisk) and reboot. If it is already installed, make its manager app " +
                "visible to Duo."
        LoadCause.NOT_ENABLED -> "Enable Duo Status Bar in LSPosed, then restart System UI."
        LoadCause.NOT_SCOPED ->
            "Add System UI to Duo Status Bar's scope in LSPosed, then restart System UI."
        LoadCause.SCOPED_BUT_NOT_LOADED -> "Restart System UI or reboot your phone."
        LoadCause.ENABLE_OR_SCOPE_UNKNOWN ->
            "In LSPosed, enable Duo Status Bar and add System UI to its scope, then restart System UI."
    }
}

internal object ModuleLoadDiagnosis {

    const val LSPOSED_PACKAGE = "org.lsposed.manager"

    /** The capture's own section title; the report parser writes the same string. */
    const val SCOPE_SECTION = "LSPosed config (enabled / scope)"

    private const val ROUTE_SECTION = "capture route"

    /**
     * The privileged evidence a "root/Shizuku is missing" note is about. Breadcrumbs, crash records,
     * tombstones and the crash buffer are deliberately absent: they can be unreadable on a healthy
     * capture and must not claim the framework logs were unreadable.
     */
    private val FRAMEWORK_SECTIONS = setOf(
        "LSPosed/framework logs",
        "LSPosed log files",
        "LSPosed newest modules log",
        "framework manager",
        SCOPE_SECTION
    )

    private const val SYSTEM_UI = "com.android.systemui"

    /**
     * Pure rule, so every cause is unit-tested without a device. The order is deliberate: the state
     * gate first, then "no LSPosed at all", then the config query; anything unreadable falls through to
     * the combined hint rather than inventing "not enabled".
     */
    fun diagnose(
        state: ModuleState,
        lsposedInstalled: Boolean?,
        scope: RootLogs.ModuleScope?,
        reportCannotReadFrameworkLogs: Boolean
    ): LoadDiagnosis {
        val knownScope = knownScope(scope)
        val cause = when {
            state != ModuleState.NEVER_LOADED -> LoadCause.NOT_NEEDED
            lsposedInstalled == false -> LoadCause.LSPOSED_MISSING
            scope != null && scope.queried && scope.enabled == false -> LoadCause.NOT_ENABLED
            knownScope != null && !knownScope.contains(SYSTEM_UI, ignoreCase = true) ->
                LoadCause.NOT_SCOPED
            knownScope != null && knownScope.contains(SYSTEM_UI, ignoreCase = true) ->
                LoadCause.SCOPED_BUT_NOT_LOADED
            else -> LoadCause.ENABLE_OR_SCOPE_UNKNOWN
        }
        return LoadDiagnosis(cause, lsposedInstalled, reportCannotReadFrameworkLogs)
    }

    /**
     * Reads the two facts from the phone and an optional capture. Every Android call is guarded: a
     * PackageManager or Shizuku failure becomes "unknown", never an exception on the settings screen.
     */
    fun of(
        context: Context,
        health: ModuleHealth?,
        capture: RootCapture? = null,
        captureFailure: String? = null
    ): LoadDiagnosis {
        val section = capture?.sections?.firstOrNull {
            it.title == SCOPE_SECTION && it.state == SectionState.PRESENT
        }
        val scope = section?.let { runCatching { RootLogs.parseModuleScope(it.text) }.getOrNull() }
        val managerVisible = runCatching {
            context.packageManager.getApplicationInfo(LSPOSED_PACKAGE, 0)
        }.getOrNull()
        val lsposedInstalled = when {
            managerVisible != null -> true
            // A queried config proves LSPosed's data exists even if the manager package is hidden from
            // the app; never guess a second manager package id.
            scope?.queried == true -> true
            else -> false
        }
        val cannotRead = reportCannotReadFrameworkLogs(context, capture, captureFailure)
        val state = health?.state ?: return LoadDiagnosis(
            LoadCause.NOT_NEEDED,
            lsposedInstalled,
            cannotRead
        )
        return diagnose(state, lsposedInstalled, scope, cannotRead)
    }

    /** A readable scope value: present, non-blank, and not the parser's `unknown` placeholder. */
    private fun knownScope(scope: RootLogs.ModuleScope?): String? {
        if (scope == null || !scope.queried || scope.enabled != true) return null
        return scope.scope?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("unknown", ignoreCase = true)
        }
    }

    /**
     * Pure rule: with no capture, a recorded failure means the privileged route could not run. With a
     * capture, the capture object itself proves the attempt succeeded, so [captureFailure] is ignored:
     * it also carries unrelated collector failures (snapshot/health/module-log) that say nothing about
     * the framework logs. Only the capture's own route and framework-evidence sections decide then.
     * Breadcrumbs, crash records, tombstones and the crash buffer never count.
     */
    internal fun reportCannotReadFrameworkLogs(
        capture: RootCapture?,
        captureFailure: String?
    ): Boolean {
        if (capture == null) return !captureFailure.isNullOrBlank()
        // The capture's own `capture route` section carries the failure/skip reason in its text;
        // RootCapture.route is only the probe detail. Check the section state, both texts, then the
        // framework sections themselves.
        val route = capture.sections.firstOrNull { it.title == ROUTE_SECTION }
        if (route != null &&
            (route.state == SectionState.SKIPPED || route.state == SectionState.UNREADABLE)
        ) {
            return true
        }
        val routeText = route?.text ?: ""
        if (routeText.contains("captureFailure=") || routeText.contains("captureSkipped=")) {
            return true
        }
        if (capture.route.contains("captureFailure=") ||
            capture.route.contains("captureSkipped=")
        ) {
            return true
        }
        return capture.sections.any {
            it.title in FRAMEWORK_SECTIONS &&
                (it.state == SectionState.SKIPPED || it.state == SectionState.UNREADABLE)
        }
    }

    /**
     * The capability flag for [of]. A structured capture (or a recorded failure) uses the pure rule;
     * the health card, which has no capture yet, falls back to whether root/Shizuku is even granted.
     * The module's own log needs no privilege and is not covered by this flag.
     */
    private fun reportCannotReadFrameworkLogs(
        context: Context,
        capture: RootCapture?,
        captureFailure: String?
    ): Boolean {
        if (capture != null || !captureFailure.isNullOrBlank()) {
            return reportCannotReadFrameworkLogs(capture, captureFailure)
        }
        val root = runCatching { DuoPrefs.rootAllowed(context) }.getOrDefault(false)
        if (root) return false
        val shizuku = runCatching {
            StockIconHider.isShizukuRunning() && StockIconHider.isPermissionGranted()
        }.getOrDefault(false)
        return !shizuku
    }
}

/**
 * The single app-side line that explains a module which never loaded (logging-upgrade §4).
 *
 * It is diagnostic only: it reads the same [ModuleLoadDiagnosis] facts the health card uses, adds the
 * capture's safe-mode/scope words and the load stamp age, and never changes System UI behaviour. Every
 * value is a single token with a fixed vocabulary; no package id beyond the framework names is printed.
 * [of] is guarded and returns a factual line even when a read throws, so the report always carries it.
 *
 * Positive load proof is the stored stamp (the caller's [of] `moduleLoadAt`, or `health.loadedAt` that
 * [ModuleHealthCheck] just read), a fresh heartbeat, or a non-blank live status. Field fact (u1207,
 * 50/51 reports): trusting only the caller's `moduleLoadAt` printed `loaded=no … reason=none` while the
 * module was demonstrably drawing, because the auto-report path passes 0 and ignores `health.loadedAt`.
 */
internal object ModuleLoadReport {

    private const val SYSTEM_UI = "com.android.systemui"
    private const val STALE_HEARTBEAT_MS = 90_000L
    private val SAFE_MODE_WORDS = listOf("yes", "enabled", "true")

    /** The whole line for a report, read from the phone and an optional capture. Never throws. */
    fun of(
        context: Context,
        health: ModuleHealth?,
        capture: RootCapture?,
        captureText: String,
        captureFailure: String?,
        moduleLoadAt: Long,
        heartbeatAt: Long,
        now: Long = System.currentTimeMillis(),
        status: String = ""
    ): String = try {
        val sdk = Build.VERSION.SDK_INT
        val diagnosis = runCatching {
            ModuleLoadDiagnosis.of(context, health, capture, captureFailure)
        }.getOrNull()
        val scope = runCatching { scopeOf(capture) }.getOrNull()
        val safeMode = runCatching { safeModeOf(capture, captureText) }.getOrDefault(false)
        // Positive load proof: the stored stamp (the caller's value or the health read), a fresh
        // heartbeat, or a non-blank live status. The caller's `moduleLoadAt` is 0 on the auto-report
        // path, so it alone cannot prove a load; `health.loadedAt` is the stamp ModuleHealthCheck read.
        val stamp = maxOf(moduleLoadAt, health?.loadedAt ?: 0L)
        val freshHeartbeat = heartbeatAt > 0L &&
            (now <= 0L || now - heartbeatAt <= STALE_HEARTBEAT_MS)
        val loadProof = stamp > 0L || freshHeartbeat || status.isNotBlank()
        val proofAt = when {
            stamp > 0L -> stamp
            freshHeartbeat -> heartbeatAt
            else -> 0L
        }
        val frameworkToken = framework(
            diagnosis?.lsposedInstalled,
            captureText,
            loadProof,
            installedFork = runCatching { installedLsposedManager(context)?.fork }.getOrNull()
        )
        format(
            loadedAt = proofAt,
            heartbeatAt = heartbeatAt,
            now = now,
            sdk = sdk,
            lsposedInstalled = diagnosis?.lsposedInstalled,
            scope = scope,
            framework = frameworkToken,
            safeMode = safeMode,
            cause = diagnosis?.cause ?: LoadCause.ENABLE_OR_SCOPE_UNKNOWN,
            loadProof = loadProof,
            healthKnown = health != null
        )
    } catch (_: Throwable) {
        // A health read that throws can still carry `health.loadedAt`, and a fresh heartbeat is
        // proof too. Recompute with no throwing calls so the fallback line does not repeat the
        // field false negative.
        val stamp = maxOf(moduleLoadAt, health?.loadedAt ?: 0L)
        val fresh = heartbeatAt > 0L && (now <= 0L || now - heartbeatAt <= STALE_HEARTBEAT_MS)
        val loaded = stamp > 0L || fresh || status.isNotBlank()
        render(
            loaded = loaded,
            stampAge = "-",
            scopeState = "unknown",
            framework = "unknown",
            sdk = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0),
            reason = if (loaded) "none" else "unknown"
        )
    }

    /** Pure formatter, so the exact line is unit-tested without a phone. */
    fun format(
        loadedAt: Long,
        heartbeatAt: Long,
        now: Long,
        sdk: Int,
        lsposedInstalled: Boolean?,
        scope: RootLogs.ModuleScope?,
        framework: String,
        safeMode: Boolean?,
        cause: LoadCause,
        loadProof: Boolean = false,
        healthKnown: Boolean = true
    ): String {
        val loaded = loadedAt > 0L || loadProof
        val stampAge = if (loadedAt > 0L) (now - loadedAt).coerceAtLeast(0L).toString() else "-"
        val reasonToken = when {
            loaded -> "none"
            // No health read at all: keep the legacy no_load_stamp/stale_stamp wording, but only
            // after `loadProof` was found false. A proof would already have set `loaded = true`.
            !healthKnown -> if (loadedAt <= 0L) "no_load_stamp" else "stale_stamp"
            else -> reason(cause, loadedAt, heartbeatAt, now, safeMode)
        }
        return render(
            loaded = loaded,
            stampAge = stampAge,
            scopeState = scopeState(scope),
            framework = framework,
            sdk = sdk,
            reason = reasonToken
        )
    }

    /**
     * The installed fork table wins for the report token, so a Vector bench says `vector` instead of
     * `unknown`. Without a table hit, the manager visibility and then the capture's loader word decide,
     * exactly as before. This is report text only: the load diagnosis decisions stay unchanged.
     */
    fun framework(
        lsposedInstalled: Boolean?,
        captureText: String,
        loaded: Boolean,
        installedFork: String? = null
    ): String {
        if (installedFork == "vector") return "vector"
        if (installedFork == "lsposed" || lsposedInstalled == true) return "lsposed"
        val lower = captureText.lowercase()
        if (lower.contains("lspatch")) return "lspatch"
        if (lower.contains("vector")) return "vector"
        return if (loaded) "other" else "unknown"
    }

    /** `present` only when a queried, enabled row names System UI; `missing` when it names another app. */
    fun scopeState(scope: RootLogs.ModuleScope?): String {
        if (scope == null || !scope.queried || scope.enabled != true) return "unknown"
        val value = scope.scope?.trim().orEmpty()
        if (value.isEmpty() || value.equals("unknown", ignoreCase = true)) return "unknown"
        return if (value.contains(SYSTEM_UI, ignoreCase = true)) "present" else "missing"
    }

    /** The closed-set reason token. A loaded module is always `none`. */
    fun reason(
        cause: LoadCause,
        loadedAt: Long,
        heartbeatAt: Long,
        now: Long,
        safeMode: Boolean?
    ): String {
        if (loadedAt > 0L) return "none"
        if (safeMode == true) return "safe_mode"
        return when (cause) {
            // A non-loaded NOT_NEEDED used to print `reason=none`, which read as "nothing wrong"
            // beside `loaded=no`. Report the honest stamp/heartbeat state instead.
            LoadCause.NOT_NEEDED ->
                if (heartbeatAt <= 0L) "no_load_stamp" else "stale_stamp"
            LoadCause.LSPOSED_MISSING -> "framework_unsupported"
            LoadCause.NOT_ENABLED -> "user_disabled"
            LoadCause.NOT_SCOPED -> "scope_missing"
            LoadCause.SCOPED_BUT_NOT_LOADED -> when {
                heartbeatAt <= 0L || now - heartbeatAt > STALE_HEARTBEAT_MS -> "stale_stamp"
                loadedAt <= 0L -> "no_load_stamp"
                else -> "unknown"
            }
            LoadCause.ENABLE_OR_SCOPE_UNKNOWN -> "unknown"
        }
    }

    private fun render(
        loaded: Boolean,
        stampAge: String,
        scopeState: String,
        framework: String,
        sdk: Int,
        reason: String
    ): String = "module load diagnosis: loaded=${if (loaded) "yes" else "no"} " +
        "stampAgeMs=$stampAge scope=$scopeState " +
        "framework=${framework.ifBlank { "unknown" }} android=$sdk reason=$reason"

    private fun scopeOf(capture: RootCapture?): RootLogs.ModuleScope? {
        val section = capture?.sections?.firstOrNull {
            it.title == ModuleLoadDiagnosis.SCOPE_SECTION && it.state == SectionState.PRESENT
        } ?: return null
        return runCatching { RootLogs.parseModuleScope(section.text) }.getOrNull()
    }

    private fun safeModeOf(capture: RootCapture?, captureText: String): Boolean {
        val sectionSaysYes = capture?.sections?.any { section ->
            section.title.contains("safe mode", ignoreCase = true) &&
                SAFE_MODE_WORDS.any { section.text.contains(it, ignoreCase = true) }
        } == true
        if (sectionSaysYes) return true
        val line = captureText.lineSequence().firstOrNull {
            it.contains("safe mode", ignoreCase = true)
        } ?: return false
        return SAFE_MODE_WORDS.any { line.contains(it, ignoreCase = true) }
    }
}
