package io.github.kvmy666.duostatusbar.hook.replay

import io.github.kvmy666.duostatusbar.hook.BoxFailure
import io.github.kvmy666.duostatusbar.hook.BoxProof
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * L1-1: replay real u1130 diagnostic dumps on the JVM and re-run the pure placement/proof model.
 *
 * Before L1-1 every one of these 13 proofs was `offscreen`; the fixture set pins the fix by proving
 * that the ten on-window surfaces become `ok`, the two 1 px-window surfaces stay `window-unsized`
 * (pending), and only the genuinely displaced keyguard box (082846) remains `offscreen`.
 */
class ReplayProofTest {

    /** One expected verdict: id + surface -> failure and pending flag. */
    private data class Case(
        val id: String,
        val surface: String,
        val failure: BoxFailure,
        val pending: Boolean
    )

    private data class Parsed(val id: String, val dump: ReplayDump, val proof: ReplayProof)

    private val cases = listOf(
        Case("20261129-200021", "main", BoxFailure.OK, false),
        Case("20261129-200021", "keyguard bar", BoxFailure.OK, false),
        Case("20261129-222450", "shade header", BoxFailure.OK, false),
        Case("20261129-222450", "main", BoxFailure.WINDOW_UNSIZED, true),
        Case("20261130-030809", "main", BoxFailure.OK, false),
        Case("20261130-075739", "main", BoxFailure.WINDOW_UNSIZED, true),
        Case("20261130-122727", "main", BoxFailure.OK, false),
        Case("20261130-144227", "main", BoxFailure.OK, false),
        Case("20261130-144227", "keyguard bar", BoxFailure.OK, false),
        Case("20261130-082846", "main", BoxFailure.OK, false),
        Case("20261130-082846", "keyguard bar", BoxFailure.OFFSCREEN, false),
        Case("20261130-105014", "main", BoxFailure.OK, false),
        Case("20261130-105014", "keyguard bar", BoxFailure.OK, false)
    )

    @Test
    fun `index lists eight fixtures and all thirteen proofs replay`() {
        val ids = fixtureIds()
        assertEquals("fixture ids", 8, ids.size)
        assertEquals("fixture ids are unique", 8, ids.toSet().size)

        val parsed = allParsed()
        assertEquals("proof count", 13, parsed.size)
        assertEquals(
            "expected surfaces",
            cases.map { it.id to it.surface }.toSet(),
            parsed.map { it.id to it.proof.surface }.toSet()
        )

        for (entry in parsed) {
            assertEquals(
                "chain round-trip ${entry.id}/${entry.proof.surface}",
                entry.proof.chainLines,
                entry.proof.chain.map { BoxProof.nodeLine(it) }
            )
        }

        for (case in cases) {
            val entry = parsed.single { it.id == case.id && it.proof.surface == case.surface }
            val result = entry.dump.resultFor(entry.proof)
            assertEquals("${case.id}/${case.surface} failure", case.failure, result.failure)
            assertEquals("${case.id}/${case.surface} pending", case.pending, result.pending)
        }

        // The fixture header records the main surface's verdict; keep it honest.
        for (entry in parsed.filter { it.proof.surface == "main" }) {
            val header = text("replay/l1-1/${entry.id}.txt")
                .lineSequence()
                .first { it.startsWith("# expect:") }
                .substringAfter(":")
                .trim()
            assertEquals(
                "${entry.id} header",
                entry.dump.resultFor(entry.proof).failure.wire,
                header
            )
        }
    }

    @Test
    fun `self sits at parent left plus its own left and translation`() {
        for (entry in allParsed()) {
            val chain = entry.proof.chain
            val self = chain.first()
            val parent = chain.getOrNull(1) ?: continue
            // Chain lines retain bounds and translationX, not View.getLeft(); the proof's culprit
            // line records getLeft() for the failed (self) view, which is the pair the dump exposes.
            val culprit = entry.proof.culprit ?: continue
            assertEquals("${entry.id}/${entry.proof.surface} culprit class", self.className, culprit.className)
            assertEquals("${entry.id}/${entry.proof.surface} culprit id", self.idName, culprit.idName)
            assertEquals(
                "${entry.id}/${entry.proof.surface} culprit translationX",
                self.translationX,
                culprit.translationX
            )
            val expected = parent.bounds.left + culprit.left + culprit.translationX
            assertTrue(
                "${entry.id}/${entry.proof.surface}: parent=${parent.bounds.left} + " +
                    "left=${culprit.left} + translationX=${culprit.translationX} = $expected, " +
                    "self=${self.bounds.left}",
                abs(self.bounds.left - expected) <= 1f
            )
        }
    }

