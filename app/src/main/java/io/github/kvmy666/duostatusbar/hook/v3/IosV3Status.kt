package io.github.kvmy666.duostatusbar.hook.v3

/** One surface's published v3 state: whether a block is attached, why not, and how many blocks exist. */
internal data class IosV3SurfaceStatus(
    val attached: Boolean,
    val reason: String,
    val creations: Int
)

/**
 * R29 process-wide v3 state, read by the diagnostics dump without touching an engine or a view.
 *
 * [active] is true only while an [IosV3Runtime] owns the bar; [beta] mirrors the persisted
 * `iosV3Beta` opt-in so a verdict line can say which path produced it. [surfaces] is the last
 * per-surface snapshot published by the runtime after start/attach/stop, so the verdict can report the
 * real v3 surface states instead of the v2 facts. [reset] clears the runtime-scoped [active] flag only:
 * the persisted [beta] opt-in survives a stopped v3 session.
 */
internal object IosV3Status {

    @Volatile
    var active: Boolean = false

    @Volatile
    var beta: Boolean = false

    @Volatile
    var surfaces: Map<String, IosV3SurfaceStatus> = emptyMap()

    /** Replaces the published surface map; the runtime calls this after start, every attach and stop. */
    fun publish(surfaces: Map<String, IosV3SurfaceStatus>) {
        this.surfaces = surfaces
    }

    fun reset() {
        active = false
    }
}
