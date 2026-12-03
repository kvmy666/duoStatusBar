package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.provider.Settings
import io.github.kvmy666.duostatusbar.L
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R31b fix 4: the cross-process crash-loop guard for the v3 (QS) path.
 *
 * Phone evidence (`phone-r31/crash.txt:277-330`): SystemUI PID 23383 died at 13:42:55.850 and PID
 * 26611 died at 13:42:59.680 — 3.83 s apart, both ~100-270 ms after a QS v3 attach/hold failure — and
 * LSPosed then entered safe mode. This is the failure mode a `try`/`catch` cannot reach: the process is
 * already gone, so the next process must be told "the last one died before proving healthy" through a
 * store that survives the death. `Settings.Global` is that store (same reasoning as `DuoGuard`).
 *
 * The guard is deliberately one instance per process (created by the wave-2 integration) and every
 * public method is `@Synchronized`. It never throws: every settings read/write is caught, so a broken
 * provider can only cost the guard, never System UI.
 *
 * Lifecycle:
 *  - [begin] is called **once per process** before the first v3 attach. It decides whether v3 may start
 *    and, when allowed, arms the guard. A second call with the same beta returns the first decision (the
 *    `started` latch); a beta change re-evaluates.
 *  - [noteHealthy] is called once the process has survived [HEALTHY_MS] with v3 attached; it clears the
 *    death counter but never the guard.
 *  - [notePathFailure] is for a *caught* throwable in the v3 path. Two caught failures in one process
 *    trip, as does one caught failure after a recorded death (two incidents).
 *
 * Crash detection counts **deaths**, not starts. A process that begins with no recent death arms with
 * `attempts = 0`; if it dies, the next process records death 1; if that one also dies, the next process
 * records death 2 and trips. The evidence above is exactly that shape: 23383 dies, 26611 dies 3.83 s
 * later, and the next start is refused. A single manual restart or OOM inside the window is only death 1
 * and does not disable v3. A process that survives [HEALTHY_MS] calls [noteHealthy] (or is treated as
 * healthy by the age rule) and re-arms at 0.
 *
 * Clearing: a new `versionCode` OR a beta flip clears the guard and the death counter. Only the beta
 * flag is persisted for this, never the settings revision: `DuoPrefs.revision` bumps on every settings
 * save, and keying the guard to it let an unrelated change clear a fresh trip and re-enter the crash
 * loop. Toggling the beta off and back on is the deliberate user override.
 */
internal class IosV3CrashGuard(private val context: Context) {

    /**
     * The one and only decision for this process. The `begin` latch makes this idempotent: a later call
     * with the same beta returns the cached decision and never counts the process twice.
     */
    @Volatile
    private var decision: Decision? = null

    /** The resolved `versionCode`/`beta` this process owns, kept for [tripped] and [statusLine]. */
    @Volatile
    private var currentCode: Int = NO_CODE

    @Volatile
    private var currentBeta: Boolean = false

    @Volatile
    private var begun: Boolean = false

    /** Counted once per process, unless the beta changes and [begin] resets it. */
    private val started = AtomicBoolean(false)

    /** [noteHealthy] is honoured once per process. */
    private val healthyNoted = AtomicBoolean(false)

    /** The caught path failures seen by *this* process; the second one trips a fresh guard. */
    private var pathFailures: Int = 0

    /** One trip line per process, whichever path trips first. */
    private val tripLogged = AtomicBoolean(false)

    /** One settings failure line per process, so a dead provider cannot flood the log. */
    private val settingsFailureLogged = AtomicBoolean(false)

