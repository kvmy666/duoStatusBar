package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R26/D10/T1: the OxygenOS freeze proof against a **full** 2.1.8 dump, not a curated excerpt.
 *
 * `oxygenos-218-full.txt` is the unmodified body of
 * `.pm/evidence/u1201/duo-report-20261201-051200-8597727036169376706/diagnostics-dump.txt` with one
 * provenance header line. `oxygenos-217-ios-full.txt` is the `diagnostics-dump.txt` member of the 2.1.7
 * report zip (iOS mode on), copied the same way. Both bodies are kept byte-for-byte; only the leading
 * `#` provenance lines are stripped before comparing.
 *
 * The new R26 lines are gated off for OxygenOS (§2.2), so feeding the full dump through the gate must
 * return the exact same bytes. A non-OxygenOS family must gain exactly those two lines, inside
 * `readers:`/`module:`, never a new top-level section.
 */
class IosOxygenosFullDumpTest {

    private val readersUpgrade = "  ios readers: wifi=live cell=live battery=live label=stock subs=1"
    private val moduleUpgrade =
        "  ios surface roots: home=attached keyguard=attached shade=attached header=missing qs=missing"

    private fun load(name: String): String {
        val stream = javaClass.classLoader?.getResourceAsStream("replay/$name")
        assertNotNull("missing fixture: replay/$name", stream)
        return stream!!.bufferedReader().use { it.readText() }
    }

    /** Drops only leading `#` provenance lines; the remainder is returned untouched. */
    private fun body(dump: String): String {
        var start = 0
        while (start < dump.length) {
            val newline = dump.indexOf('\n', start)
            if (newline < 0) break
            if (!dump.substring(start, newline).startsWith("#")) break
            start = newline + 1
        }
        return dump.substring(start)
    }

    private fun insertAfterLastIndentedLine(text: String, sectionHeader: String, newLine: String): String {
        val header = Regex("(?m)^" + Regex.escape(sectionHeader) + "$").find(text)
            ?: return text
        var afterHeader = text.indexOf('\n', header.range.last + 1)
        if (afterHeader < 0) return text
        afterHeader += 1
        var insertAt = afterHeader
        var cursor = afterHeader
        while (cursor < text.length) {
            val newline = text.indexOf('\n', cursor)
            val end = if (newline < 0) text.length else newline
            val lineEnd = if (newline < 0) text.length else newline + 1
            val line = text.substring(cursor, end)
            if (!(line.startsWith(" ") || line.startsWith("\t"))) break
            insertAt = lineEnd
            if (newline < 0) break
            cursor = lineEnd
        }
        return text.substring(0, insertAt) + newLine + "\n" + text.substring(insertAt)
    }

    /**
     * Emits the two realistic R26 lines only when the gate would let them through. In Duo mode
     * (`iosMode=false`) `oxygenos`, `oneplus` and `oxygen` get the input back unchanged; a live iOS mode
     * opens the gate on every family, including a misdetected OxygenOS.
     */
    private fun withUpgrade(dumpBody: String, family: String, iosMode: Boolean = true): String {
        if (!IosDiagGate.enabled(family, iosMode, hideOtherIcons = true, hiddenStockIcons = "")) {
            return dumpBody
        }
        val withReaders = insertAfterLastIndentedLine(dumpBody, "readers:", readersUpgrade)
        return insertAfterLastIndentedLine(withReaders, "module:", moduleUpgrade)
    }

    private fun topLevelHeaderCount(text: String): Int =
        Regex("(?m)^[A-Za-z].*:$").findAll(text).count()

    private fun assertInsideSection(text: String, newLine: String, sectionHeader: String) {
        val lines = text.split("\n")
        val lineIndex = lines.indexOfFirst { it == newLine }
        assertTrue("new line is missing: $newLine", lineIndex >= 0)
        val headerIndex = lines.indexOfFirst { it == sectionHeader }
        assertTrue("section is missing: $sectionHeader", headerIndex >= 0)
        val nextTop = (headerIndex + 1 until lines.size).firstOrNull {
            Regex("^[A-Za-z].*:$").matches(lines[it])
        } ?: lines.size
        assertTrue("$newLine must follow $sectionHeader", lineIndex > headerIndex)
        assertTrue("$newLine must precede the next top-level section", lineIndex < nextTop)
    }

    @Test
    fun `full fixtures keep the frozen sections and version tokens`() {
        val cases = listOf(
            "oxygenos-218-full.txt" to "version: 2.1.8",
            "oxygenos-217-ios-full.txt" to "version: 2.1.7"
        )
        for ((name, version) in cases) {
            val raw = load(name)
            assertTrue("$name must start with a provenance header", raw.startsWith("# source:"))
            val dumpBody = body(raw)
            assertFalse("$name body must not keep a provenance line", dumpBody.startsWith("#"))
            assertTrue("$name is missing readers:", dumpBody.contains("readers:"))
            assertTrue("$name is missing module:", dumpBody.contains("module:"))
            assertTrue("$name is missing $version", dumpBody.contains(version))
            assertTrue(
                "$name must resolve to oxygenos",
                Regex("(?m)^rom adapter:\\R\\s+id=oxygenos\\b").containsMatchIn(dumpBody)
            )
        }
    }

