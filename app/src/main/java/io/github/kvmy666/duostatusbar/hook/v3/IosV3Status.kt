package io.github.kvmy666.duostatusbar.hook.v3

import java.util.concurrent.atomic.AtomicLong

/** One surface's published v3 state: whether a block is attached, why not, and how many blocks exist. */
internal data class IosV3SurfaceStatus(
    val attached: Boolean,
    val reason: String,
    val creations: Int,
    /** R29: the engine's last hide routes, keyed by piece (`battery`/`wifi`/`mobile`/`data`). */
    val hideRoutes: Map<String, String> = emptyMap(),
    /** R29: every named hide refusal from the last pass, so the verdict can fail honestly. */
    val hideFailures: List<String> = emptyList(),
    /** R29: where the block's tint came from (`seed`/`receiver`/`none`). */
    val tintSource: String = "none",
    /** R29: the engine's last proof verdict (`ok`, `failed:<reason>` or `unavailable`). */
    val proof: String = "unavailable"
)

/**
 * R29 process-wide v3 state, read by the diagnostics dump without touching an engine or a view.
 *
 * [active] is true only while an [IosV3Runtime] owns the bar; [beta] stays true while a v3 run is
 * active because v3 is now the only iOS engine (the field keeps the owner-verified dump shape). [surfaces]
 * is the last per-surface snapshot published by the runtime after start/attach/stop, so the verdict can
 * report the real v3 surface states. [reset] clears the runtime-scoped [active] flag only.
 */
internal object IosV3Status {

    @Volatile
    var active: Boolean = false

    @Volatile
    var beta: Boolean = false

    @Volatile
    var surfaces: Map<String, IosV3SurfaceStatus> = emptyMap()

    /**
     * R31 fix 3: true while the live shade header and QS header are the same row, so the one block is
     * driven by QS settings. The diagnostics verdict carries it on the `ios verdict:` line.
     */
    @Volatile
    var sharedShadeQs: Boolean = false

    /**
     * R34 A3 fix 1: a birth generation for battery rows, bumped by the real birth events (the v3 birth
     * watcher and the icon-container `onViewAdded` hook). A nested row can be born under an unchanged
     * direct child, which the cheap row-cache shape check cannot see, so the cache also keys on this.
     *
     * R34 fix B: this is monotonic across runtime restarts. [reset] never rewinds it, so a cache left
     * alive from a stopped runtime can never match generation 0 again. The counter is atomic so a
     * birth bump from the icon hook cannot race an attach read.
     */
    private val rowGenerationCounter = AtomicLong(0L)

    val rowGeneration: Long get() = rowGenerationCounter.get()

    /** Records a real battery-row birth so the next attach invalidates its stale row list. */
    fun noteRowBirth() {
        rowGenerationCounter.incrementAndGet()
    }

    /** Replaces the published surface map; the runtime calls this after start, every attach and stop. */
    fun publish(surfaces: Map<String, IosV3SurfaceStatus>) {
        this.surfaces = surfaces
    }

    fun reset() {
        active = false
        sharedShadeQs = false
        // The birth generation is deliberately NOT reset: it must stay monotonic so a live cache can
        // never match a restarted runtime's generation 0.
    }
}
