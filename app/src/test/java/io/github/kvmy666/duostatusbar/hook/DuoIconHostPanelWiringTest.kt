package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R32 wiring pins for the Duo single-owner transition.
 *
 * The live host needs a SystemUI tree, so these source pins lock the parts that must not regress:
 * the panel path uses [PanelSingleOwner] and hard alpha writes only, the old cross-fade/slide machine
 * is no longer reachable, and the per-panel callback (not the aggregate boolean) settles the owner.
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
    fun `the Duo panel path no longer uses the cross-fade hand-off machine`() {
        val code = host()
        assertFalse("PanelHandoff must not be reachable from DuoIconHost", code.contains("PanelHandoff."))
        assertFalse(code.contains("horizontalHandoff"))
        assertFalse(code.contains("OutgoingLatch"))
        assertFalse(code.contains("coverOrder"))
        assertFalse(code.contains("collapseHandoff"))
    }

    @Test
    fun `the per-panel fraction drives the single-owner policy`() {
        val code = host()
        val setOwner = body(code, "fun setPanelOwner(")
        assertTrue(setOwner.contains("PanelSingleOwner.next"))
        assertTrue(setOwner.contains("panelFraction = fraction"))
        assertTrue(setOwner.contains("applyPanelMode"))

        val collapsed = body(code, "fun onPanelCollapsed(")
        assertTrue(collapsed.contains("collapsedSignal = true"))
        assertTrue(collapsed.contains("applyPanelMode"))
    }

    @Test
    fun `each row surface is toggled directly without touching the view tree`() {
        val code = host()
        val apply = body(code, "private fun applyPanelMode(")
        assertTrue(apply.contains("PanelSingleOwner.visibility"))
        assertTrue(apply.contains("applyMainVisibility"))
        assertTrue(apply.contains("\"qs header\""))
        assertTrue(apply.contains("\"shade header\""))
        assertTrue(apply.contains("\"keyguard bar\""))

        val main = body(code, "private fun applyMainVisibility(")
        assertTrue(main.contains("view.alpha = if (visible) 1f else 0f"))
        assertTrue(main.contains("setRenderActive"))

        for (member in listOf(apply, main, body(code, "private fun setSurfaceAlpha("))) {
            assertFalse("a transition must not add a row element", member.contains("addView"))
            assertFalse("a transition must not remove a row element", member.contains("removeView"))
            assertFalse("a transition must not write LayoutParams", member.contains("layoutParams"))
            assertFalse("a transition must not slide a row element", member.contains("translationX"))
        }
    }

    @Test
    fun `the main copy is immediate on both panel edges`() {
        val code = host()
        val visible = body(code, "fun setMainBarVisible(")
        assertFalse("the old 100 ms/320 ms hand-off fade must not return", visible.contains("Fade"))
        assertTrue(visible.contains("applyMainVisibility(visible)"))
        assertTrue(visible.contains("applyPanelMode(panelMode, force = true)"))
    }

    @Test
    fun `a one-arg attach or rebuild keeps the live fraction and never assumes settled`() {
        val code = host()
        val setOwner = body(code, "fun setPanelOwner(")
        assertTrue(
            "the one-arg path must derive from the live panel state",
            setOwner.contains("PanelSingleOwner.rebuildFraction")
        )
        assertFalse(
            "a rebuild must not default to a settled 1.0 fraction",
            setOwner.contains("?: 1f") || setOwner.contains("?: 1F")
        )

        val policy = body(code, "fun rebuildFraction(")
        assertTrue(policy.contains("owner == null"))
        assertTrue(policy.contains("liveFraction"))
    }

    @Test
    fun `the aggregate coverage boolean is only a fallback for ROMs without the panel fraction`() {
        val code = hook()
        assertTrue(
            "the per-panel callback must pass the fraction",
            code.contains("host?.setPanelOwner(owner, fraction)")
        )
        val fallback = code.indexOf("if (!panelHookInstalled) {")
        assertTrue("the coverage edges must be gated on the missing panel hook", fallback >= 0)
        val section = code.substring(fallback, minOf(code.length, fallback + 400))
        assertTrue(section.contains("host?.setMainBarVisible(false)"))
        assertTrue(section.contains("host?.onPanelCollapsed()"))
    }
}
