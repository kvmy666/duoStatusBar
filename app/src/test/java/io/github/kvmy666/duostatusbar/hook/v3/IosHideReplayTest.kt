package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun fixture(name: String): String {
        val rel = "src/test/resources/replay/r30/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel"))
            .firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private val ignoredSlotFailures =
        setOf("ignored_slots_unavailable", "width_unchanged", "apply_threw")
    private val holdFailures = setOf("not_zero", "hold_no_params", "airplane_refused")

    /**
     * The R30 route contract applied to every parsed `v3 hide:` row: an ignored slot is Wi-Fi/mobile
     * only, lists its own piece, never airplane, and proves `ignored_slots`; a hold is the battery and
     * proves `0x0`. A failed row may only name the measured refusal tokens.
     */
    private fun assertV3Rules(replay: IosV3Replay) {
        for (hide in replay.hides) {
            assertTrue(
                "unsupported v3 route ${hide.route} for ${hide.piece}",
                hide.route in IosV3ReplayParser.ROUTES
            )
            when (hide.route) {
                "ignored_slots" -> {
                    assertTrue(
                        "ignored_slots only hides wifi/mobile, got ${hide.piece}",
                        hide.piece == "wifi" || hide.piece == "mobile"
                    )
                    assertTrue(
                        "ignored_slots must list ${hide.piece}: ${hide.slots}",
                        hide.slots.contains(hide.piece)
                    )
                    assertFalse(
                        "airplane is never ignored: ${hide.slots}",
                        hide.slots.contains("airplane")
                    )
                    if (hide.state == "proven") {
                        assertEquals(
                            "a proven ignored slot names its reason",
                            "ignored_slots",
                            hide.reason
                        )
                    } else {
                        assertTrue(
                            "a failed ignored slot must name a refusal: ${hide.failures}",
                            hide.failures.isNotEmpty() &&
                                hide.failures.all { it in ignoredSlotFailures }
                        )
                    }
                }
                "hold" -> {
                    assertEquals("hold is only the battery", "battery", hide.piece)
                    if (hide.state == "proven") {
                        assertEquals("a proven hold is 0x0", "0x0", hide.reason)
                    } else {
                        assertTrue(
                            "a failed hold must name a refusal: ${hide.failures}",
                            hide.failures.isNotEmpty() && hide.failures.all { it in holdFailures }
                        )
                    }
                }
                // view/compose (and blacklist/none) are accepted legacy fallbacks, never enforced.
                else -> Unit
            }
        }
    }

    @Test
    fun `the R30 ignored slots and battery hold fixture is enforced`() {
        val replay = IosV3ReplayParser.parse(fixture("v3-ignored-hold.txt"))
        assertV3Rules(replay)

        val wifi = replay.hides.single { it.piece == "wifi" }
        assertEquals("ignored_slots", wifi.route)
        assertEquals("proven", wifi.state)
        assertEquals("ignored_slots", wifi.reason)
        assertEquals(listOf("wifi"), wifi.slots)
        assertEquals(190, wifi.widthBefore)
        assertEquals(108, wifi.widthAfter)
        assertTrue(
            "the container must be the icon container: ${wifi.container}",
            wifi.container!!.contains("StatusIconContainer")
        )

        val mobile = replay.hides.single { it.piece == "mobile" }
        assertEquals("ignored_slots", mobile.route)
        assertEquals(listOf("mobile"), mobile.slots)

        val battery = replay.hides.single { it.piece == "battery" }
        assertEquals("hold", battery.route)
        assertEquals("0x0", battery.reason)

        val attach = replay.attaches.single()
        assertEquals("hold", attach.hide["battery"])
        assertEquals("ignored_slots", attach.hide["wifi"])
        assertEquals("ignored_slots", attach.hide["mobile"])
        assertEquals("view", attach.hide["data"])
        assertEquals("ok", attach.verdict)
        assertEquals("on", attach.beta)
    }

    @Test
    fun `the R30 view fallback fixture keeps a plain BlockableLinearLayout on view`() {
        val replay = IosV3ReplayParser.parse(fixture("v3-view-fallback.txt"))
        assertV3Rules(replay)

        val wifi = replay.hides.last { it.piece == "wifi" }
        assertEquals("view", wifi.route)
        assertEquals("proven", wifi.state)
        assertEquals("visible_leaf", wifi.reason)
        assertEquals("view", replay.attaches.single().hide["wifi"])
        assertEquals("ok", replay.attaches.single().verdict)
    }

    @Test
    fun `the R30 One UI 9 fixture stays unverified and never works`() {
        val text = fixture("v3-oneui9-unverified.txt")
        val replay = IosV3ReplayParser.parse(text)
        assertV3Rules(replay)

        val narrow = replay.hides.single { it.state == "narrowed" }
        assertEquals("compose_unverified", narrow.reason)
        assertTrue("One UI 9 keeps view/compose", narrow.route == "view" || narrow.route == "compose")
        val attachMobile = replay.attaches.single().hide["mobile"]
        assertTrue("One UI 9 keeps view/compose: $attachMobile",
            attachMobile == "view" || attachMobile == "compose")
        assertFalse("One UI 9 must never claim works", text.contains("device=works"))
        assertTrue("One UI 9 is unverified", replay.attaches.single().verdict != "ok")
    }

    @Test
    fun `the R30 beta off fixture keeps the legacy ios hide path exact`() {
        val text = fixture("v3-beta-off-v2.txt")
        val legacy = IosHideReplay.parse(text)
        assertEquals(1, legacy.hides.size)
        val hide = legacy.hides.single()
        assertEquals("wifi", hide.piece)
        assertEquals("home", hide.surface)
        assertEquals("view", hide.route)
        assertEquals("proven", hide.state)
        assertTrue("the verdict stays v2", text.contains("route=v2"))

        val v3 = IosV3ReplayParser.parse(text)
        assertTrue("beta off emits no v3 hide", v3.hides.isEmpty())
        assertTrue("beta off emits no v3 attach", v3.attaches.isEmpty())
        assertV3Rules(v3)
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
            "the R30 evidence corpus holds 217 dumps, actual=${dumps.size}",
            dumps.size >= 217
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
