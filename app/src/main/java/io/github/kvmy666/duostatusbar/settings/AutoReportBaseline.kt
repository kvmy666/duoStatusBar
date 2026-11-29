package io.github.kvmy666.duostatusbar.settings

/** How current the module evidence is for a baseline report. */
internal enum class BaselineFreshness { FRESH, STALE, NOT_LOADED }

/** The installed app build a baseline must describe. [appUpdatedAt] is PackageInfo.lastUpdateTime. */
internal data class BaselineTarget(val versionCode: Int, val appUpdatedAt: Long)

internal enum class BaselineDisposition { NONE, SEND, DEFER }

/**
 * Decides whether this pulse owes a baseline and whether its evidence describes the running build.
 * A stale module defers until 48 h after the APK update; after that the pending restart is itself
 * evidence and the report is sent with a note. A module that never loaded is not deferred: that is
 * exactly the evidence we lack. No target (tests) and an already-stamped version mean no baseline.
 */
internal object BaselineGate {
    const val RECHECK_MS = 2L * 60L * 60L * 1000L
    const val MAX_STALE_MS = 48L * 60L * 60L * 1000L

    fun decide(
        consent: ConsentState,
        baselineSentVersion: Int,
        target: BaselineTarget?,
        freshness: BaselineFreshness,
        now: Long
    ): BaselineDisposition {
        if (!ConsentGate.enabled(consent)) return BaselineDisposition.NONE
        if (target == null || baselineSentVersion == target.versionCode) return BaselineDisposition.NONE
        if (freshness != BaselineFreshness.STALE) return BaselineDisposition.SEND
        if (target.appUpdatedAt <= 0L) return BaselineDisposition.SEND
        return if (now - target.appUpdatedAt >= MAX_STALE_MS) {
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
        firstPulseDone: Boolean
    ): Boolean = ConsentGate.enabled(consent) &&
        firstPulseDone &&
        baselineSentVersion != currentVersionCode
}
