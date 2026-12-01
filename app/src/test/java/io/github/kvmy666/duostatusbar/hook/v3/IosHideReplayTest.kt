package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * R29 hide-harness replay (design.md §3 A.2b, §4, §12; brainstorm Q12).
 *
 * The parser test always runs. The corpus test walks the same `u1127/u1129/u1130/u1201/u1201b/u1201c/u1202`
 * evidence the R26 replay uses and is skipped unless `DUO_EVIDENCE_DIR` is set, so it never fails a
 * clean checkout. It asserts every observed hide cell is in the matrix, no stock cell was observed
 * hidden, and no verdict line reports `doubled=`/`blanks=` content.
 */
class IosHideReplayTest {

    private val sample = """
        rom adapter:
          id=samsung label=Samsung One UI (unverified)
          ios hide: surface=home slot=wifi occ=1 route=view state=proven reason=none culprit=none reasserts=1 blacklist=absent honored=unknown
          ios hide: surface=home slot=mobile_type occ=1 route=view state=proven reason=none culprit=none reasserts=1 blacklist=absent honored=unknown
          ios blacklist: readable=yes value=wifi count=1 honored=unknown
          ios slot inventory: surface=keyguard slot=mobile role=mobile occ=1 view=StatusBarIconView drawable=VectorDrawable compose=no box=0x0 vis=8 slotSrc=field cd=none
          ios verdict: family=samsung route=v3 device=works surfaces=home:ok doubled=none blanks=none reason=agree
    """.trimIndent()

    @Test
    fun `the parser reads family hide blacklist inventory and verdict lines`() {
        val parsed = IosHideReplay.parse(sample)
        assertEquals("samsung", parsed.family)
        assertTrue("a dump without the mode line is iOS evidence", parsed.iosActive)
        assertEquals(2, parsed.hides.size)
        assertEquals("wifi", parsed.hides[0].piece)
        assertEquals("home", parsed.hides[0].surface)
        assertEquals("proven", parsed.hides[0].state)
        assertEquals("data", parsed.hides[1].piece)
        assertEquals("mobile", parsed.slots.single().piece)
        assertEquals("keyguard", parsed.slots.single().surface)
        assertEquals(listOf("wifi"), parsed.blacklists)
        assertEquals(1, parsed.verdicts.size)
        assertEquals("works", parsed.verdicts.single().device)
        assertEquals("none", parsed.verdicts.single().doubled)
        assertEquals("none", parsed.verdicts.single().blanks)
    }

    @Test
    fun `the parser reads the Duo mode flag`() {
        assertTrue(IosHideReplay.parse("  iosMode=true iosAttempts=0").iosActive)
        assertEquals(false, IosHideReplay.parse("  iosMode=false iosAttempts=0").iosActive)
        assertTrue("a dump without the line is old iOS evidence", IosHideReplay.parse("").iosActive)
    }

    @Test
    fun `unknown slot tokens map to no piece and are ignored by the cell check`() {
        val parsed = IosHideReplay.parse(
            "ios hide: surface=home slot=zen occ=1 route=none state=proven reason=none"
        )
        assertEquals(1, parsed.hides.size)
        assertEquals(null, parsed.hides.single().piece)
    }