    /**
     * Called **once per process** before the first v3 attach.
     *
     * Rules, in order:
     *  1. stored `guard_code != versionCode` => a new build clears the guard; arm at 0 deaths.
     *  2. stored `guard_beta != beta` => the user flipped beta; clear the guard and deaths; arm at 0.
     *  3. a stored guard reason => DISABLED(reason); log the trip exactly once.
     *  4. a recent attempt that did not prove healthy => a death; increment the death count and trip
     *     at 2 with `repeat_crash`.
     *  5. otherwise arm: attempts = 0, `attempt_at = now`.
     *
     * A second call in the same process with the same beta returns [decision] unchanged. A beta change
     * resets the latch first so the new beta is evaluated (and clears a trip).
     */
    @Synchronized
    fun begin(versionCode: Int, beta: Boolean): Decision {
        // R31b correction: only a beta change re-evaluates. An unrelated settings save changes
        // DuoPrefs.revision, not this flag, so it can never clear a tripped guard.
        if (begun && beta != currentBeta) {
            started.set(false)
            decision = null
            healthyNoted.set(false)
            pathFailures = 0
        }
        currentCode = versionCode
        currentBeta = beta
        begun = true
        if (!started.compareAndSet(false, true)) {
            return decision ?: Decision.Enabled
        }

        val now = now()
        val outcome = try {
            plan(
                attempts = readInt(KEY_ATTEMPTS, 0),
                attemptAt = readLong(KEY_ATTEMPT_AT, 0L),
                nowMs = now,
                windowMs = ARM_WINDOW_MS,
                healthyMs = HEALTHY_MS,
                versionCode = versionCode,
                storedCode = readInt(KEY_GUARD_CODE, NO_CODE),
                storedBeta = readInt(KEY_GUARD_BETA, 0) != 0,
                beta = beta,
                storedReason = readString(KEY_GUARD_REASON)
            )
        } catch (_: Throwable) {
            // A read that somehow escaped its own guard must still let the bar run, and must still arm
            // so the next process can recognize a death.
            Plan(
                decision = Decision.Enabled,
                writeAttempts = 0,
                writeAttemptAt = now,
                writeCode = versionCode,
                writeBeta = beta
            )
        }

        apply(outcome, versionCode, beta, now)
        decision = outcome.decision
        (outcome.decision as? Decision.Disabled)?.let { logTrip(it.reason) }
        return outcome.decision
    }

    /**
     * The process survived [HEALTHY_MS] with v3 attached: it is not a crash loop. Clear the death
     * counter, never the guard. Honoured once per process.
     */
    @Synchronized
    fun noteHealthy() {
        if (!healthyNoted.compareAndSet(false, true)) return
        // A healthy process starts a new incident: a later single failure must again need a second one.
        pathFailures = 0
        putInt(KEY_ATTEMPTS, 0)
        putLong(KEY_ATTEMPT_AT, 0L)
    }

    /**
     * A caught throwable in the v3 path, within the arm window.
     *
     * Returns `true` while the path may keep going and `false` once it has been disabled. Two caught
     * failures in this process trip; one caught failure also trips when a death is already recorded
     * (`stored >= 1`), because that is two incidents. A single first failure never trips. Once tripped
     * this returns `false` immediately and does not rewrite the guard.
     */
    @Synchronized
    fun notePathFailure(reason: String): Boolean {
        if (trippedReasonLocked() != null) return false

        val safeReason = if (reason.isBlank()) REASON_PATH_FAILURE else reason
        pathFailures++
        val now = now()
        val stored = readInt(KEY_ATTEMPTS, 0).coerceAtLeast(0)
        val next = stored + 1
        // Record the caught incident before deciding, so a death after it is still visible next process.
        putInt(KEY_ATTEMPTS, next)
        putLong(KEY_ATTEMPT_AT, now)

        val shouldTrip = pathFailures >= 2 || stored >= 1
        if (!shouldTrip) return true

        putString(KEY_GUARD_REASON, safeReason)
        putLong(KEY_GUARD_AT, now)
        putInt(KEY_GUARD_CODE, currentCode)
        putInt(KEY_GUARD_BETA, betaInt(currentBeta))
        logTrip(safeReason)
        return false
    }

    /**
     * True when a guard reason is stored **for this exact build and beta state**. A new version or a
     * beta flip is not "tripped" because [begin] is about to clear it.
     */
    @Synchronized
    fun tripped(): Boolean = trippedReasonLocked() != null

    /**
     * The `v3 guard: tripped reason=<reason>` line for the diagnostic dump/report, or null when the
     * guard is not tripped for this build/beta. Read-only: it records nothing.
     */
    @Synchronized
    fun statusLine(): String? =
        trippedReasonLocked()?.let { "v3 guard: tripped reason=$it" }