    @Test
    fun `window overflow matches the drawn ink, not the view rect`() {
        assertEquals(
            "082846 keyguard keyguard is entirely above the window",
            0f,
            fraction(parsed("20261130-082846", "keyguard bar")),
            0f
        )
        for (id in listOf("20261129-222450", "20261130-075739")) {
            val value = fraction(parsed(id, "main"))
            assertTrue("$id visibleFraction=$value", value < 0.05f)
        }
    }

    @Test
    fun `reference trees are healthy and carry no duo element`() {
        val a17 = ReplayProofParser.parseTree(
            text("replay/ref/aosp17-emu17-r22.txt"),
            "aosp17-emu17-r22.txt"
        )
        assertTrue(
            "A17 battery ComposeView",
            a17.any { it.className.endsWith("ComposeView") && it.idName.contains("battery") }
        )
        assertTrue(
            "A17 DuoRiveView is 0x0",
            a17.any { it.className == "DuoRiveView" && it.width == 0 && it.height == 0 }
        )

        val oxygen = ReplayProofParser.parseTree(
            text("replay/ref/oxygenos-cph2747.txt"),
            "oxygenos-cph2747.txt"
        )
        val systemIcons = oxygen.single { it.idName == "system_icons" }
        assertEquals("system_icons width", 229, systemIcons.width)
        assertEquals("system_icons height", 63, systemIcons.height)
        val battery = oxygen.single { it.idName == "battery" }
        assertEquals("battery width", 89, battery.width)
        assertEquals("battery height", 63, battery.height)
        assertTrue(
            "OxygenOS has no duo element",
            oxygen.none { it.className == "DuoRiveView" || it.className == "DuoCanvasView" }
        )
    }

    @Test
    fun `timestamped module log is not parsed as a proof block`() {
        val moduleLog = """
            1700000000001 process=com.android.systemui pid=1 visibility proof failed surface=main reason=offscreen rect=[935,-1,1008,81] window=1080x89 visible=[935,0,1008,81] culprit=DuoRiveView#0x5 (left=174, translationX=0, clip=true)
            1700000000002 process=com.android.systemui pid=1     DuoRiveView#0x5 bounds=[935,-1,1008,81] vis=0 alpha=1 translationX=0 clip=true measured=73x82 lp=73x82 weight=0 clipToPadding=true padding=[0,0,0,0] content=[935,-1,1008,81]
        """.trimIndent()
        val error = assertThrows(IllegalArgumentException::class.java) {
            ReplayProofParser.parseDump(moduleLog, "module-log.txt")
        }
        assertTrue(
            "message names the timestamped line: ${error.message}",
            error.message!!.startsWith("module-log.txt:1:")
        )
    }

    private fun fixtureIds(): List<String> = text("replay/l1-1/index.txt")
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .toList()

    private fun allParsed(): List<Parsed> = fixtureIds().flatMap { id ->
        val dump = ReplayProofParser.parseDump(text("replay/l1-1/$id.txt"), "$id.txt")
        dump.proofs.map { Parsed(id, dump, it) }
    }

    private fun parsed(id: String, surface: String): Parsed =
        allParsed().single { it.id == id && it.proof.surface == surface }

    private fun fraction(entry: Parsed): Float {
        val facts = entry.dump.resultFor(entry.proof).facts
        return BoxProof.visibleFraction(facts.drawnRect, facts.windowRect)
    }

    private fun text(path: String): String =
        checkNotNull(ReplayProofTest::class.java.classLoader?.getResourceAsStream(path)) {
            "missing test resource: $path"
        }.bufferedReader().use { it.readText() }
}