    @Test
    fun `duo gate is off for every oxygenos alias`() {
        for (family in listOf("oxygenos", "oneplus", "oxygen")) {
            assertFalse(
                "the Duo gate must stay off for $family",
                IosDiagGate.enabled(
                    family,
                    iosMode = false,
                    hideOtherIcons = true,
                    hiddenStockIcons = "battery"
                )
            )
        }
        assertTrue(
            "the test must not be vacuous: a non-OxygenOS family opens the gate",
            IosDiagGate.enabled("samsung", iosMode = true, hideOtherIcons = false, hiddenStockIcons = "")
        )
    }

    @Test
    fun `ios mode opens the gate for every oxygenos alias`() {
        // R39-KG item 2: the field realme misdetects as OxygenOS while iOS is on; the gate must open
        // before the family check so the dump carries the verdict.
        for (family in listOf("oxygenos", "oneplus", "oxygen")) {
            assertTrue(
                "ios mode must open the gate for $family",
                IosDiagGate.enabled(
                    family,
                    iosMode = true,
                    hideOtherIcons = false,
                    hiddenStockIcons = ""
                )
            )
        }
    }

    @Test
    fun `oxygenos 217 ios dump gains exactly two lines when ios mode opens the gate`() {
        val dumpBody = body(load("oxygenos-217-ios-full.txt"))
        for (family in listOf("oxygenos", "oneplus", "oxygen")) {
            val upgraded = withUpgrade(dumpBody, family, iosMode = true)
            assertTrue("missing readers upgrade for $family", upgraded.contains(readersUpgrade))
            assertTrue("missing module upgrade for $family", upgraded.contains(moduleUpgrade))
            assertEquals(
                "exactly two new lines must be inserted for $family",
                dumpBody.count { it == '\n' } + 2,
                upgraded.count { it == '\n' }
            )
            assertInsideSection(upgraded, readersUpgrade, "readers:")
            assertInsideSection(upgraded, moduleUpgrade, "module:")
        }
    }

    @Test
    fun `oxygenos duo full dump is byte-for-byte unchanged by the upgrade`() {
        for (name in listOf("oxygenos-218-full.txt", "oxygenos-217-ios-full.txt")) {
            val dumpBody = body(load(name))
            for (family in listOf("oxygenos", "oneplus", "oxygen")) {
                assertEquals(
                    "$name must gain zero lines for $family",
                    dumpBody,
                    withUpgrade(dumpBody, family, iosMode = false)
                )
            }
        }
    }

    @Test
    fun `non oxygenos full dump gains exactly two lines inside the sections`() {
        val oxygenosBody = body(load("oxygenos-218-full.txt"))
        val samsungBody = oxygenosBody.replaceFirst("id=oxygenos", "id=samsung")
        assertNotEquals("the synthetic Samsung body must differ from OxygenOS", oxygenosBody, samsungBody)

        val upgraded = withUpgrade(samsungBody, "samsung")

        assertNotEquals("Samsung must gain lines", samsungBody, upgraded)
        assertTrue("missing readers upgrade", upgraded.contains(readersUpgrade))
        assertTrue("missing module upgrade", upgraded.contains(moduleUpgrade))
        assertEquals(
            "exactly two new lines must be inserted",
            samsungBody.count { it == '\n' } + 2,
            upgraded.count { it == '\n' }
        )
        assertEquals(
            "no new top-level section header may appear",
            topLevelHeaderCount(samsungBody),
            topLevelHeaderCount(upgraded)
        )
        assertInsideSection(upgraded, readersUpgrade, "readers:")
        assertInsideSection(upgraded, moduleUpgrade, "module:")

        // Removing exactly the two inserted lines restores the original body byte-for-byte.
        val restored = upgraded.replace(readersUpgrade + "\n", "").replace(moduleUpgrade + "\n", "")
        assertEquals("the helper must only append, never rewrite", samsungBody, restored)
    }

    @Test
    fun `oxygenos full dump carries none of the gate's visible lines`() {
        val visible = listOf(
            "ios slot inventory",
            "ios surface root",
            "ios surface roots",
            "ios blacklist",
            "ios tint",
            "ios surface registry",
            "ios verdict"
        )
        for (name in listOf("oxygenos-218-full.txt", "oxygenos-217-ios-full.txt")) {
            val dumpBody = body(load(name))
            for (token in visible) {
                assertFalse("$name must not contain: $token", dumpBody.contains(token))
            }
        }
    }

    @Test
    fun `a single mutated line fails body equality`() {
        val samsungBody = body(load("oxygenos-218-full.txt")).replaceFirst("id=oxygenos", "id=samsung")
        val mutated = samsungBody.replaceFirst("cellLevel=4", "cellLevel=3")

        assertNotEquals("one changed line must break body equality", samsungBody, mutated)
        val before = samsungBody.split("\n")
        val after = mutated.split("\n")
        assertEquals("mutation must not change the line count", before.size, after.size)
        assertEquals(
            "exactly one line must differ",
            1,
            before.indices.count { before[it] != after[it] }
        )
    }
}
