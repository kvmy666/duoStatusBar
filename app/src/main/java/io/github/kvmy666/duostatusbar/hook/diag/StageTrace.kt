package io.github.kvmy666.duostatusbar.hook.diag

import android.view.View
import io.github.kvmy666.duostatusbar.L
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide ledger of the stage that stopped, retried or reported a fact.
 *
 * This is the single signature a report greps to name the stage that stopped, the candidate view and its
 * measured size: `attach: stage=<stage> state=<state> candidate=<Class#id> size=<WxH> reason=<token>`.
 * It complements, never replaces, the existing per-engine lines - those stay where they are. It is
 * additive and must never be called from a draw or other hot path.
 *
 * Bounded and once-per-fact: each `stage|state|reason` emits once per process (m2), and at most
 * [MAX_LINES] stages are kept. A later different state for the same stage replaces the stored line but
 * keeps its insertion position, so [lines] still reads oldest-first. All state is guarded; no exception
 * escapes.
 */
object StageTrace {

    /** How many distinct stages the ledger keeps, so a long-lived process cannot grow it without bound. */
    private const val MAX_LINES = 12

    private val lock = Any()

    /** Keyed by stage; insertion order is the order a stage was first seen. */
    private val entries = LinkedHashMap<String, String>()

    /** `stage|state|reason` keys already emitted this process. */
    private val seen = ConcurrentHashMap.newKeySet<String>()

    /**
     * Records one fact. Returns true only the first time this `stage|state|reason` is seen; a duplicate
     * returns false and writes nothing. [state] is the literal `stop`, `retry` or `info` the caller passes.
     */
    fun record(stage: String, state: String, reason: String, candidate: View? = null): Boolean = try {
        val key = "$stage|$state|$reason"
        if (!seen.add(key)) {
            false
        } else {
            val line = "attach: stage=$stage state=$state candidate=${HostFacts.viewToken(candidate)} " +
                "size=${HostFacts.sizeToken(candidate)} reason=$reason"
            synchronized(lock) {
                // LinkedHashMap keeps an existing key's position when its value is reassigned.
                entries[stage] = line
                while (entries.size > MAX_LINES) {
                    val eldest = entries.keys.iterator().next()
                    entries.remove(eldest)
                }
            }
            if (state == "stop") L.w(line) else L.i(line)
            true
        }
    } catch (_: Throwable) {
        false
    }

    /** [record] with `state=stop`. */
    fun stop(stage: String, reason: String, candidate: View? = null): Boolean =
        record(stage, "stop", reason, candidate)

    /** [record] with `state=retry`. */
    fun retry(stage: String, reason: String, candidate: View? = null): Boolean =
        record(stage, "retry", reason, candidate)

    /** [record] with `state=info`. */
    fun info(stage: String, reason: String, candidate: View? = null): Boolean =
        record(stage, "info", reason, candidate)

    /**
     * Removes a recovered/now-healthy stage from the report ledger.
     *
     * The once-gate [seen] is deliberately kept, so the same failure cannot flood the log if it
     * recurs; only the current stop line is dropped, never the fact that it was already emitted once.
     */
    fun clear(stage: String) {
        try { synchronized(lock) { entries.remove(stage) } } catch (_: Throwable) {}
    }

    /** The stored lines, oldest-first, bounded by [MAX_LINES]. */
    fun lines(): List<String> = try {
        synchronized(lock) { entries.values.toList() }
    } catch (_: Throwable) {
        emptyList()
    }

    /** Test-only: forgets every stored line and emitted key. */
    fun resetForTest() {
        try {
            synchronized(lock) {
                entries.clear()
                seen.clear()
            }
        } catch (_: Throwable) {
        }
    }
}
