package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.hook.rom.CapabilityTable

/**
 * The R26 contract gate (logging-upgrade.md §2.2).
 *
 * Every new line is emitted when iOS mode is active (on any UI family), or when the family is not
 * OxygenOS and a hide toggle is active. On a Duo OxygenOS dump (`iosMode=false`) the gate is false
 * before any read, so the frozen dump stays byte-for-byte identical. A live iOS mode opens the gate even
 * when the adapter misdetected the ROM as OxygenOS (realme RMX5210 A17: `id=oxygenos`, `iosMode=true`,
 * no verdict emitted). Pure Kotlin, no Android imports, so the gate is unit-tested without a device.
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
        // R39-KG item 2: iOS being active is the strongest fact, so it is checked before the family.
        // The old order returned false for a misdetected OxygenOS while iOS was attaching/hiding, which
        // dropped the `ios verdict:` line from the dump (realme RMX5210 A17 evidence).
        if (iosMode) return true
        if (isOxygenos(family)) return false
        return hideOtherIcons || hiddenStockIcons.isNotBlank()
    }
}
