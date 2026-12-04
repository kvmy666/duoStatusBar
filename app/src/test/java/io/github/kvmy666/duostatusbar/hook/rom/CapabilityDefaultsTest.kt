package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R20 Lane A/B1: the capability table's default resolution is frozen data.
 *
 * This is deliberately a pure table test: a failing assertion means a default changed, not that this
 * host lacks a ROM.
 */
class CapabilityDefaultsTest {

    @Test
    fun `aliases resolve through the same table`() {
        assertEquals("samsung", CapabilityTable.forFamily("oneui").family)
        assertEquals("coloros", CapabilityTable.forFamily("realme").family)
        assertEquals("oxygenos", CapabilityTable.forFamily("oneplus").family)

        assertTrue(CapabilityTable.isFastPath("oneplus"))
        assertTrue(CapabilityTable.isFastPath("oxygen"))
        assertFalse(CapabilityTable.isFastPath("realme"))
    }

    @Test
    fun `oxygenos fast path returns the same prebuilt instance`() {
        assertTrue(CapabilityTable.isFastPath("oxygenos"))

        val first = CapabilityTable.forFamily("oxygenos")
        val second = CapabilityTable.forFamily("oxygenos")
        assertSame("oxygenos must not be rebuilt on every lookup", first, second)
        assertEquals("oxygenos", first.family)
    }

    @Test
    fun `unknown family falls back to aosp`() {
        val unknown = CapabilityTable.forFamily("not-a-real-family")

        assertEquals("aosp", unknown.family)
        assertFalse(CapabilityTable.isFastPath("not-a-real-family"))
    }
}
