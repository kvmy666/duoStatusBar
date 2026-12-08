package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R39-KG item 2: a live iOS mode opens the diagnostics gate on every UI family, including a family
 * that was misdetected as OxygenOS (realme RMX5210 A17: `id=oxygenos`, `iosMode=true`). Duo mode on
 * OxygenOS (`iosMode=false`) stays closed exactly as before, even with every hide toggle set.
 */
class IosDiagGateTest {

    @Test
    fun `ios mode opens the gate on a misdetected oxygenos family`() {
        assertTrue(
            IosDiagGate.enabled(
                "oxygenos",
                iosMode = true,
                hideOtherIcons = false,
                hiddenStockIcons = ""
            )
        )
    }

    @Test
    fun `an oxygenos duo dump stays closed even with every hide toggle`() {
        assertFalse(
            IosDiagGate.enabled(
                "oxygenos",
                iosMode = false,
                hideOtherIcons = true,
                hiddenStockIcons = "battery"
            )
        )
    }

    @Test
    fun `ios mode opens the gate on a samsung family`() {
        assertTrue(
            IosDiagGate.enabled(
                "samsung",
                iosMode = true,
                hideOtherIcons = false,
                hiddenStockIcons = ""
            )
        )
    }
}
