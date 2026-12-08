package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.settings.AutoReportSettle
import io.github.kvmy666.duostatusbar.settings.SettleReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * R26/§7.9 (D10/T2): replay the local report corpus, not 8 curated fixtures.
 *
 * The corpus lives outside the repo in `.pm/evidence`, so the test is skipped in CI unless
 * `DUO_EVIDENCE_DIR` points at it. It walks `u1127/u1129/u1130/u1201` for every `diagnostics-dump.txt`,
 * runs the same gate/settling/formatter path the production dump uses, and proves the logging upgrade
 * only appends inside `readers:`/`module:` — never rewrites the existing `ios v2`/`visibility proof`
 * lines and never adds a top-level section.
 */
class IosReplayCorpusTest {

    private val readersUpgrade = "  ios readers: wifi=live cell=live battery=live label=stock subs=1"
    private val moduleUpgrade =
        "  ios surface roots: home=attached keyguard=attached shade=attached header=missing qs=missing"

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

    private fun withUpgrade(text: String): String {
        val withReaders = insertAfterLastIndentedLine(text, "readers:", readersUpgrade)
        return insertAfterLastIndentedLine(withReaders, "module:", moduleUpgrade)
    }

    private fun matchingLines(text: String, token: String): List<String> =
        text.split("\n").filter { it.contains(token, ignoreCase = true) }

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

    private data class ReplayDump(val pack: String, val file: File, val text: String)

    private fun collect(root: File): List<ReplayDump> {
        val dumps = ArrayList<ReplayDump>()
        for (pack in listOf("u1127", "u1129", "u1130", "u1201")) {
            val dir = File(root, pack)
            if (!dir.isDirectory) continue
            dir.walkTopDown()
                .filter { it.isFile && it.name == "diagnostics-dump.txt" }
                .sortedBy { it.absolutePath }
                .forEach { file ->
                    dumps += ReplayDump(
                        pack = pack,
                        file = file,
                        text = file.readText()
                    )
                }
        }
        return dumps
    }

    private fun syntheticSlotFact(): IosSlotFact = IosSlotFact(
        surface = "home",
        slot = "cell0",
        role = "wifi",
        occ = 0,
        view = "ImageView",
        drawable = "stat_sys_wifi_signal_4",
        compose = false,
        boxW = 24,
        boxH = 24,
        vis = 0,
        slotSrc = "id",
        cd = "none"
    )

    @Test
    fun `every evidence dump replays through gate settle and formatters`() {
        val rootPath = System.getenv("DUO_EVIDENCE_DIR")
        Assume.assumeTrue(
            "set DUO_EVIDENCE_DIR to the .pm/evidence directory",
            rootPath != null && File(rootPath).isDirectory
        )
        val root = File(rootPath!!)

        val dumps = collect(root)
        Assume.assumeTrue("no diagnostics-dump.txt found under $rootPath", dumps.isNotEmpty())

        var oxygenos = 0
        for (dump in dumps) {
            val text = dump.text
            val family = Regex("(?m)^rom adapter:\\R\\s+id=(\\S+)")
                .find(text)?.groupValues?.get(1) ?: "unknown"
            val status = File(dump.file.parentFile, "diagnostics.txt")
                .takeIf { it.isFile }?.readText() ?: ""

            // The settling path must parse a real dump and never throw; a not-ready decision must name a reason.
            val facts = AutoReportSettle.facts(status, text)
            val decision = AutoReportSettle.decide(facts)
            if (!decision.ready) {
                assertNotEquals(
                    "${dump.file} is not ready without a pending reason",
                    SettleReason.NONE,
                    decision.reason
                )
            }

            val iosMode = text.contains("iosMode=true")
            val gate = IosDiagGate.enabled(
                family = family,
                iosMode = iosMode,
                hideOtherIcons = true,
                hiddenStockIcons = ""
            )
            when (family.trim().lowercase()) {
                // R39-KG item 2: a live iOS mode opens the gate even on a misdetected OxygenOS, so the
                // expected OxygenOS gate is exactly the dump's own iosMode (Duo dumps stay closed).
                "oxygenos", "oneplus", "oxygen" -> {
                    assertEquals(
                        "${dump.file} ($family) gate must equal iosMode=$iosMode",
                        iosMode,
                        gate
                    )
                    oxygenos++
                }
                "samsung" -> assertTrue("${dump.file} ($family) must open the gate", gate)
                else -> Unit
            }

            // A bounded line is recorded once and cleared, exactly as the production store behaves.
            IosDiag.resetForTest()
            assertTrue(
                "recording a synthetic slot inventory must succeed for ${dump.file}",
                IosDiag.record("test", IosDiagFormat.slotInventory(syntheticSlotFact()))
            )
            val snapshot = IosDiag.snapshot()
            assertEquals("one line must be stored for ${dump.file}", 1, snapshot.size)
            assertTrue(
                "line must respect MAX_LINE for ${dump.file}",
                snapshot[0].length <= IosDiag.MAX_LINE
            )
            IosDiag.resetForTest()
            assertEquals("reset must clear the store for ${dump.file}", 0, IosDiag.snapshot().size)

            // The existing evidence lines survive the append-only upgrade, in the same order.
            val v2Before = matchingLines(text, "ios v2")
            val proofBefore = matchingLines(text, "visibility proof")
            val upgraded = withUpgrade(text)
            assertEquals(
                "ios v2 lines must be untouched in ${dump.file}",
                v2Before,
                matchingLines(upgraded, "ios v2")
            )
            assertEquals(
                "visibility proof lines must be untouched in ${dump.file}",
                proofBefore,
                matchingLines(upgraded, "visibility proof")
            )

            // Only indented lines are appended: no new top-level section, and both land in their section.
            assertEquals(
                "no new top-level section may appear in ${dump.file}",
                topLevelHeaderCount(text),
                topLevelHeaderCount(upgraded)
            )
            assertInsideSection(upgraded, readersUpgrade, "readers:")
            assertInsideSection(upgraded, moduleUpgrade, "module:")
        }

        val total = dumps.size
        val non = total - oxygenos
        println("dumps=$total oxygenos=$oxygenos non=$non")
        assertTrue("the brief claims at least 89 dumps, actual=$total", total >= 89)
        assertTrue("at least one OxygenOS dump must be present, actual=$oxygenos", oxygenos >= 1)
        assertTrue("at least one non-OxygenOS dump must be present, actual=$non", non >= 1)
    }
}
