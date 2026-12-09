package io.github.kvmy666.duostatusbar.settings

/**
 * ITEM 5: the automatic baseline's first-user-present gate.
 *
 * Field evidence (u1210b/u1210e): a baseline was captured 48 s after the module load, while the device
 * was still locked (`keyguard=shown`) and the post-settings attach was queued, so it shipped a
 * pre-attach snapshot. u1210c additionally showed a dump from the previous System UI pid
 * (`dump: stale pid=21544 current=25258`). The baseline only: wait for the first unlock, then for a
 * current-pid dump, then for the existing module settle, bounded for two minutes in total.
 *
 * Pure Kotlin: the caller owns the keyguard poll, the snapshot refresh and the wall clock. `null`
 * user-present/PID inputs are *unmeasured*, not false: an unreadable keyguard or pid must not block.
 */
internal data class BaselineWaitDecision(val ready: Boolean, val reason: SettleReason)

internal object BaselineWait {

    /** Two minutes total for the first user-present + current-pid dump + settle wait. */
    const val MAX_WAIT_MS = 120_000L

    /**
     * Order: the deadline first, then user-present, then a current-pid dump, then the module settle.
     *
     * At the deadline the report is ready with the most specific reason still true: `user_present`
     * (still locked) outranks `stale_pid` (dump from another process) outranks the module's own settle
     * reason/`none`, so the baseline caption names why it stopped waiting.
     */
    fun decide(
        userPresent: Boolean?,
        statusPid: String?,
        dumpPid: String?,
        settleReady: Boolean,
        settleReason: SettleReason,
        waitedMs: Long,
        maxWaitMs: Long = MAX_WAIT_MS
    ): BaselineWaitDecision {
        val stalePid = statusPid != null && dumpPid != null && statusPid != dumpPid
        if (waitedMs >= maxWaitMs) {
            val reason = when {
                userPresent == false -> SettleReason.USER_PRESENT
                stalePid -> SettleReason.STALE_PID
                settleReady -> SettleReason.NONE
                else -> settleReason
            }
            return BaselineWaitDecision(ready = true, reason = reason)
        }
        return when {
            // Locked: no report until the first user-present; `null` means "cannot read", not "locked".
            userPresent == false -> BaselineWaitDecision(false, SettleReason.USER_PRESENT)
            // The dump still belongs to the previous System UI: wait for the current pid to answer.
            stalePid -> BaselineWaitDecision(false, SettleReason.STALE_PID)
            !settleReady -> BaselineWaitDecision(false, settleReason)
            else -> BaselineWaitDecision(true, SettleReason.NONE)
        }
    }
}
