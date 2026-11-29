package io.github.kvmy666.duostatusbar.settings

/**
 * R24 addendum A: which evidence counts as "this build really ran in System UI".
 *
 * A baseline or a problem report is only allowed when the module is loaded and reporting **and**
 * neither the running module nor its stored dump describes a previous build. A pending restart, a
 * module that never loaded and a module that cannot report are all "not current" and must wait for a
 * boot, an app open, a package replace or the periodic pulse. [ModuleState.NOT_REPORTING] is not
 * current evidence either: the channel that would prove this build is the one that is broken.
 */
internal object AutoReportEligibility {

    /** The states that prove the module is loaded and reporting for some configured mode. */
    private val reportingStates = setOf(
        ModuleState.OK,
        ModuleState.IOS_ACTIVE,
        ModuleState.IOS_UNSUPPORTED
    )

    /**
     * R24 finding 1: a loaded, reporting module is asked for a fresh snapshot before its evidence is
     * classified. The four non-reporting states and an unreadable health cannot answer, so asking
     * would only make the pulse wait for a process that cannot write.
     */
    fun shouldRefresh(health: ModuleHealth?): Boolean =
        health != null && health.state in reportingStates

    fun freshnessFor(
        health: ModuleHealth?,
        dumpBuild: String?,
        currentVersion: String
    ): BaselineFreshness {
        if (health == null) return BaselineFreshness.UNKNOWN
        if (health.state == ModuleState.NEVER_LOADED) return BaselineFreshness.NOT_LOADED
        val runningBuild = health.runningVersion?.trim()?.takeIf { it.isNotEmpty() }
        val dump = dumpBuild?.trim()?.takeIf { it.isNotEmpty() }
        val runsPreviousBuild = health.state == ModuleState.NEEDS_RESTART ||
            (runningBuild != null && runningBuild != currentVersion) ||
            (dump != null && dump != currentVersion)
        return when {
            runsPreviousBuild -> BaselineFreshness.STALE
            health.state in reportingStates -> BaselineFreshness.FRESH
            else -> BaselineFreshness.UNKNOWN
        }
    }

    /**
     * R24 addendum B: whether the snapshot really carries this build's status and diagnostic dump.
     * A blank status/dump, a dump written by another build, a dead run's leftovers or a pending
     * restart all make the report thin, so it must not be sent.
     */
    fun evidenceComplete(
        evidenceLive: Boolean,
        status: String,
        dump: String,
        dumpBuild: String?,
        currentVersion: String,
        updatePending: Boolean
    ): Boolean {
        val build = dumpBuild?.trim()?.takeIf { it.isNotEmpty() }
        // R24 finding 2: a dump with no version header is not proof of this build. Only an explicit
        // current-build header makes the report complete.
        return evidenceLive &&
            status.isNotBlank() &&
            dump.isNotBlank() &&
            build != null &&
            build == currentVersion &&
            !updatePending
    }

    /**
     * R24 finding 4: the token a thin pulse stores as its failure detail. It names why the evidence is
     * thin, and appends the class of the health/snapshot read that failed when one did.
     */
    fun deferDetail(
        freshness: BaselineFreshness,
        evidenceComplete: Boolean,
        failure: String?,
        cause: String = ""
    ): String {
        if (evidenceComplete) return ""
        val base = when (freshness) {
            BaselineFreshness.NOT_LOADED -> "evidence-thin:not-loaded"
            BaselineFreshness.STALE -> "evidence-thin:stale"
            BaselineFreshness.UNKNOWN -> "evidence-thin:unknown"
            BaselineFreshness.FRESH -> {
                val specific = cause.trim()
                if (specific.isEmpty()) "evidence-thin:fresh-no-dump"
                else "evidence-thin:fresh-$specific"
            }
        }
        val errorClass = failure?.trim()?.takeIf { it.isNotEmpty() }
        return if (errorClass == null) base else "$base:$errorClass"
    }

    /**
     * R24 finding 3: a FRESH-but-thin snapshot is re-checked only when the pulse actually owes work. A
     * fresh thin pulse with neither an unpaid baseline nor a queued problem must not chain a 2 h
     * re-check forever.
     */
    fun shouldRecheckBaseline(
        freshness: BaselineFreshness,
        owesBaseline: Boolean,
        hasPending: Boolean
    ): Boolean =
        freshness == BaselineFreshness.FRESH && (owesBaseline || hasPending)
}
