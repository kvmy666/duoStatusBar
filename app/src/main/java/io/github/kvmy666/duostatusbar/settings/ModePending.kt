package io.github.kvmy666.duostatusbar.settings

import io.github.kvmy666.duostatusbar.R

/**
 * R36b-P1: the optional `modePending=<duo|ios|off>` token the module appends to its status line while a
 * saved Duo/iOS/off change is waiting for a System UI restart.
 *
 * This is pure and Context-free so the parsing can be unit-tested without Android. An absent, malformed
 * or unknown value means "no notice" (null), never a guessed mode: the app must not tell the user to
 * restart for a field it cannot read.
 */
object ModePending {

    const val DUO = "duo"
    const val IOS = "ios"
    const val OFF = "off"

    /**
     * The token is a whole `key=value` field in the ` · `-separated status line, so it must sit at the
     * start of the line or right after a separator, and its value must end at the next separator or the
     * line end. That keeps `xmodePending=duo` and `modePending=duoExtra` from matching.
     *
     * `none` is accepted defensively: an older or alternate module spelling must still read as off.
     */
    private val FIELD = Regex("""(?:^| · )modePending=(duo|ios|off|none)(?= · |$)""")

    /**
     * The pending mode tag ([DUO], [IOS] or [OFF]) from [status], or null when the field is absent or
     * malformed. `none` normalises to [OFF].
     */
    fun read(status: String?): String? {
        val value = FIELD.find(status ?: return null)?.groupValues?.getOrNull(1) ?: return null
        return when (value) {
            DUO, IOS -> value
            OFF, "none" -> OFF
            else -> null
        }
    }

    /** The label resource for [tag]; an unknown tag reads as off, the safe non-restarting mode. */
    fun labelRes(tag: String): Int = when (tag) {
        DUO -> R.string.mode_pending_duo
        IOS -> R.string.mode_pending_ios
        else -> R.string.mode_pending_off
    }
}