    @Test
    fun `hide cells from the evidence corpus stay inside the table`() {
        val rootPath = System.getenv("DUO_EVIDENCE_DIR")
        Assume.assumeTrue(
            "set DUO_EVIDENCE_DIR to the .pm/evidence directory",
            rootPath != null && File(rootPath).isDirectory
        )
        val dumps = collect(File(rootPath!!))
        Assume.assumeTrue("no diagnostics-dump.txt found under $rootPath", dumps.isNotEmpty())

        var oxygenos = 0
        var observedCells = 0
        var provenHidden = 0
        var u1202Dumps = 0
        var u1202Observed = 0
        val seen = LinkedHashSet<String>()
        val u1202Seen = LinkedHashSet<String>()
        for (file in dumps) {
            val parsed = IosHideReplay.parse(file.readText())
            val isU1202 = file.absolutePath.contains("/u1202/")
            if (parsed.family == "oxygenos") oxygenos++
            if (isU1202) u1202Dumps++
            // Duo-mode `ios hide` rows are the Duo icon hides, not iOS evidence; only an iOS-active
            // dump can prove or contradict a hide-matrix cell.
            if (parsed.iosActive) {
                // A `works` verdict is the only report that claims the whole hide plan passed, so it
                // is the only one where every observed hidden cell must be proven.
                val worksVerdict = parsed.verdicts.any { it.device == "works" }
                for (hide in parsed.hides) {
                    val piece = hide.piece ?: continue
                    val cell = IosHideMatrix.expected(parsed.family, hide.surface, piece)
                    assertNotNull(
                        "${file}: observed ${parsed.family}/${hide.surface}/${hide.piece} " +
                            "(slot=${hide.slot}) is missing from the matrix",
                        cell
                    )
                    observedCells++
                    val key = "${parsed.family}/${hide.surface}/${piece}"
                    seen += key
                    if (isU1202) {
                        u1202Observed++
                        u1202Seen += key
                        // Only a planned home `hidden` cell counts as a proven hidden cell; an
                        // airplane is stock, and an unverified keyguard/shade/QS cell proves nothing.
                        if (piece != "airplane" && hide.state == "proven" &&
                            cell!!.expected == "hidden"
                        ) {
                            provenHidden++
                        }
                    }
                    when (cell!!.expected) {
                        // A proven-stock cell must never appear as a proven hide; this also covers the
                        // airplane, which is stock on every family and surface.
                        "stock" -> assertTrue(
                            "${file}: ${parsed.family}/${hide.surface}/$piece is expected stock " +
                                "but was observed route=${hide.route} state=${hide.state}",
                            hide.state != "proven"
                        )
                        // Keyguard/shade/QS have no report today; an observed hide there proves nothing
                        // about the planned table, so it must never be required to be hidden.
                        "unverified" -> Unit
                        // If the dump itself claimed `works`, an observed hidden cell must be proven.
                        // No corpus dump carries a `works` verdict today, so this branch is currently
                        // vacuous; it is the invariant a future works report must satisfy.
                        "hidden" -> if (worksVerdict) {
                            assertTrue(
                                "${file}: works dump observed ${parsed.family}/${hide.surface}/$piece " +
                                    "as route=${hide.route} state=${hide.state}, not proven",
                                hide.state == "proven"
                            )
                        }
                        else -> Unit
                    }
                }
            }
            for (verdict in parsed.verdicts) {
                assertEquals("${file}: doubled must be none", "none", verdict.doubled)
                // A broken iOS report names its blanks by definition (u1202 220814 is the measured
                // v2 failure); every non-broken verdict, including the Duo n/a line, must be clean.
                if (verdict.device != "broken") {
                    assertEquals("${file}: blanks must be none", "none", verdict.blanks)
                }
            }
        }

        println(
            "hide replay: dumps=${dumps.size} oxygenos=$oxygenos observed=$observedCells " +
                "provenHidden=$provenHidden distinctCells=${seen.size} " +
                "matrixCells=${IosHideMatrix.coverage().size} " +
                "u1202Dumps=$u1202Dumps u1202Observed=$u1202Observed u1202Distinct=${u1202Seen.size}"
        )
        assertTrue(
            "the brief claims at least 89 dumps, actual=${dumps.size}",
            dumps.size >= 89
        )
        assertTrue("at least one OxygenOS dump must be present, actual=$oxygenos", oxygenos >= 1)
        assertTrue("u1202 must be present", u1202Dumps > 0)
        assertTrue(
            "u1202 must contribute at least one observed hide cell, actual=$u1202Observed",
            u1202Observed > 0
        )
        assertTrue(
            "a planned home hidden cell must be proven (e.g. mobile/stacked_mobile), " +
                "actual=$provenHidden",
            provenHidden > 0
        )
        assertTrue(
            "u1202 must contribute at least one distinct hide cell, actual=${u1202Seen.size}",
            u1202Seen.isNotEmpty()
        )
    }

    private fun collect(root: File): List<File> {
        val dumps = ArrayList<File>()
        for (pack in listOf("u1127", "u1129", "u1130", "u1201", "u1201b", "u1201c", "u1202")) {
            val dir = File(root, pack)
            if (!dir.isDirectory) continue
            dir.walkTopDown()
                .filter { it.isFile && it.name == "diagnostics-dump.txt" }
                .sortedBy { it.absolutePath }
                .forEach { dumps += it }
        }
        return dumps
    }
}
