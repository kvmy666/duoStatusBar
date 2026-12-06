package io.github.kvmy666.duostatusbar.hook

/**
 * The offscreen Rive renderer's probe vocabulary, kept pure so the exact strings are testable without
 * a native renderer. Every line goes through [DuoProbe.riveOff], which honours the probe switch, the
 * per-pull/per-process budgets and the `DuoProbe ` prefix; [emit] is a no-op while the probe is off.
 *
 * Formats:
 * - `DuoRiveOff init ms=<elapsed> ok=<true|false> reason=<none|token>`
 * - `DuoRiveOff frame ms=<per-render cost> n=<frames> settle=<false|true>`
 * - `DuoRiveOff idle frames=<frames>`
 *
 * Tokens are whitespace-collapsed, space-to-underscore, bounded to 39 characters; an empty token is
 * `none`, and a successful init always reports `reason=none`.
 */
internal object DuoRiveProbe {

    fun init(ms: Long, ok: Boolean, reason: String): String =
        "DuoRiveOff init ms=$ms ok=$ok reason=${if (ok) "none" else token(reason)}"

    fun frame(ms: Long, n: Int, settle: Boolean): String =
        "DuoRiveOff frame ms=$ms n=$n settle=$settle"

    fun idle(frames: Int): String = "DuoRiveOff idle frames=$frames"

    /** Emits [line] only while the probe is on; otherwise silent (and allocation-free). */
    fun emit(line: String) {
        if (!DuoProbe.enabled) return
        DuoProbe.riveOff(line)
    }

    fun token(t: Throwable): String =
        token(t.javaClass.simpleName + "_" + t.message.orEmpty())

    /** One line token: whitespace collapsed, bounded under 40 characters. */
    fun token(text: String): String {
        val flat = text.replace(Regex("\\s+"), "_").trim('_')
        return if (flat.isEmpty()) "none" else flat.take(39)
    }
}
