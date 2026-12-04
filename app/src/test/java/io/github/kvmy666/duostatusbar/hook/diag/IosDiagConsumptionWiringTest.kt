package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R27 MERGE 3b wiring gates: the production paths must consume the producers that lane 1 added, not
 * re-read private state or parse diagnostic text. Behaviour is covered by the producer and assembler
 * unit tests; these assertions prove the real call sites are wired (the hook bodies only run in SystemUI).
 */
class IosDiagConsumptionWiringTest {

    @Test
    fun `the tint snapshot reads the producer not the private map`() {
        val code = source("diag/IosTintSnapshot.kt")
        assertTrue("must use the producer snapshot", code.contains("BarTint.diagnosticSnapshot()"))
        assertFalse("no reflection over BarTint", code.contains("getDeclaredField"))
        assertFalse("no hardcoded source", code.contains("\"onDarkChanged\""))
    }

    @Test
    fun `the assembler consumes hide facts counters and registries`() {
        val code = source("diag/IosDiagBlock.kt")
        assertTrue("hide route uses the recorded fact", code.contains("recordedRoute(recorded"))
        assertTrue("hide line uses the recorded culprit", code.contains("recorded?.culprit"))
        assertTrue(
            "battery installs derive from the v3 hide routes",
            code.contains("statuses.any { status -> status.hideRoutes[key] in V3_VISIBLE_ROUTES }")
        )
        assertTrue(
            "battery failures derive from the v3 hide failures",
            code.contains("status.hideFailures.any { it.startsWith(\"battery\") }")
        )
        assertTrue("the registry formatter is called", code.contains("IosDiagFormat.surfaceRegistry("))
        assertFalse("the battery regex is gone", code.contains("Regex(\"\\\\binstalls="))
        assertFalse("hide facts are not parsed from text", code.contains("parseBatteryCounts"))
    }

    @Test
    fun `diag threads the keyguard root and the recorded facts into the block`() {
        val code = source("Diag.kt")
        assertTrue("keyguard root has a collect parameter", code.contains("keyguardRoot: View?"))
        assertTrue("hide facts are threaded", code.contains("hideFacts,"))
        assertTrue("hook registry is threaded", code.contains("hookSurfaces,"))
        assertTrue("host registry is threaded", code.contains("hostSurfaces"))
        assertTrue("the surfaces resolver gets the direct root",
            code.contains("IosDiagBlock.surfaces(context, root, extraRoots, rom, keyguardRoot)"))
    }

    @Test
    fun `the reporter registration passes the live producers`() {
        val code = source("DuoHook.kt")
        assertTrue("the direct keyguard root is passed",
            code.contains("keyguardRootForDiagnostics()"))
        assertTrue("the hide ledger is passed", code.contains("hideFactsForDiagnostics()"))
        assertTrue("the hook registry is passed", code.contains("surfaceSnapshotForDiagnostics()"))
        assertTrue("the host registry is passed", code.contains("host?.surfaceSnapshotForDiagnostics()"))
    }

    /** Reads a source file under `hook/` with line comments stripped, so a comment cannot satisfy it. */
    private fun source(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$name not found from ${File(".").absolutePath}")
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }
}
