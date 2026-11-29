package io.github.kvmy666.duostatusbar.settings

/**
 * R23 consent policy: automatic diagnostic reports run by default for an unanswered state.
 *
 * An explicit yes or no always wins; a stored no is re-asked once more (and its answer is final).
 * Set [ON_BY_DEFAULT] to false to restore the old opt-in behaviour: unanswered is off and the
 * existing consent dialog is shown, with no no-re-ask.
 */
internal object ReportDefaults {
    const val ON_BY_DEFAULT = true
}
