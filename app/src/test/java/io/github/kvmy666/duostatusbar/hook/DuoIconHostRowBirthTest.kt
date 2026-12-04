package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R34/B2: the R32b birth-row machinery is removed from the Duo path.
 *
 * R32b (`601305e`) added `ensureShadeRowsBirth`/`applyRowHide`/`reassertShadeRows` and per-row birth
 * hides, and R32c (`0f6a8f2`) made them once-per-row; the ledger marks both DROP for Duo (ledger §3
 * #178/#181/#182, §4). The restored 2.0.2 path creates the shade/keyguard copies through
 * `attachShadeCluster` -> `attachExtraView` and hides stock with `hideKeepLayout`/`hideSlotStock`.
 *
 * The live host needs a SystemUI tree for the Robolectric shape, so these are source pins.
 */
class DuoIconHostRowBirthTest {

    private fun host(): String = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt")
    private fun hook(): String = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt")

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun `the R32 birth-row discovery and hide pass are gone from the host`() {
        val code = host()
        for (removed in listOf(
            "ensureShadeRowsBirth",
            "applyRowHide",
            "reassertShadeRows",
            "hideRowSlots",
            "birthRow",
            "IosV3RowDiscovery"
        )) {
            assertFalse("$removed must not be in the Duo host (ledger §3 #181/#182)", code.contains(removed))
        }
    }

    @Test
    fun `the hook does not drive a per-layout birth rescan`() {
        val code = hook()
        for (removed in listOf("ensureShadeRowsBirth", "applyRowHide", "reassertShadeRows")) {
            assertFalse("$removed must not be in the Duo hook (ledger §3 #178)", code.contains(removed))
        }
    }

    @Test
    fun `the 2_0_2 in-row attach and hide path is present`() {
        val code = host()
        assertTrue(code.contains("fun attachShadeCluster("))
        assertTrue(code.contains("private fun attachExtraView("))
        assertTrue(code.contains("hideKeepLayout"))
        assertTrue(code.contains("hideSlotStock"))
    }
}
