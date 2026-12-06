package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R37: the adapter proof names an unmeasured id or shade strip without changing the `id=` grammar. */
class DiagAdapterProofTest {

    @Test
    fun `a fully measured adapter adds no proof line`() {
        assertNull(Diag.adapterProofLine(measured = true, shadeMeasured = true))
    }

    @Test
    fun `an unmeasured id and shade strip each say unverified`() {
        assertEquals(
            "adapter proof: ids=unverified shade=unverified",
            Diag.adapterProofLine(measured = false, shadeMeasured = false)
        )
        assertEquals(
            "adapter proof: ids=measured shade=unverified",
            Diag.adapterProofLine(measured = true, shadeMeasured = false)
        )
    }

    @Test
    fun `the id line carries measured and still matches the id regexp`() {
        val line = Diag.romIdLine(
            id = "aosp",
            label = "AOSP 17",
            measured = true,
            marker = ""
        )
        assertTrue(line, line.contains("id=aosp"))
        assertTrue(line, line.contains("measured=true"))
        val match = Regex("""\bid=(\S+)""").find(line)
        assertTrue("the frozen id= regex must still match: $line", match != null)
        assertEquals("aosp", match!!.groupValues[1])
    }
}
