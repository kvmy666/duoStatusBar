package io.github.kvmy666.duostatusbar.settings

/**
 * Reads the module's one-bit report that the shade and Quick Settings share a single header on this
 * phone.
 *
 * The flag travels in the compact status text as a `v3SharedShadeQs=<true|false|1|0>` field next to
 * the other `key=value` fields, separated by whitespace or `·`. Anything absent, malformed or
 * unrecognised is false: the preview must keep the Shade tab usable unless the module positively says
 * the ROM merged the two headers.
 */
internal object IosV3SharedShade {
    private val FIELD = Regex("(?:^|[\\s·])v3SharedShadeQs=([^\\s·]+)")

    fun parse(status: String?): Boolean {
        val value = status?.let { FIELD.find(it)?.groupValues?.get(1) } ?: return false
        return value == "true" || value == "1"
    }
}
