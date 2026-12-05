package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R34/B2 wiring pins for the restored 2.0.2 Duo panel/hand-off path.
 *
 * R32 (`ded0444`) replaced the 2.0.2 cross-fade with `PanelSingleOwner` and moved the shade ring out
 * of the header row; R34 DROPs that for Duo and restores [PanelHandoff] (ledger §1 "PanelHandoff
 * summary", §3 #178). The live host needs a SystemUI tree, so these pins lock the parts that must not
 * regress. The single-owner alpha policy itself is exercised behaviourally by
 * [DuoIconHostOneRingTest].
 */
class DuoIconHostPanelWiringTest {

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private fun host(): String = file(
        "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt"
    )

    private fun hook(): String = file(
        "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
    )

    /** The body of [signature] up to the next member, so an assertion cannot match a sibling. */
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
    fun `the 2_0_2 cross-fade hand-off is restored and the R32 single owner is gone`() {
        val code = host()
        assertTrue(code.contains("PanelHandoff.OutgoingLatch"))
        assertTrue(code.contains("PanelHandoff.horizontalHandoff"))
        assertTrue(code.contains("PanelHandoff.coverOrder"))
        assertTrue(code.contains("PanelHandoff.swapOrder"))
        assertTrue(code.contains("PanelHandoff.main("))
        assertTrue(code.contains("PanelHandoff.extra("))

        assertFalse("R32 PanelSingleOwner must not return", code.contains("PanelSingleOwner"))
        assertFalse("R32 PanelMode must not return", code.contains("PanelMode"))
        assertFalse("R32 PanelVisibility must not return", code.contains("PanelVisibility"))
    }

    @Test
    fun `a one-arg panel owner drives the hand-off policy`() {
        val code = host()
        assertTrue(code.contains("fun setPanelOwner(owner: String?)"))
        assertFalse("the R32 fraction overload must not return", code.contains("setPanelOwner(owner: String?, fraction: Float)"))

        val collapsed = body(code, "fun onPanelCollapsed(")
        assertTrue("the collapse must start the 2.0.2 hand-off", collapsed.contains("collapseHandoff"))
        val setOwner = body(code, "fun setPanelOwner(")
        assertTrue("a new expansion owns the seat again", setOwner.contains("drawOrder.onExpand()"))
    }

    @Test
    fun `the shade ring attaches inside the header row through attachExtraView`() {
        val code = host()
        // 2.0.2 route: attachShadeHeader -> attachShadeCluster -> attachExtraView, i.e. the element is
        // added into the header_container row, not as a direct qs_frame child (ledger §4).
        assertTrue(code.contains("fun attachShadeHeader("))
        assertTrue(code.contains("fun attachShadeCluster("))
        assertTrue(code.contains("private fun attachExtraView("))
    }

    @Test
    fun `the hook feeds D1-A from the aggregate panel edges`() {
        val code = hook()
        // R36b-P2b: the Duo panel path is one volatile flag; the vendor owns visibility/alpha.
        assertTrue(
            "both panel paths must feed the D1-A flag",
            code.split("duoRuntime?.onPanelOpen(").size - 1 >= 2
        )
        assertFalse("no R32 fraction callback may return", code.contains("setPanelOwner(owner, fraction)"))
        assertTrue("the pull boundaries stay reachable", code.contains("DuoProbe.onPanel("))
    }
}
