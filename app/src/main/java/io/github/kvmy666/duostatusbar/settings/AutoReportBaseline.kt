package io.github.kvmy666.duostatusbar.settings

/** How current the module evidence is for a baseline report. */
internal enum class BaselineFreshness { FRESH, STALE, NOT_LOADED, UNKNOWN }

/** The installed app build a baseline must describe. [appUpdatedAt] is PackageInfo.lastUpdateTime. */
internal data class BaselineTarget(val versionCode: Int, val appUpdatedAt: Long)

internal enum class BaselineDisposition { NONE, SEND, DEFER }

/**
 * Decides whether this pulse owes a baseline and whether its evidence describes the running build.
 *
 * R24 addendum A: nothing is sent before the module has run this build in System UI. Only FRESH
 * evidence (the current build loaded and reporting) sends; STALE, NOT_LOADED and UNKNOWN all wait for
 * a boot, an app open, a package replace or the periodic pulse. There is no elapsed-time fallback: a
 * stale build is never sent with a pending restart as its evidence. No target (tests) and an
 * already-stamped version mean no baseline.
 */
internal object BaselineGate {

    fun decide(
        consent: ConsentState,
        baselineSentVersion: Int,
        target: BaselineTarget?,
        freshness: BaselineFreshness,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ): BaselineDisposition {
        if (!ConsentGate.enabled(consent, onByDefault)) return BaselineDisposition.NONE
        if (target == null || baselineSentVersion == target.versionCode) return BaselineDisposition.NONE
        return if (freshness == BaselineFreshness.FRESH) {
            BaselineDisposition.SEND
        } else {
            // A pure decision result: the pulse cannot reach DEFER because non-FRESH evidence is
            // rejected earlier by the `evidenceComplete` gate, before the baseline is decided.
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
