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
    fun `the host adopts and seeds the surfaces it attaches`() {
        val code = source("DuoIconHost.kt")
        assertTrue(
            "every adoption must also register a tint surface",
            code.contains("BarTint.registerSurface(root)")
        )
        assertTrue("the home root is seeded before the element", code.contains("BarTint.seedSurface(windowRoot)"))
        assertTrue(
            "the keyguard strip is adopted from the actual target",
            code.contains("adoptSurfaceIfMissing(surfaceForSlot(name), target)")
        )
        assertTrue(
            "the QS/shade cluster is adopted from the actual cluster",
            code.contains("adoptSurfaceIfMissing(surfaceForSlot(slotName), cluster)")
        )
        assertTrue(
            "the shared attach body seeds the stock container",
            code.contains("adoptSurfaceIfMissing(surfaceForSlot(name), stock)")
        )
        assertTrue(
            "the helper registers and seeds every actual container",
            code.contains("BarTint.registerSurface(root)") && code.contains("BarTint.seedSurface(root)")
        )
    }

    @Test
    fun `tintProbeFor is exposed and maps the main and extra elements`() {
        val code = source("DuoIconHost.kt")
        assertTrue(
            "the monitor needs a per-element surface probe",
            code.contains("internal fun tintProbeFor(element: DuoElement): View?")
        )
        assertTrue("the main pair probes the home root", code.contains("surfaces.root(StatusSurface.HOME)"))
        assertTrue(
            "an extra pair probes its own slot surface",
            code.contains("surfaces.root(surfaceForSlot(slot.name))")
        )
        assertTrue("the host exposes a force reseed", code.contains("internal fun reseedSurfaceTints()"))
    }

    @Test
    fun `the panel edge reseeds every surface and redraws`() {
        val hook = source("DuoHook.kt")
        assertTrue(
            "a panel edge must force-seed the registered surfaces",
            hook.contains("BarTint.reseedRegisteredSurfaces()")
        )
        assertTrue(
            "attachExtraBars must reseed through the host",
            hook.contains("host.reseedSurfaceTints()")
        )
        assertTrue(
            "the home element must follow the new tint",
            hook.contains("monitor?.onBarAppearanceChanged()")
        )
        assertTrue(
            "a new keyguard root is registered",
            hook.contains("BarTint.registerSurface(next)")
        )
        assertTrue(
            "a new keyguard root is seeded",
            hook.contains("BarTint.seedSurface(next)")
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