    /** The stored reason only when it belongs to the running version and beta. */
    private fun trippedReasonLocked(): String? {
        if (!begun) return null
        val reason = readString(KEY_GUARD_REASON)
        if (reason.isEmpty()) return null
        if (readInt(KEY_GUARD_CODE, NO_CODE) != currentCode) return null
        if (readInt(KEY_GUARD_BETA, 0) != betaInt(currentBeta)) return null
        return reason
    }

    private fun apply(plan: Plan, versionCode: Int, beta: Boolean, nowMs: Long) {
        if (plan.clearAll) {
            putInt(KEY_ATTEMPTS, 0)
            putLong(KEY_ATTEMPT_AT, 0L)
            putString(KEY_GUARD_REASON, "")
            putLong(KEY_GUARD_AT, 0L)
            // Remember the version/beta that was cleared, otherwise the next process would see
            // "stored code 0 != versionCode" and clear the fresh attempt forever.
            putInt(KEY_GUARD_CODE, versionCode)
            putInt(KEY_GUARD_BETA, betaInt(beta))
        }
        plan.writeAttempts?.let { putInt(KEY_ATTEMPTS, it) }
        plan.writeAttemptAt?.let { putLong(KEY_ATTEMPT_AT, it) }
        plan.writeCode?.let { putInt(KEY_GUARD_CODE, it) }
        plan.writeBeta?.let { putInt(KEY_GUARD_BETA, betaInt(it)) }
        plan.tripReason?.let { reason ->
            putString(KEY_GUARD_REASON, reason)
            putLong(KEY_GUARD_AT, nowMs)
            putInt(KEY_GUARD_CODE, versionCode)
            putInt(KEY_GUARD_BETA, betaInt(beta))
        }
    }

    private fun logTrip(reason: String) {
        if (tripLogged.compareAndSet(false, true)) {
            L.w("v3 guard: tripped reason=$reason")
        }
    }

    private fun now(): Long = System.currentTimeMillis()

    private fun readInt(key: String, fallback: Int): Int = try {
        Settings.Global.getInt(context.contentResolver, key, fallback)
    } catch (t: Throwable) {
        noteSettingsFailure(t)
        fallback
    }

    private fun readLong(key: String, fallback: Long): Long = try {
        Settings.Global.getLong(context.contentResolver, key, fallback)
    } catch (t: Throwable) {
        noteSettingsFailure(t)
        fallback
    }

    private fun readString(key: String): String = try {
        Settings.Global.getString(context.contentResolver, key) ?: ""
    } catch (t: Throwable) {
        noteSettingsFailure(t)
        ""
    }

    private fun putInt(key: String, value: Int) {
        try {
            Settings.Global.putInt(context.contentResolver, key, value)
        } catch (t: Throwable) {
            noteSettingsFailure(t)
        }
    }

    private fun putLong(key: String, value: Long) {
        try {
            Settings.Global.putLong(context.contentResolver, key, value)
        } catch (t: Throwable) {
            noteSettingsFailure(t)
        }
    }

    private fun putString(key: String, value: String) {
        try {
            Settings.Global.putString(context.contentResolver, key, value)
        } catch (t: Throwable) {
            noteSettingsFailure(t)
        }
    }

    /** At most one settings failure line per process; losing the guard must not cost the bar. */
    private fun noteSettingsFailure(t: Throwable) {
        if (settingsFailureLogged.compareAndSet(false, true)) {
            L.w("v3 guard: settings unavailable (${t.javaClass.simpleName})")
        }
    }

    /** The writes one [begin] decision needs, computed purely so the decision is unit-tested off-phone. */
    private data class Plan(
        val decision: Decision,
        val clearAll: Boolean = false,
        val writeAttempts: Int? = null,
        val writeAttemptAt: Long? = null,
        val writeCode: Int? = null,
        val writeBeta: Boolean? = null,
        val tripReason: String? = null
    )

