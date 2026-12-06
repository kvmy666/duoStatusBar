package io.github.kvmy666.duostatusbar.hook

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37 B2 wiring: both hide routes feed the same bounded probe, and the Duo proof reaches the dump
 * through the existing `duoRows` list rather than a new surface.
 */
class DuoHideProofWiringTest {

    private fun code(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText().lineSequence().map { it.substringBefore("//") }.joinToString("\n")
    }

    @Test
    fun `duo applyHiding schedules the probe and diagnosticRows publishes it`() {
        val runtime = code("src/main/java/io/github/kvmy666/duostatusbar/hook/DuoRuntime.kt")
        assertTrue(
            "applyHiding must capture the width and schedule the probe",
            runtime.contains("DuoHideProof.probeNow")
        )
        assertTrue(
            "the proof line must be published through diagnosticRows",
            Regex("""diagnosticRows\(\)[\s\S]*hideProofBySurface""").containsMatchIn(runtime)
        )
    }

    @Test
    fun `the v3 ignored-slot route reuses the same probe`() {
        val hide = code("src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosV3HideRoute.kt")
        assertTrue("the v3 route must reuse DuoHideProof", hide.contains("DuoHideProof.probeNow"))
    }
}
