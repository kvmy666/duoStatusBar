package io.github.kvmy666.duostatusbar.hook.rom

import io.github.kvmy666.duostatusbar.hook.Diag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R43-B item 4: the attached OS build, not a frozen profile note, must name the major version.
 *
 * The report `/home/abdulkarim/duoStatusBar/.pm/evidence/u1210c/r/20261210-000914-7119175037669701358/diagnostics.txt`
 * printed `INCREMENTAL=OS4.0.4.0.XOJCNXM` (line 103) beside `notes=measured on HyperOS 3 ...`
 * (line 110), and the same pairing is in u1210e (diagnostics.txt:88,95) and u1210d
 * (diagnostics.txt:124,131). The note is history; the `id=` line must carry the derived version.
 */
class RomVersionTest {

    @Test
    fun `hyperos derives the major from an OS incremental`() {
        assertEquals("HyperOS 4", RomVersion.derived("hyperos", "OS4.0.4.0.XOJCNXM"))
        assertEquals("HyperOS 3", RomVersion.derived("hyperos", "OS3.0.303.0.WOQEUXM"))
    }

    @Test
    fun `a non-OS incremental yields null`() {
        assertNull(RomVersion.derived("hyperos", "CP2A.260605.016"))
        assertNull(RomVersion.derived("hyperos", ""))
        assertNull(RomVersion.derived("hyperos", "OS"))
    }

    @Test
    fun `a non-hyperos adapter id yields null`() {
        assertNull(RomVersion.derived("oxygenos", "OS4.0.4.0.XOJCNXM"))
        assertNull(RomVersion.derived("aosp", "OS4.0.4.0.XOJCNXM"))
    }

    @Test
    fun `derivation is deterministic over one hundred runs`() {
        repeat(100) {
            assertEquals("HyperOS 4", RomVersion.derived("hyperos", "OS4.0.4.0.XOJCNXM"))
            assertNull(RomVersion.derived("oxygenos", "CPH2747_16.0.0.0"))
        }
    }

    @Test
    fun `the id line carries the version only when it is present`() {
        val withVersion = Diag.romIdLine(
            id = "hyperos",
            label = "HyperOS / MIUI",
            measured = true,
            marker = "",
            version = "HyperOS 4"
        )
        assertTrue(withVersion, withVersion.contains("id=hyperos"))
        assertTrue(withVersion, withVersion.endsWith(" version=HyperOS 4"))

        val withoutVersion = Diag.romIdLine(
            id = "oxygenos",
            label = "OxygenOS / OnePlus",
            measured = true,
            marker = "",
            version = null
        )
        assertFalse("other ROMs stay byte-identical: $withoutVersion", withoutVersion.contains("version="))
    }
}
