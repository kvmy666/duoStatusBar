package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R34/B2: [DuoStockHold] leaves the Duo path but stays for iOS v3.
 *
 * The b102 dumps show the home/keyguard/shade stock battery already INVISIBLE with its real frame and
 * no hold was needed (ledger §1 "DuoStockHold decision"); the 2.0.2 hide path is
 * [StockIconHider.hideKeepLayout]/`hideSlotStock`. [DuoStockHold] itself is still checked by
 * `v3/IosV3Ink.kt:80`, so the class must remain in the tree.
 */
class DuoIconHostStockHoldTest {

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun `the Duo host and hook do not call DuoStockHold`() {
        val host = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt")
        val hook = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt")
        assertFalse("DuoStockHold must not be used by the Duo host (ledger §1)", host.contains("DuoStockHold"))
        assertFalse("DuoStockHold must not be used by the Duo hook (ledger §1)", hook.contains("DuoStockHold"))
    }

    @Test
    fun `the 2_0_2 hide path keeps the stock battery laid out`() {
        val host = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt")
        assertTrue(host.contains("hideKeepLayout"))
        assertTrue(host.contains("hideSlotStock"))
    }

    @Test
    fun `DuoStockHold stays in the tree for iOS v3`() {
        val hold = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoStockHold.kt")
        assertTrue("the class must still exist", hold.contains("object DuoStockHold"))
        val ink = file("src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosV3Ink.kt")
        assertTrue("v3 still checks the hold", ink.contains("DuoStockHold.holds"))
    }
}