    companion object {

        internal const val KEY_ATTEMPTS = "duo_statusbar_v3_attempts"
        internal const val KEY_ATTEMPT_AT = "duo_statusbar_v3_attempt_at"
        internal const val KEY_GUARD_REASON = "duo_statusbar_v3_guard_reason"
        internal const val KEY_GUARD_AT = "duo_statusbar_v3_guard_at"
        internal const val KEY_GUARD_CODE = "duo_statusbar_v3_guard_code"
        internal const val KEY_GUARD_BETA = "duo_statusbar_v3_guard_beta"

        /**
         * A crash that follows a v3 attach is expected within ~0.1-0.27 s (evidence), so 20 s is far
         * beyond "same attach" and safely inside "next process is still the same incident". The two
         * recorded deaths were 3.83 s apart, well inside this window.
         */
        internal const val ARM_WINDOW_MS = 20_000L

        /**
         * Surviving this long without dying proves the attach did not crash the process. It sits below
         * [ARM_WINDOW_MS] on purpose: a process that lived 12 s is healthy even if the next one starts
         * inside the 20 s arm window.
         */
        internal const val HEALTHY_MS = 12_000L

        internal const val REASON_REPEAT_CRASH = "repeat_crash"
        internal const val REASON_PATH_FAILURE = "path_failure"

        /** No version has been seen in this process yet. */
        private const val NO_CODE = Int.MIN_VALUE

        private fun betaInt(beta: Boolean): Int = if (beta) 1 else 0

        /**
         * The pure decision behind [begin]. No Android calls, so every rule is testable off-phone.
         *
         * `attempts`/`attemptAt` are the stored state before this process: `attempts` counts consecutive
         * recent deaths. A fresh arm stores 0 deaths; the start after one death records 1; the start
         * after two consecutive deaths records 2 and is disabled with `repeat_crash`.
         *
         * A stored reason wins over the counter as long as the version and beta still match; a changed
         * version or a beta flip clears it.
         */
        internal fun decide(
            attempts: Int,
            attemptAt: Long,
            nowMs: Long,
            windowMs: Long,
            healthyMs: Long,
            versionCode: Int,
            storedCode: Int,
            storedBeta: Boolean,
            beta: Boolean,
            storedReason: String
        ): Decision = plan(
            attempts = attempts,
            attemptAt = attemptAt,
            nowMs = nowMs,
            windowMs = windowMs,
            healthyMs = healthyMs,
            versionCode = versionCode,
            storedCode = storedCode,
            storedBeta = storedBeta,
            beta = beta,
            storedReason = storedReason
        ).decision

        private fun plan(
            attempts: Int,
            attemptAt: Long,
            nowMs: Long,
            windowMs: Long,
            healthyMs: Long,
            versionCode: Int,
            storedCode: Int,
            storedBeta: Boolean,
            beta: Boolean,
            storedReason: String
        ): Plan {
            if (storedCode != versionCode || storedBeta != beta) {
                // New build or a beta flip: forget the guard and arm at 0 deaths.
                return Plan(
                    decision = Decision.Enabled,
                    clearAll = true,
                    writeAttempts = 0,
                    writeAttemptAt = nowMs,
                    writeCode = versionCode,
                    writeBeta = beta
                )
            }

            if (storedReason.isNotEmpty()) {
                return Plan(decision = Decision.Disabled(storedReason))
            }

            val age = if (attemptAt > 0L && nowMs >= attemptAt) nowMs - attemptAt else Long.MAX_VALUE
            val recentDeath = age < windowMs && age < healthyMs

            if (recentDeath) {
                val deaths = (if (attempts < 0) 0 else attempts) + 1
                if (deaths >= 2) {
                    return Plan(
                        decision = Decision.Disabled(REASON_REPEAT_CRASH),
                        writeAttempts = deaths,
                        writeAttemptAt = nowMs,
                        writeCode = versionCode,
                        writeBeta = beta,
                        tripReason = REASON_REPEAT_CRASH
                    )
                }
                return Plan(
                    decision = Decision.Enabled,
                    writeAttempts = deaths,
                    writeAttemptAt = nowMs
                )
            }

            // No previous death, a stale one, or one that already proved healthy: arm at 0.
            return Plan(
                decision = Decision.Enabled,
                writeAttempts = 0,
                writeAttemptAt = nowMs
            )
        }
    }
}

/**
 * The crash guard's answer: v3 may run, or it is disabled for [Disabled.reason].
 *
 * Sealed so callers must handle both; no Android types, so `decide` stays pure.
 */
internal sealed class Decision {
    data object Enabled : Decision()
    data class Disabled(val reason: String) : Decision()
}
