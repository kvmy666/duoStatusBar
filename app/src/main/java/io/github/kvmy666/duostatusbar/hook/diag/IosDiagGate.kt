package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.hook.rom.CapabilityTable

/**
 * The R26 contract gate (logging-upgrade.md §2.2).
 *
 * Every new line is emitted only when the family is not OxygenOS **and** iOS mode or a hide toggle is
 * active. On a healthy OxygenOS dump the gate is false before any read, so the frozen dump stays
 * byte-for-byte identical. Pure Kotlin, no Android imports, so the gate is unit-tested without a device.
 */
internal object IosDiagGate {

    /**
     * True when [family] resolves to the canonical OxygenOS object or one of its aliases. The aliases
     * (`oneplus`/`oxygen`) come from the capability table so a report never bypasses the frozen-dump
     * gate on a spelling difference.
     */
    fun isOxygenos(family: String): Boolean = CapabilityTable.isFastPath(family)

    fun enabled(
        family: String,
        iosMode: Boolean,
        hideOtherIcons: Boolean,
        hiddenStockIcons: String
    ): Boolean {
        if (isOxygenos(family)) return false
        return iosMode || hideOtherIcons || hiddenStockIcons.isNotBlank()
    }
}
