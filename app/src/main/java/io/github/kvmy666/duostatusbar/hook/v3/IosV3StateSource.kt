package io.github.kvmy666.duostatusbar.hook.v3

import android.os.Handler
import android.os.Looper
import io.github.kvmy666.duostatusbar.hook.IosMapping
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns one [IosV3Gateway] and fans a deduped [IosV3BlockState] out to its listeners.
 *
 * There is no polling and no frame loop: the source projects only when the gateway fires, skips a
 * projection equal to the last one, and dispatches on the main looper (or the injected [executor] in
 * tests). [stop] unregisters the gateway and clears every listener, so a late callback cannot reach a
 * dead surface.
 */
internal class IosV3StateSource(
    private val gateway: IosV3Gateway,
    private val surface: IosV3Surface = IosV3Surface.HOME,
    private val lowThreshold: Int = IosMapping.FALLBACK_LOW_THRESHOLD,
    private val executor: Executor? = null
) {

    internal fun interface Handle {
        fun remove()
    }

    private val listeners = CopyOnWriteArrayList<(IosV3BlockState) -> Unit>()
    private val revision = AtomicLong(0)
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var started = false

    @Volatile
    private var lastKey: IosV3BlockState? = null

    val isStarted: Boolean
        get() = started

    val listenerCount: Int
        get() = listeners.size

    fun start() {
        if (started) return
        started = true
        try {
            gateway.start { onGatewayChange() }
        } catch (_: Throwable) {
            // A gateway that cannot register is not a started source; fail silent for SystemUI.
            started = false
            lastKey = null
        }
    }

    fun stop() {
        try {
            if (started) {
                started = false
                try {
                    gateway.stop()
                } catch (_: Throwable) {
                }
            }
        } finally {
            listeners.clear()
            lastKey = null
        }
    }

    fun addListener(listener: (IosV3BlockState) -> Unit): Handle {
        listeners.add(listener)
        return Handle { listeners.remove(listener) }
    }

    /**
     * Projects the current read for a block that is about to be born. The raw read is merged with the
     * process-wide last known read first, so a QS/shade block never starts from an empty set while
     * another surface already has signal/Wi-Fi/battery (evidence: QS birth at 13.4 s).
     */
    fun snapshot(): IosV3BlockState =
        project(IosV3SharedState.merge(gateway.read())).copy(revision = revision.get())

    /** The engine supplies the live bar tint; only the production gateway can carry it. */
    fun updateTint(tint: Int) {
        val androidGateway = gateway as? AndroidIosV3Gateway ?: return
        androidGateway.setTint(tint)
        if (started) onGatewayChange()
    }

    private fun onGatewayChange() {
        if (!started) return
        val base = try {
            // Merge before projection so every surface observes one shared set; [project] keeps this
            // surface's identity and the per-source null-battery fallback.
            project(IosV3SharedState.merge(gateway.read()))
        } catch (_: Throwable) {
            // A failing read must not crash the callback thread (SystemUI); keep the last state.
            return
        }
        val key = base.copy(revision = 0)
        if (key == lastKey) return
        lastKey = key
        val next = base.copy(revision = revision.incrementAndGet())
        try {
            dispatch(next)
        } catch (_: Throwable) {
        }
    }

    private fun project(raw: IosV3Raw): IosV3BlockState {
        val projected = IosV3StateProjector.project(raw, surface, lowThreshold)
        val previous = lastKey
        // A null sticky read must never become 0 % (IosBatteryReading/FR-21): keep the last battery.
        return if (raw.battery == null && previous != null) {
            projected.copy(battery = previous.battery)
        } else {
            projected
        }
    }

    private fun dispatch(state: IosV3BlockState) {
        val runnable = Runnable { listeners.forEach { it(state) } }
        val direct = executor
        if (direct != null) direct.execute(runnable) else mainHandler.post(runnable)
    }
}
