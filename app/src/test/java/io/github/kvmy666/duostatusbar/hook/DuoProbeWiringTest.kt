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
    fun `both panel paths gate the hand-off on the probe flag and feed pull boundaries`() {
        val hook = code("DuoHook.kt")
        assertTrue("the panel hand-off gate must be checked", hook.contains("DuoProbe.handoffOff"))
        assertTrue(
            "both panel paths must call onPanel",
            hook.countOf("DuoProbe.onPanel(") >= 2
        )
        assertTrue("the hand-off experiment must be logged", hook.contains("DuoProbe.noteHandoffOff()"))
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
}
