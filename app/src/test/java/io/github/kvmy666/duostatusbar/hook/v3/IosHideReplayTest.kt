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
 * The parser test always runs. The corpus test walks the same `u1127/u1129/u1130/u1201` evidence the
 * R26 replay uses and is skipped unless `DUO_EVIDENCE_DIR` is set, so it never fails a clean checkout.
 * It asserts every observed hide cell is in the matrix, no stock cell was observed hidden, and no
 * verdict line reports `doubled=`/`blanks=` content.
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
        assertEquals(2, parsed.hides.size)
        assertEquals("wifi", parsed.hides[0].piece)
        assertEquals("home", parsed.hides[0].surface)
        assertEquals("proven", parsed.hides[0].state)
        assertEquals("data", parsed.hides[1].piece)
        assertEquals("mobile", parsed.slots.single().piece)
        assertEquals("keyguard", parsed.slots.single().surface)
        assertEquals(listOf("wifi"), parsed.blacklists)
        assertEquals(1, parsed.verdicts.size)
        assertEquals("none", parsed.verdicts.single().doubled)
        assertEquals("none", parsed.verdicts.single().blanks)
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
        val seen = LinkedHashSet<String>()
        for (file in dumps) {
            val parsed = IosHideReplay.parse(file.readText())
            if (parsed.family == "oxygenos") oxygenos++
            for (hide in parsed.hides) {
                val piece = hide.piece ?: continue
                val cell = IosHideMatrix.expected(parsed.family, hide.surface, piece)
                assertNotNull(
                    "${file}: observed ${parsed.family}/${hide.surface}/${hide.piece} " +
                        "(slot=${hide.slot}) is missing from the matrix",
                    cell
                )
                observedCells++
                seen += "${parsed.family}/${hide.surface}/${piece}"
                when (cell!!.expected) {
                    // A proven-stock cell must never appear as a proven hide.
                    "stock" -> assertTrue(
                        "${file}: ${parsed.family}/${hide.surface}/$piece is expected stock " +
                            "but was observed route=${hide.route} state=${hide.state}",
                        hide.state != "proven"
                    )
                    // Keyguard/shade/QS have no report today; an observed hide there proves nothing
                    // about the planned table, so it must never be required to be hidden.
                    "unverified" -> Unit
                    // A hidden cell is the plan, not a corpus requirement; the corpus may predate it.
                    else -> Unit
                }
            }
            for (verdict in parsed.verdicts) {
                assertEquals("${file}: doubled must be none", "none", verdict.doubled)
                assertEquals("${file}: blanks must be none", "none", verdict.blanks)
            }
        }

        println(
            "hide replay: dumps=${dumps.size} oxygenos=$oxygenos observed=$observedCells " +
                "distinctCells=${seen.size} matrixCells=${IosHideMatrix.coverage().size}"
        )
        assertTrue(
            "the brief claims at least 89 dumps, actual=${dumps.size}",
            dumps.size >= 89
        )
        assertTrue("at least one OxygenOS dump must be present, actual=$oxygenos", oxygenos >= 1)
    }

    private fun collect(root: File): List<File> {
        val dumps = ArrayList<File>()
        for (pack in listOf("u1127", "u1129", "u1130", "u1201")) {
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
