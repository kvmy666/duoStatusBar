package io.github.kvmy666.duostatusbar.hook.v3

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * R31g item 6 static gate: the v3 production engine hosts the block inside the stock battery view.
 * There is no inserted block and no tree insertion path left, so every v3 production file must be free
 * of the old inserter/lifecycle types and of any `addView` call.
 */
class IosV3NoInsertGateTest {

    private val forbiddenSymbols = listOf(
        "IosV3Inserter",
        "IosV3SurfaceLifecycle",
        "IosV3InsertResult",
        "IosV3AttachRoute",
        "IosV3Adoption"
    )

    private val addView = Regex("\\baddView\\s*\\(")

    @Test
    fun `v3 production has no inserted block or tree insertion path`() {
        val v3 = productionDir("hook/v3")
        assertTrue("v3 production directory must exist: ${v3.absolutePath}", v3.isDirectory)
        val files = v3.listFiles { file -> file.isFile && file.name.endsWith(".kt") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("v3 production must contain Kotlin files", files.isNotEmpty())

        val findings = mutableListOf<String>()
        for (file in files) {
            val lines = file.readLines()
            lines.forEachIndexed { index, line ->
                for (symbol in forbiddenSymbols) {
                    if (line.contains(symbol)) {
                        findings += "${file.name}:${index + 1}: $symbol -> ${line.trim()}"
                    }
                }
                if (addView.containsMatchIn(line)) {
                    findings += "${file.name}:${index + 1}: addView -> ${line.trim()}"
                }
            }
        }

        if (findings.isNotEmpty()) {
            fail(
                "v3 production still carries a tree insertion path:\n  - " +
                    findings.joinToString("\n  - ")
            )
        }
    }

    /** Finds the production source directory from either the repo root or the module working dir. */
    private fun productionDir(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val tail = "src/main/java/io/github/kvmy666/duostatusbar/$relative"
        while (dir != null) {
            val candidate = dir.resolve(tail)
            if (candidate.isDirectory) return candidate
            val moduleCandidate = dir.resolve("app").resolve(tail)
            if (moduleCandidate.isDirectory) return moduleCandidate
            dir = dir.parentFile
        }
        return File(tail)
    }
}
