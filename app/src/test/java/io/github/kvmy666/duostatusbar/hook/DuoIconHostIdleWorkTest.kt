package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R34/B2: no per-layout birth rescan on the Duo path.
 *
 * R32b/R32c walked the shade window and re-applied row hides from the layout listener
 * (`ensureShadeRowsBirth`); the ledger DROPs that for Duo (ledger §3 #181/#182) and keeps only the
 * 2.0.2 cheap re-hide. Part A's reflection caching is a separate lane; this pins the Duo listener so a
 * later edit cannot reintroduce a full walk on every layout pass.
 */
class DuoIconHostIdleWorkTest {

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private fun body(code: String, signature: String): String {
        val start = code.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val rest = code.substring(start + signature.length)
        val end = listOf("\n    /**", "\n    private ", "\n    fun ", "\n    internal ", "\n    val ")
            .map { rest.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull() ?: rest.length
        return rest.substring(0, end)
    }

    @Test
    fun `the Duo host has no birth-scan counters or discovery`() {
        val host = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt")
        for (removed in listOf(
            "ensureShadeRowsBirth",
            "shadeRowDiscovery",
            "shadeRowHideApply",
            "resetIdleWorkCounters",
            "IosV3RowDiscovery"
        )) {
            assertFalse("$removed must not be in the Duo host (ledger §3 #182)", host.contains(removed))
        }
    }

    @Test
    fun `the shade layout listener re-hides cheaply and never walks the tree`() {
        val hook = file("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt")
        val listener = body(hook, "private fun addShadeLayoutListener(")
        assertTrue("the listener must use the change-only re-hide", listener.contains("reapplyHidingIfNeeded"))
        for (removed in listOf("ensureShadeRowsBirth", "IosV3RowDiscovery", "reassertShadeRows")) {
            assertFalse("$removed must not run on a layout pass (ledger §3 #182)", listener.contains(removed))
        }
    }
}
