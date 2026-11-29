package io.github.kvmy666.duostatusbar.settings

/** How current the module evidence is for a baseline report. */
internal enum class BaselineFreshness { FRESH, STALE, NOT_LOADED, UNKNOWN }

/** The installed app build a baseline must describe. [appUpdatedAt] is PackageInfo.lastUpdateTime. */
internal data class BaselineTarget(val versionCode: Int, val appUpdatedAt: Long)

internal enum class BaselineDisposition { NONE, SEND, DEFER }

/**
 * Decides whether this pulse owes a baseline and whether its evidence describes the running build.
 * A FRESH or NOT_LOADED module sends immediately: a module that never loaded is exactly the evidence
 * we lack. A STALE or UNKNOWN module waits until its evidence describes the running build. The wait is
 * always bounded by 48 h: a known lastUpdateTime bounds it directly, and an unknown or future
 * lastUpdateTime falls back to the persisted first-deferral time [deferSince], so the report is sent
 * after 48 h with the pending restart as its evidence. No target (tests) and an already-stamped
 * version mean no baseline.
 */
internal object BaselineGate {
    const val RECHECK_MS = 2L * 60L * 60L * 1000L
    const val MAX_STALE_MS = 48L * 60L * 60L * 1000L

    fun decide(
        consent: ConsentState,
        baselineSentVersion: Int,
        target: BaselineTarget?,
        freshness: BaselineFreshness,
        now: Long,
        deferSince: Long = 0L,
        deferVersion: Int = 0,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ): BaselineDisposition {
        if (!ConsentGate.enabled(consent, onByDefault)) return BaselineDisposition.NONE
        if (target == null || baselineSentVersion == target.versionCode) return BaselineDisposition.NONE
        if (freshness == BaselineFreshness.FRESH || freshness == BaselineFreshness.NOT_LOADED) {
            return BaselineDisposition.SEND
        }
        val sameDefer = deferVersion == target.versionCode && deferSince > 0L
        val since = when {
            target.appUpdatedAt > 0L && now >= target.appUpdatedAt -> target.appUpdatedAt
            sameDefer && now >= deferSince -> deferSince
            else -> null
        }
        return if (since != null && now - since >= MAX_STALE_MS) {
            BaselineDisposition.SEND
        } else {
            BaselineDisposition.DEFER
        }
    }
}

/**
 * The schedule rule. The first pulse already carries the baseline, so it is not queued alongside it;
 * after the first pulse a consented install with a different versionCode queues one baseline.
 */
internal object BaselineSchedule {
    fun shouldEnqueue(
        consent: ConsentState,
        baselineSentVersion: Int,
        currentVersionCode: Int,
        firstPulseDone: Boolean,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ): Boolean = ConsentGate.enabled(consent, onByDefault) &&
        firstPulseDone &&
        baselineSentVersion != currentVersionCode
}
