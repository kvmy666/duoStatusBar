package io.github.kvmy666.duostatusbar.hook

/**
 * R36b-P1: the owner mode is decided once per SystemUI process.
 *
 * The first *authoritative* settings read freezes the owner (Duo, iOS or off); every later read keeps
 * that owner until the process restarts. A non-authoritative read (the provider could not be reached)
 * is never a decision, so it cannot freeze the process and cannot change a frozen owner (C11). A later
 * authoritative read that derives a different owner is remembered as pending, purely so the app can say
 * "restart to apply"; the runtime stays on the frozen owner. That pending request survives a
 * non-authoritative read, so an outage cannot make the app's restart notice disappear; only an
 * authoritative read (back to the frozen owner) or the developer kill switch ([force]) clears it, or
 * another authoritative request replaces it.
 *
 * Pure Kotlin (no Android) so the freeze rules are unit-tested without a device.
 */
internal class ModeFreeze {

    private var frozen: BarOwner? = null

    /** The owner a later authoritative read asked for, kept across non-authoritative reads. */
    private var pending: BarOwner? = null

    /** The revision of the pending request, used to log it once per distinct revision. */
    private var pendingRevision: Long? = null

    /** The frozen owner, or null while the process has not read an authoritative answer yet. */
    @Synchronized
    fun current(): BarOwner? = frozen

    /**
     * Folds one settings read into the freeze state.
     *
     * [requested] is the owner the live settings derive, [authoritative] is the snapshot's
     * PROVIDER/BRIDGE/ADB_OVERRIDE answer and [revision] the settings revision.
     */
    @Synchronized
    fun decide(requested: BarOwner, authoritative: Boolean, revision: Long): ModeDecision {
        val current = frozen
        if (current == null) {
            if (!authoritative) {
                // Unreachable is not off: keep waiting for a real answer, never freeze on this read.
                return ModeDecision(
                    frozen = null,
                    requested = requested,
                    pending = null,
                    firstFreeze = false,
                    logPending = false
                )
            }
            frozen = requested
            pending = null
            pendingRevision = null
            return ModeDecision(
                frozen = requested,
                requested = requested,
                pending = null,
                firstFreeze = true,
                logPending = false
            )
        }

        if (!authoritative) {
            // A non-authoritative read after the freeze is never a mode change. Keep the owner and any
            // pending request (an outage must not erase a saved mode change that still needs a restart).
            return ModeDecision(
                frozen = current,
                requested = requested,
                pending = pending,
                firstFreeze = false,
                logPending = false
            )
        }

        if (requested == current) {
            // Same owner: the user reverted (or the mode already matches), so nothing is pending.
            pending = null
            pendingRevision = null
            return ModeDecision(
                frozen = current,
                requested = requested,
                pending = null,
                firstFreeze = false,
                logPending = false
            )
        }

        // A real request for another owner: remember it, but keep the frozen runtime. Log once per
        // distinct revision (a new revision logs, a repeated same revision stays quiet).
        val logPending = pendingRevision != revision
        pending = requested
        pendingRevision = revision
        return ModeDecision(
            frozen = current,
            requested = requested,
            pending = requested,
            firstFreeze = false,
            logPending = logPending
        )
    }

    /**
     * Developer-override escape hatch: forces the frozen owner and drops any pending app request.
     *
     * Only [DuoHook]'s `duo_statusbar_stage 0` kill-switch branch may call this. App mode changes must
     * stay pending until a restart; the adb override is the one safety exception (DuoPrefs.kt:27-29).
     */
    @Synchronized
    fun force(owner: BarOwner) {
        frozen = owner
        pending = null
        pendingRevision = null
    }

    /** Clears all state so a test starts from a clean freeze. */
    @Synchronized
    fun resetForTest() {
        frozen = null
        pending = null
        pendingRevision = null
    }

    companion object {
        /**
         * The short mode word used in the new pending log/status fields: `off` for [BarOwner.NONE],
         * otherwise the owner tag. The existing `owner=` tag deliberately keeps `none`.
         */
        fun modeName(owner: BarOwner): String = if (owner == BarOwner.NONE) "off" else owner.tag
    }
}

/**
 * The outcome of one [ModeFreeze.decide] call.
 *
 * [frozen] is null only while no authoritative read has happened. [pending] is the owner a later
 * authoritative read asked for, or null when it matches the frozen owner (or the read was not
 * authoritative). [logPending] is true only on the first decision for a distinct pending revision.
 */
internal data class ModeDecision(
    val frozen: BarOwner?,
    val requested: BarOwner,
    val pending: BarOwner?,
    val firstFreeze: Boolean,
    val logPending: Boolean
) {
    /** True while no authoritative answer has frozen the process yet. */
    val unresolved: Boolean get() = frozen == null
}
