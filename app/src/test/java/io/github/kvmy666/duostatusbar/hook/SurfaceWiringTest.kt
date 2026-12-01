package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R27-L2 wiring gates. The surface decisions themselves are pure and tested in [SurfaceRegistryTest];
 * these assertions prove the production paths actually call them (the hook bodies only run in SystemUI).
 */
class SurfaceWiringTest {

    @Test
    fun `attach replaces an element from a previous window`() {
        val code = source("DuoIconHost.kt")
        assertTrue(
            "attach must decide KEEP/STALE from the element's window, not from element != null",
            code.contains("LiveApply.attachAction(element != null, pendingRebuild, sameWindow)")
        )
        assertTrue("the stale branch must exist", code.contains("LiveAttachAction.STALE"))
        assertTrue("the home surface must be recorded", code.contains("StatusSurface.HOME"))
        assertTrue("one element per surface", code.contains("claimSurface(StatusSurface.HOME, candidate)"))
    }

    @Test
    fun `a later shade window and a re-inflated keyguard strip are re-adopted`() {
        val code = source("DuoHook.kt")
        assertFalse(
            "adoptShadeWindow must not ignore later shade windows",
            code.contains("if (shadeRoot != null) return")
        )
        assertTrue("adoptShadeWindow must refresh the keyguard root", code.contains("refreshKeyguardRoot(view)"))
        assertTrue("the shade layout pass must refresh it too", code.contains("refreshKeyguardRoot(shade)"))
        assertTrue("the home root must be recorded", code.contains("adoptHomeRoot("))
    }

    @Test
    fun `the host defines and adopts the QS surface`() {
        val code = source("DuoIconHost.kt")
        assertTrue("the QS surface must be named", code.contains("StatusSurface.QS"))
        assertTrue(
            "the qs header slot must map to the QS surface",
            code.contains("surfaceForSlot(slotName)")
        )
    }

    @Test
    fun `the battery has no process-global last tint`() {
        val code = source("IosBatteryV2.kt")
        assertFalse("lastTint must be gone", code.contains("lastTint ="))
        assertFalse("controllerFor must not apply a state tint", code.contains("state.tint"))
        assertTrue(
            "a callback must normalize to the monochrome contract",
            code.contains("BarTint.monochrome(color)")
        )
    }

    @Test
    fun `the hiders are labelled with the surface that owns them`() {
        val code = source("DuoIconHost.kt")
        assertTrue(
            "the main bar hider must name the home surface",
            code.contains("StockIconHider(dualSimKeepKeys, StatusSurface.HOME.wire)")
        )
        assertTrue(
            "each extra hider must name its own surface",
            code.contains("StockIconHider(dualSimKeepKeys, surfaceForSlot(name).wire)")
        )
        assertTrue(
            "the dump needs the merged hide facts",
            code.contains("internal fun hideFactsForDiagnostics(): List<HideSlotFact>")
        )
        assertTrue(
            "the dump needs the host-owned registry snapshot",
            code.contains(
                "internal fun surfaceSnapshotForDiagnostics(): List<SurfaceSnapshot> = surfaces.snapshot()"
            )
        )
    }

    @Test
    fun `the battery tint hook observes the callback source`() {
        val code = source("IosBatteryV2.kt")
        assertTrue(
            "the battery hook must report the method that delivered the tint",
            code.contains("BarTint.observationOf(param.args, param.method.name)")
        )
        assertTrue(
            "the observation must reach the commit record",
            code.contains("BarTint.update(color, param.thisObject, observation = observation)")
        )
    }

    @Test
    fun `a lone recorded surface at the window root is rejected`() {
        val code = source("BarTint.kt")
        assertFalse(
            "the single-surface-at-root acceptance must be gone",
            code.contains("bestDepth == 0) sameRoot")
        )
        assertTrue(
            "the root-level candidates must be limited to the probe's own subtree",
            code.contains("best.filter { isDescendantOrSelf(it.first, probe) }")
        )
    }

    /** Reads a source file with line comments stripped, so a comment naming an old call cannot pass. */
    private fun source(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$name not found from ${File(".").absolutePath}")
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }
}
