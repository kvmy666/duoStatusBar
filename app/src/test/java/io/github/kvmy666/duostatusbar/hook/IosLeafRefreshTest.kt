package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R25 L2-1: the slot leaves that carry Wi-Fi / cell / data-type are ordinary ImageViews, not
 * `StatusBarIconView`s. The measured layouts are
 * `reverse/decoded/samsung/res/layout/samsung_status_bar_wifi_group_inner.xml:10`
 * (`wifi_signal`), `.../samsung_status_bar_mobile_signal_group_inner.xml:10,16`
 * (`mobile_type`, `mobile_signal`); the runtime tree shows them as `AnimatedImageView`/`ImageView`
 * (`duo-report-20261130-182617/diagnostics-dump.txt:133-156`,
 * `duo-report-20261129-194635/diagnostics.txt:814,831`).
 *
 * Pure rules, so a plain JUnit test never initialises Android.
 */
class IosLeafRefreshTest {

    @Test
    fun `the measured leaf ids map to their roles`() {
        assertEquals(IosLeafRole.WIFI, iosLeafRole("wifi_signal"))
        assertEquals(IosLeafRole.CELL, iosLeafRole("mobile_signal"))
        assertEquals(IosLeafRole.DATA_TYPE, iosLeafRole("mobile_type"))
    }

    @Test
    fun `battery the status dot an unknown id and null are not leaves`() {
        for (name in listOf("battery", "status_bar_dot", "wifi_combo", "mobile_combo", "", "wifi", null)) {
            assertNull(name, iosLeafRole(name))
        }
        // The measured names are lower-case resource entries; a case variant must not match by accident.
        assertNull(iosLeafRole("WIFI_SIGNAL"))
    }

    @Test
    fun `an active engine reloads only mapped or glyph leaves`() {
        assertTrue(shouldReloadLeaf(engineActive = true, mapped = true, glyph = false, id = 42))
        assertFalse(shouldReloadLeaf(engineActive = true, mapped = false, glyph = false, id = 42))
        // A glyph already on the view must reload even when the id did not resolve in the map.
        assertTrue(shouldReloadLeaf(engineActive = true, mapped = false, glyph = true, id = 42))
    }

    @Test
    fun `a stock engine restores every leaf that still has an id`() {
        assertTrue(shouldReloadLeaf(engineActive = false, mapped = false, glyph = false, id = 42))
    }

    @Test
    fun `a leaf without an id is never touched`() {
        assertFalse(shouldReloadLeaf(engineActive = false, mapped = false, glyph = false, id = 0))
        assertFalse(shouldReloadLeaf(engineActive = false, mapped = false, glyph = true, id = 0))
        assertFalse(shouldReloadLeaf(engineActive = true, mapped = true, glyph = false, id = -1))
    }
}
