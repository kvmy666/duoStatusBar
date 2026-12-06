package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * L2: the tint hook must key its capture per surface, and the redraw must be wired once.
 *
 * Report 20261130-122727 measured three independent `StatusBarIconView` bars in one process (main,
 * keyguard, shade header); the ownerless `BarTint.update(color)` let the last callback win for all of
 * them. This is a source-level check because the hook body only runs inside SystemUI.
 */
class DuoTintWiringTest {

    @Test
    fun `the tint hook records the per-surface owner`() {
        val code = duoHookCode()
        assertTrue(
            "the hook must pass the StatusBarIconView as the surface owner",
            code.contains("BarTint.update(color, param.thisObject")
        )
        assertFalse(
            "the ownerless global capture must be gone (report 20261130-122727)",
            code.contains("BarTint.update(color)")
        )
    }

    @Test
    fun `the tint hook observes the callback source instead of hardcoding it`() {
        val code = duoHookCode()
        assertTrue(
            "the source must be the hooked method's own name",
            code.contains("BarTint.observationOf(param.args, param.method.name)")
        )
        assertTrue(
            "the observation must reach the commit record",
            code.contains("BarTint.update(color, param.thisObject, observation = observation)")
        )
    }

    @Test
    fun `the keyguard root and surface snapshot are exposed for diagnostics`() {
        val code = duoHookCode()
        assertTrue(
            "the dump needs the keyguard root the hook resolved",
            code.contains("internal fun keyguardRootForDiagnostics(): View? = keyguardRoot")
        )
        assertTrue(
            "the dump needs the hook-owned registry snapshot",
            code.contains(
                "internal fun surfaceSnapshotForDiagnostics(): List<SurfaceSnapshot> = surfaces.snapshot()"
            )
        )
    }

    @Test
    fun `the settled redraw is registered once after the hook`() {
        val code = duoHookCode()
        assertTrue(
            "a per-surface settle commit must redraw the Duo element",
            code.contains("BarTint.setSettledListener")
        )
    }

    @Test
    fun `the keyguard surface resolver includes the keyguard root`() {
        val code = duoHookCode()
        assertTrue(
            "the keyguard strip is a separate bar and must reach the v3 keyguard surface",
            code.contains("IosV3Surface.KEYGUARD -> keyguardHeader")
        )
        assertTrue(
            "the keyguard surface must derive from the stored keyguard root",
            code.contains("keyguardRoot ?: shadeRoot?.let { resolveKeyguardRoot(it) }")
        )
    }

    @Test
    fun `the AOSP coverage edge does not register surfaces or reseed the tint`() {
        val code = duoHookCode()
        // R37-REL: 154's on-screen behaviour is frozen here. The coverage edge may only advance the
        // panel state; it must not add a tint surface, reseed the registry or redraw the element.
        val coverage = code.substringAfter("if (!features.duoRuntime) return@onMain")
            .substringBefore("} catch (t: Throwable)")
        assertFalse(
            "the coverage edge must not register row tint surfaces",
            coverage.contains("registerRowTintSurfaces")
        )
        assertFalse(
            "the coverage edge must not reseed the tint registry",
            coverage.contains("reseedRegisteredSurfaces")
        )
        assertFalse(
            "the coverage edge must not redraw the element",
            coverage.contains("onBarAppearanceChanged")
        )
    }

    @Test
    fun `the Duo panel edge only moves panel state, never re-hides`() {
        val body = duoRuntimeCode()
            .substringAfter("fun onPanelOpen(open: Boolean)")
            .substringBefore("private fun refreshKeyguardHidden")
        assertFalse(
            "the panel edge must not re-apply the container hide list",
            body.contains("reapplyHiding")
        )
        assertFalse(
            "the panel edge must not post a delayed hide reassert",
            body.contains("panelHideReassert")
        )
    }

    /** Reads DuoHook.kt with line comments stripped, so a comment naming an old call cannot pass. */
    private fun duoHookCode(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }

    /** Reads DuoRuntime.kt with line comments stripped, for the panel-edge source check. */
    private fun duoRuntimeCode(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoRuntime.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoRuntime.kt not found from ${File(".").absolutePath}")
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }
}
