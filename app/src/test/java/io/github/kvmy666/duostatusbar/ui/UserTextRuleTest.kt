package io.github.kvmy666.duostatusbar.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The owner's rule for every user-facing string: plain English, no internal or beta wording, no empty
 * labels, and nothing long enough to become a paragraph. Plain JVM (no Robolectric): the file is read
 * from the source tree so the check runs even when the resource table is stale.
 */
class UserTextRuleTest {

    private fun findProjectRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException(
            "project root (settings.gradle.kts) not found from ${System.getProperty("user.dir")}"
        )
    }

    private fun stringsFile(): File =
        File(findProjectRoot(), "app/src/main/res/values/strings.xml")

    private val banned = listOf(
        "v3",
        "beta",
        "engine",
        "pending",
        "stage",
        "fallback",
        "trace",
        "placeholder",
        "owner screenshot",
        "developer"
    )

    // The values may contain entities and escapes; plain text is enough for these checks.
    private val stringRegex = Regex("""<string\s+name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)

    private fun parseValues(): List<Pair<String, String>> {
        val text = stringsFile().readText(Charsets.UTF_8)
        return stringRegex.findAll(text).map { match ->
            match.groupValues[1] to match.groupValues[2]
        }.toList()
    }

    @Test
    fun `every user-facing string follows the plain-English rule`() {
        val values = parseValues()
        assertTrue("strings.xml parse looks broken, only ${values.size} values", values.size >= 300)

        val failures = mutableListOf<String>()
        for ((name, value) in values) {
            if (value.isBlank()) failures += "$name is blank"
            if (value.length > 140) failures += "$name is ${value.length} chars (max 140)"
            for (word in banned) {
                if (value.contains(word, ignoreCase = true)) {
                    failures += "$name contains banned word '$word': $value"
                }
            }
        }

        assertEquals("user-facing text rule failures:\n" + failures.joinToString("\n"), emptyList<String>(), failures)
    }

    @Test
    fun `the parser sees the full strings file`() {
        val values = parseValues()
        assertFalse("strings.xml must not be empty", values.isEmpty())
        assertTrue("expected at least 300 string values", values.size >= 300)
    }
}
