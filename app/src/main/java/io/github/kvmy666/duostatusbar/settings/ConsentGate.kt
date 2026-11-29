package io.github.kvmy666.duostatusbar.settings

/** The user's answer to the automatic-report consent dialog. Absent means "not answered yet". */
internal enum class ConsentState { UNANSWERED, YES, NO }

/**
 * Pure consent/countdown rules, so the default-on policy, the one no-re-ask and the five-second
 * disabled window are pinned off the phone.
 */
internal object ConsentGate {

    /** Both dialog buttons stay disabled for this many whole seconds. */
    const val COUNTDOWN_SECONDS = 5

    /**
     * Reports run for an explicit yes, and for an unanswered state only while [onByDefault] is on.
     * An explicit no always stays off.
     */
    fun enabled(
        state: ConsentState,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ): Boolean = when (state) {
        ConsentState.YES -> true
        ConsentState.NO -> false
        ConsentState.UNANSWERED -> onByDefault
    }

    /** The dialog is shown only for an unanswered state when reports are not on by default. */
    fun shouldShow(
        state: ConsentState,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ): Boolean = state == ConsentState.UNANSWERED && !onByDefault

    /** A stored no is re-asked once, and only while the default is on; the marker records the ask. */
    fun shouldReask(
        state: ConsentState,
        reaskedVersion: Int,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ): Boolean = onByDefault && state == ConsentState.NO && reaskedVersion == 0

    /** The dialog is due for a first answer or for the one re-ask of a stored no. */
    fun shouldShowDialog(
        state: ConsentState,
        reaskedVersion: Int,
        onByDefault: Boolean = ReportDefaults.ON_BY_DEFAULT
    ): Boolean =
        shouldShow(state, onByDefault) || shouldReask(state, reaskedVersion, onByDefault)

    /** Whole seconds still to wait after [elapsedSeconds]; never negative. */
    fun remaining(elapsedSeconds: Int): Int =
        (COUNTDOWN_SECONDS - elapsedSeconds).coerceIn(0, COUNTDOWN_SECONDS)

    /** The buttons become usable exactly when the countdown reaches zero. */
    fun buttonsEnabled(elapsedSeconds: Int): Boolean = remaining(elapsedSeconds) == 0
}
