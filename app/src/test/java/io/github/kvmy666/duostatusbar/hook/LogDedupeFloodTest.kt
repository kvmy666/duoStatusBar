package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * R41-B2: replay the worst field flood. The worst report's module log was 493/599 lines (82.3%) one
 * repeated `settings bridge receive` message. The trimmed fixture keeps that shape plus ~100 unique
 * lines; after [LogDedupe.collapse] the dominant key is one entry and takes a small share of the output.
 */
class LogDedupeFloodTest {

    private fun fixture(name: String): List<String> {
        val stream = javaClass.classLoader?.getResourceAsStream("replay/field-u1209/$name")
            ?: error("missing fixture replay/field-u1209/$name")
        return stream.bufferedReader().readLines().filter { it.isNotBlank() }
    }

    /** The most common key and its share of [lines]. */
    private fun maxKeyShare(lines: List<String>): Pair<String, Double> {
        val counts = lines.groupingBy { LogDedupe.key(it) }.eachCount()
        val top = counts.maxByOrNull { it.value } ?: return "" to 0.0
        return top.key to top.value.toDouble() / lines.size
    }

    @Test
    fun `the trimmed worst flood collapses to one dominant entry`() {
        val lines = fixture("flood-worst.txt")
        assertEquals(500, lines.size)

        val (topKey, rawShare) = maxKeyShare(lines)
        // The real report measured 493/599 = 82.3%; the fixture keeps a 400/500 = 80% flood.
        assertTrue("raw max key share $rawShare", rawShare >= 0.75)
        assertTrue(topKey, topKey.contains("settings bridge receive"))

        val collapsed = LogDedupe.collapse(lines)
        assertEquals(101, collapsed.size)
        val (_, collapsedShare) = maxKeyShare(collapsed)
        assertTrue(
            "after collapse max share $collapsedShare over ${collapsed.size} entries",
            collapsedShare <= 0.10
        )
        val dominant = collapsed.single { it.contains("settings bridge receive") }
        assertTrue(dominant, dominant.contains("×400 first="))
        assertTrue("the first occurrence must survive", dominant.startsWith("1700000000000 "))
    }

    /**
     * Optional, private replay: all 36 real field reports. Skipped when the evidence tree is absent;
     * the private tree is never committed. The Gradle test working dir is the module (app/), so the
     * sibling checkout resolves as ../../duoStatusBar; DUO_EVIDENCE_DIR overrides it.
     */
    @Test
    fun `all 36 field reports collapse below ten percent`() {
        val root = File(System.getenv("DUO_EVIDENCE_DIR")?.trim()?.takeIf { it.isNotEmpty() } ?: "../../duoStatusBar/.pm/evidence/u1209/r157")
        Assume.assumeTrue("no field evidence at $root", root.isDirectory)
        val logs = root.listFiles()
            ?.filter { it.isDirectory }
            ?.map { File(it, "module-log.txt") }
            ?.filter { it.isFile }
            ?: emptyList()
        Assume.assumeTrue("no module-log.txt files under $root", logs.isNotEmpty())

        for (log in logs) {
            val lines = log.readLines().filter { it.isNotBlank() }
            if (lines.isEmpty()) continue
            val (topKey, rawShare) = maxKeyShare(lines)
            val collapsed = LogDedupe.collapse(lines)
            val (_, collapsedShare) = maxKeyShare(collapsed)
            println(
                "FLOOD ${log.parentFile.name}: raw=${"%.3f".format(rawShare)} " +
                    "(${lines.size} lines) -> after=${"%.3f".format(collapsedShare)} " +
                    "(${collapsed.size} entries) top=$topKey"
            )
            assertTrue(
                "${log.parentFile.name}: after collapse share $collapsedShare",
                collapsedShare <= 0.10
            )
        }
    }
}
