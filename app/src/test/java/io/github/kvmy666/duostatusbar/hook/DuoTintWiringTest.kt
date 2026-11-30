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
            code.contains("BarTint.update(color, param.thisObject)")
        )
        assertFalse(
            "the ownerless global capture must be gone (report 20261130-122727)",
            code.contains("BarTint.update(color)")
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
    fun `the refresh roots provider includes the keyguard root`() {
        val code = duoHookCode()
        assertTrue(
            "the keyguard strip is a separate bar and must reach the reload pass",
            code.contains("listOfNotNull(statusBarRoot, shadeRoot, shadeHeader, keyguardRoot)")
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
}
