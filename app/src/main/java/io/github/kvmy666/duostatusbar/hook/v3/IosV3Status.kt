package io.github.kvmy666.duostatusbar.hook.v3

/**
 * R29 process-wide v3 state, read by the diagnostics dump without touching an engine or a view.
 *
 * [active] is true only while an [IosV3Runtime] owns the bar; [beta] mirrors the persisted
 * `iosV3Beta` opt-in so a verdict line can say which path produced it. Both are reset by the runtime's
 * stop, so a torn-down v3 session can never leave a stale `v3` route in a report.
 */
internal object IosV3Status {

    @Volatile
    var active: Boolean = false

    @Volatile
    var beta: Boolean = false

    fun reset() {
        active = false
        beta = false
    }
}
