package io.github.kvmy666.duostatusbar.hook

/**
 * R29 master key. Exactly one [Mode] owns the status bar at a time; the other mode is never
 * constructed. Switching stops the old runtime, proves its [ActiveRegistry] holds no labels, and only
 * then calls the target factory. This file is pure Kotlin (no Android) so the key is unit-testable.
 */
enum class Mode { OFF, DUO, IOS }

interface ModeRuntime {
    val mode: Mode
    fun start()
    fun stop()
}

fun interface ModeFactory {
    /**
     * Builds the runtime for the mode being entered. The key passes its fresh [ActiveRegistry] so the
     * runtime can register every listener/hook it owns; a label still registered after [ModeRuntime.stop]
     * is a leftover and the key refuses to build on top of it.
     */
    fun create(registry: ActiveRegistry): ModeRuntime
}

/** Tiny thread-safe label set a runtime registers its live listeners/hooks into. */
class ActiveRegistry {
    private val lock = Any()
    private val labels = LinkedHashSet<String>()

    /** Adds [label] and returns an idempotent removal callback. */
    fun register(label: String): () -> Unit {
        synchronized(lock) { labels.add(label) }
        return { synchronized(lock) { labels.remove(label) } }
    }

    fun live(): List<String> = synchronized(lock) { labels.toList() }

    val empty: Boolean get() = synchronized(lock) { labels.isEmpty() }
}

data class ModeProof(
    val from: Mode,
    val to: Mode,
    val stopped: Boolean,
    val built: Boolean,
    val leftovers: List<String>,
    val error: String?
)

class ModeKey {
    private val lock = Any()
    private var mode = Mode.OFF
    private val factories = LinkedHashMap<Mode, ModeFactory>()
    private var legacyDuoStop: (() -> Unit)? = null
    private var legacyDuoProof: (() -> Boolean)? = null
    private var runtime: ModeRuntime? = null
    private var registry: ActiveRegistry? = null

    /** Enters [to]. A no-op when already there; otherwise tears the old owner down before building. */
    fun enter(to: Mode): ModeProof = synchronized(lock) { switch(to) }

    fun current(): Mode = synchronized(lock) { mode }

    fun register(mode: Mode, factory: ModeFactory) {
        synchronized(lock) { factories[mode] = factory }
    }

    /**
     * Wraps today's Duo startup without constructing anything: only from [Mode.OFF], it records [stop]
     * and marks the mode [Mode.DUO]. A later switch calls [stop] exactly once.
     */
    fun attachLegacyDuo(stop: () -> Unit) = attachLegacyDuo(stop) { true }

    /**
     * Wraps today's Duo startup and proves it is really gone on a later switch. After [stop] runs, the
     * key calls [proof]; when it is false the target is never built, the key is left [Mode.OFF] and the
     * proof failure is surfaced as the `duo:proof` leftover. The proof defaults to true for callers that
     * have no way to observe the old Duo state.
     */
    fun attachLegacyDuo(stop: () -> Unit, proof: () -> Boolean = { true }) {
        synchronized(lock) {
            if (mode != Mode.OFF) return
            legacyDuoStop = stop
            legacyDuoProof = proof
            mode = Mode.DUO
        }
    }

    /** Clears all state so a test starts from a clean key. */
    fun resetForTest() {
        synchronized(lock) {
            mode = Mode.OFF
            factories.clear()
            legacyDuoStop = null
            legacyDuoProof = null
            runtime = null
            registry = null
        }
    }

    private fun switch(to: Mode): ModeProof {
        val from = mode
        if (to == from) {
            return ModeProof(from, to, stopped = false, built = false, leftovers = emptyList(), error = null)
        }

        val currentRuntime = runtime
        val currentRegistry = registry
        val currentLegacyStop = legacyDuoStop
        val currentLegacyProof = legacyDuoProof

        val stopped = stopOwner(from, currentRuntime, currentLegacyStop)

        // The old owner must have released every label before the next owner is built. Retrying is only
        // meaningful for a live runtime; the legacy Duo stop is one-shot and must never run twice.
        if (currentRegistry != null && !currentRegistry.empty) {
            if (currentRuntime != null) stopOwner(from, currentRuntime, currentLegacyStop)
            val leftovers = currentRegistry.live()
            runtime = null
            registry = null
            legacyDuoStop = null
            legacyDuoProof = null
            mode = Mode.OFF
            return ModeProof(from, to, stopped, built = false, leftovers = leftovers, error = null)
        }

        // A legacy Duo switch is complete only when the caller proves the old runtime is really gone.
        if (from == Mode.DUO && currentLegacyStop != null) {
            val proven = runCatching { currentLegacyProof?.invoke() ?: true }.getOrDefault(false)
            if (!proven) {
                runtime = null
                registry = null
                legacyDuoStop = null
                legacyDuoProof = null
                mode = Mode.OFF
                return ModeProof(
                    from, to, stopped, built = false,
                    leftovers = listOf("duo:proof"), error = null
                )
            }
        }

        runtime = null
        registry = null
        if (from == Mode.DUO) {
            legacyDuoStop = null
            legacyDuoProof = null
        }

        if (to == Mode.OFF) {
            mode = Mode.OFF
            return ModeProof(from, to, stopped, built = false, leftovers = emptyList(), error = null)
        }

        val factory = factories[to]
            ?: return off(from, to, stopped, "no_factory")

        val fresh = ActiveRegistry()
        var created: ModeRuntime? = null
        return try {
            val built = factory.create(fresh)
            created = built
            // The runtime must observe the target mode: runtimes (e.g. the iOS engine) refuse any
            // start unless the key already reports their own mode.
            mode = to
            built.start()
            runtime = built
            registry = fresh
            ModeProof(from, to, stopped, built = true, leftovers = emptyList(), error = null)
        } catch (t: Throwable) {
            runCatching { created?.stop() }
            off(from, to, stopped, "factory_threw")
        }
    }

    /** Calls the active owner's stop once; returns whether a stop was actually issued. */
    private fun stopOwner(from: Mode, runtime: ModeRuntime?, legacyStop: (() -> Unit)?): Boolean {
        if (from == Mode.OFF) return false
        return when {
            runtime != null -> {
                // A throwing stop is recorded by the caller's stopped flag but must never escape.
                runCatching { runtime.stop() }
                true
            }
            legacyStop != null -> {
                runCatching { legacyStop() }
                true
            }
            else -> false
        }
    }

    private fun off(from: Mode, to: Mode, stopped: Boolean, error: String): ModeProof {
        runtime = null
        registry = null
        legacyDuoStop = null
        legacyDuoProof = null
        mode = Mode.OFF
        return ModeProof(from, to, stopped, built = false, leftovers = emptyList(), error = error)
    }
}

/** Production singleton: the rest of the module talks to this one key. */
object ModeKeyController {
    private val key = ModeKey()

    fun enter(to: Mode): ModeProof = key.enter(to)

    fun current(): Mode = key.current()

    fun register(mode: Mode, factory: ModeFactory) = key.register(mode, factory)

    fun attachLegacyDuo(stop: () -> Unit) = key.attachLegacyDuo(stop)

    fun attachLegacyDuo(stop: () -> Unit, proof: () -> Boolean = { true }) =
        key.attachLegacyDuo(stop, proof)

    fun resetForTest() = key.resetForTest()
}
