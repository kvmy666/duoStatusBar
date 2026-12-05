package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R36 P0 source pins: the probe must be wired from the real lifecycle and hot paths, and the panel
 * hand-off experiment must be reachable without changing the default path.
 */
class DuoProbeWiringTest {

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private fun code(name: String): String =
        file("src/main/java/io/github/kvmy666/duostatusbar/hook/$name")

    private fun String.countOf(needle: String): Int {
        var count = 0
        var index = indexOf(needle)
        while (index >= 0) {
            count++
            index = indexOf(needle, index + needle.length)
        }
        return count
    }

    @Test
    fun `the hook reads the switch on start and on a settings change`() {
        val hook = code("DuoHook.kt")
        assertTrue(
            "start() must apply the probe",
            hook.contains("DuoProbe.apply(ctx, lp.classLoader)")
        )
        assertTrue(
            "start() and settingsApply must both read the switch",
            hook.countOf("DuoProbe.apply(ctx, lp.classLoader)") >= 2
        )
        assertTrue("the probe switch is DuoProbe.KEY", code("DuoProbe.kt").contains("const val KEY"))
    }

    @Test
    fun `both panel paths feed D1-A and the pull boundaries`() {
        val hook = code("DuoHook.kt")
        assertTrue(
            "both panel paths must feed the D1-A flag",
            hook.countOf("duoRuntime?.onPanelOpen(") >= 2
        )
        assertTrue(
            "both panel paths must call onPanel",
            hook.countOf("DuoProbe.onPanel(") >= 2
        )
        // The legacy hand-off experiment still lives in the legacy host until P2e.
        assertTrue("the hand-off experiment stays reachable", code("DuoProbe.kt").contains("noteHandoffOff"))
    }

    @Test
    fun `the icon host is timed and its battery and rows are registered`() {
        val host = code("DuoIconHost.kt")
        assertTrue(host.contains("DuoProbe.timeHandler(\"onStatusIconAdded\")"))
        assertTrue(host.contains("DuoProbe.timeHandler(\"reapplyHidingIfNeeded\")"))
        assertTrue(host.contains("DuoProbe.registerBattery("))
        assertTrue(host.contains("DuoProbe.registerRow("))
        assertTrue(host.contains("DuoProbe.unregisterRow("))
    }

    @Test
    fun `the rive renderer reports a snapshot per real content change`() {
        val rive = code("DuoRiveView.kt")
        assertTrue(rive.contains("DuoProbe.snapshot("))
    }

    @Test
    fun `stock icon walking and reflection are counted`() {
        val key = code("StockIconKey.kt")
        assertTrue(key.contains("DuoProbe.addReflection("))
        assertTrue(key.contains("DuoProbe.addWalked("))

        val hider = code("StockIconHider.kt")
        assertTrue(hider.contains("DuoProbe.registerBattery("))
        assertTrue(hider.contains("DuoProbe.addWalked("))
    }

    @Test
    fun `showSurfaceOwner keeps every row at alpha 1 when the hand-off is off`() {
        val host = code("DuoIconHost.kt")
        val start = host.indexOf("fun showSurfaceOwner()")
        assertTrue("showSurfaceOwner must exist", start >= 0)
        val body = host.substring(start, minOf(host.length, start + 400))
        assertTrue(
            "showSurfaceOwner must return early at hand-off value 3",
            body.contains("if (DuoProbe.handoffOff) return")
        )
    }

    @Test
    fun `the coverage callback only feeds the probe when the per-panel hook is absent`() {
        val hook = code("DuoHook.kt")
        val call = "DuoProbe.onPanel(if (expanded) \"panel\""
        val index = hook.indexOf(call)
        assertTrue("the coverage path must still feed the probe", index >= 0)
        val before = hook.substring(maxOf(0, index - 120), index)
        assertTrue(
            "the coverage onPanel call must be gated on !panelHookInstalled",
            before.contains("if (!panelHookInstalled)")
        )
    }
}
