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
        ModuleState.DISABLED,
        ModuleState.IOS_ACTIVE,
        ModuleState.IOS_UNSUPPORTED
    )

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
        return evidenceLive &&
            status.isNotBlank() &&
            dump.isNotBlank() &&
            (build == null || build == currentVersion) &&
            !updatePending
    }
}
