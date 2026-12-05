package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R36 P0/P2e source pins: the probe is wired from the real lifecycle and hot paths. P2e removed the
 * legacy injected host, so the battery probe now reports the host gate's own draws
 * ([io.github.kvmy666.duostatusbar.hook.v3.HostGateRegistry.drawCalls]/`lastDrawSize`) on a real state
 * change, never the stock battery's visibility.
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
    }

    @Test
    fun `the runtime registers rows and reports the host gate draws`() {
        val runtime = code("DuoRuntime.kt")
        assertTrue(runtime.contains("DuoProbe.registerRow("))
        assertTrue(runtime.contains("DuoProbe.unregisterRow("))
        assertTrue("the battery probe uses the host draw counters", runtime.contains("DuoProbe.batteryHost("))
        assertTrue(runtime.contains("gate.drawCalls(host)"))
        assertTrue(runtime.contains("gate.lastDrawSize(host)"))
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
