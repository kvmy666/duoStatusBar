package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The generic LTE -> 4G / LTE+ -> 4G+ label mapping.
 *
 * The owner request (One UI 9, build 129) is that the status bar says `4G` where the stock label says
 * `LTE`, and `4G+` for the plus/advanced spellings, while every generation the artboard already draws
 * is untouched. The mapper is keyed on the label string only, so it can never become a vendor rule.
 */
class IosDataLabelMappingTest {

    private fun normalize(label: String?) = IosDataLabelMapping.normalize(label)

    @Test
    fun `LTE spellings fold to 4G`() {
        assertEquals("4G", normalize("LTE"))
        assertEquals("4G", normalize("lte"))
        assertEquals("4G", normalize("  LTE  "))
        assertEquals("4G", normalize("LTE_CA"))
        assertEquals("4G", normalize("LTE-CA"))
        assertEquals("4G", normalize("lte_ca"))
    }

    @Test
    fun `plus and advanced spellings fold to 4G plus`() {
        assertEquals("4G+", normalize("LTE+"))
        assertEquals("4G+", normalize("lte+"))
        assertEquals("4G+", normalize("LTE-A"))
        assertEquals("4G+", normalize("lte-a"))
        assertEquals("4G+", normalize("LTE-A+"))
        assertEquals("4G+", normalize("LTE_CA+"))
        assertEquals("4G+", normalize("LTE-CA+"))
    }

    @Test
    fun `the drawn generations are unchanged`() {
        for (label in listOf("5G", "5G+", "3G", "H", "H+", "E", "G", "4G", "4G+")) {
            assertEquals(label, normalize(label))
            assertEquals(label, normalize(label.lowercase()))
        }
    }

    @Test
    fun `unknown and blank labels are rejected`() {
        assertNull(normalize(null))
        assertNull(normalize(""))
        assertNull(normalize("   "))
        assertNull(normalize("NR"))
        assertNull(normalize("LTE2"))
        assertNull(normalize("WIFI"))
    }

    @Test
    fun `the artboard can draw 4G plus`() {
        assertTrue("4G+ must render", IosGeometry.DataLabel.supports("4G+"))
        assertTrue("4G+ must have an ink width", IosGeometry.DataLabel.widthOf("4G+")!! > 0f)
    }

    @Test
    fun `the V2 label table emits the normalized labels`() {
        val samsung = IosResourceNames.specs("samsung")
        assertEquals("4G", samsung.first { it.name == "stat_sys_data_connected_lte" }.label)
        assertEquals("4G", samsung.first { it.name == "ic_lte_mobiledata" }.label)
        assertEquals("4G+", samsung.first { it.name == "stat_sys_data_connected_lte_plus" }.label)
        assertEquals("4G+", samsung.first { it.name == "ic_lte_plus_mobiledata" }.label)
        // Only 4G/5G have a plus glyph; a 3G/H plus keeps its base label.
        assertEquals("3G", samsung.first { it.name == "stat_sys_data_connected_3g_plus" }.label)
        assertEquals("3G", samsung.first { it.name == "stat_sys_data_connected_h_plus" }.label)
    }
}
