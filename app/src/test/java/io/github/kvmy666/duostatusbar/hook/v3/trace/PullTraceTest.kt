package io.github.kvmy666.duostatusbar.hook.v3.trace

import io.github.kvmy666.duostatusbar.hook.buildDiagnosticDump
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The pull trace is a bounded, off-by-default report aid; these tests use a plain millisecond clock. */
class PullTraceTest {

    private var now = 0L

    @Before
    fun setUp() {
        PullTrace.resetForTest()
        now = 0L
        PullTrace.clockForTest = { now }
    }

    @After
    fun tearDown() {
        PullTrace.resetForTest()
    }

    private fun record(
        surface: String = "home",
        fraction: Float = 0.5f,
        blockVisible: Boolean = true,
        blockAlpha: Float = 1f,
        bounds: String = "0,0,1,1",
        held: Int = 1,
        ignored: String = "qs",
        pieces: String = "sig,wifi,bat",
        creations: Int = 1,
        reasserts: Int = 0,
        rowWidth: Int = 228,
        headerAlpha: Float = 1f,
        ancestorAlpha: Float = 1f
    ) {
        PullTrace.frame(
            surface, fraction, blockVisible, blockAlpha, bounds, held, ignored, pieces,
            creations, reasserts, rowWidth, headerAlpha, ancestorAlpha
        )
    }

    @Test
    fun `off records nothing and the dump is empty`() {
        PullTrace.enabled = false
        record()
        assertFalse(PullTrace.enabled)
        assertEquals(0, PullTrace.sizeForTest())
        assertTrue(PullTrace.dumpLines().isEmpty())
    }

    @Test
    fun `one frame has the exact fields and sanitized free text`() {
        PullTrace.enabled = true
        now = 1234
        PullTrace.frame(
            surface = "home\nslot",
            fraction = 1.5f,
            blockVisible = true,
            blockAlpha = -0.2f,
            blockBounds = "0,0,10\t10",
            heldVisibleDescendants = 2,
            ignoredSlots = "   ",
            pieces = "sig,wifi,bat",
            creations = 3,
            reasserts = 4,
            rowWidth = 229,
            headerAlpha = 0.5f,
            ancestorAlpha = 0.25f
        )
        assertEquals(
            listOf(
                "v3 trace: t=+1234ms surface=home slot fraction=1.000 block=visible " +
                    "alpha=0.00 bounds=0,0,10 10 heldVisible=2 ignored=- pieces=sig,wifi,bat " +
                    "creations=3 reasserts=4 rowWidth=229 headerAlpha=0.500 ancAlpha=0.250"
            ),
            PullTrace.dumpLines()
        )
    }

    @Test
    fun `unknown row width and alphas format as minus one`() {
        PullTrace.enabled = true
        record(rowWidth = -1, headerAlpha = -1f, ancestorAlpha = -1f)
        val line = PullTrace.dumpLines().single()
        assertTrue(line, line.contains("rowWidth=-1 headerAlpha=-1 ancAlpha=-1"))
    }

    @Test
    fun `a battery only block names only the battery piece`() {
        PullTrace.enabled = true
        record(pieces = "bat")
        assertTrue(PullTrace.dumpLines().single().contains("pieces=bat"))
    }

    @Test
    fun `free text is capped at 120 characters`() {
        PullTrace.enabled = true
        record(surface = "x".repeat(130))
        val line = PullTrace.dumpLines().single()
        assertTrue("capped field: $line", line.contains("surface=" + "x".repeat(120)))
        assertFalse("field longer than the cap: $line", line.contains("x".repeat(121)))
    }

    @Test
    fun `the ring keeps the newest two thousand frames and drops the oldest`() {
        PullTrace.enabled = true
        for (i in 1..2001) record(creations = i)
        assertEquals(2000, PullTrace.sizeForTest())
        val lines = PullTrace.dumpLines()
        assertEquals(2000, lines.size)
        assertTrue("oldest frame must be dropped: ${lines.first()}", lines.first().contains("creations=2"))
        assertTrue("newest frame must survive: ${lines.last()}", lines.last().contains("creations=2001"))
    }

    @Test
    fun `the window auto offs after five minutes and only false then true re arms`() {
        PullTrace.enabled = true
        now = PullTrace.AUTO_OFF_MS - 1
        record(creations = 1)
        assertEquals(1, PullTrace.sizeForTest())
        assertTrue(PullTrace.enabled)

        now = PullTrace.AUTO_OFF_MS
        record(creations = 2)
        assertEquals("a frame after the deadline must not be recorded", 1, PullTrace.sizeForTest())
        assertFalse("the getter must be false after the deadline", PullTrace.enabled)

        // A repeated `true` after expiry must not re-arm or clear the last session.
        PullTrace.enabled = true
        assertFalse(PullTrace.enabled)
        assertEquals(1, PullTrace.sizeForTest())
        record(creations = 3)
        assertEquals(1, PullTrace.sizeForTest())

        // Turning it off keeps the buffer for the next report.
        PullTrace.enabled = false
        assertFalse(PullTrace.enabled)
        assertEquals(1, PullTrace.sizeForTest())
        assertTrue(PullTrace.dumpLines().single().contains("creations=1"))

        // false -> true is a fresh session, so the old buffer is cleared.
        now = PullTrace.AUTO_OFF_MS * 2
        PullTrace.enabled = true
        assertTrue(PullTrace.enabled)
        assertEquals(0, PullTrace.sizeForTest())
        record(creations = 4)
        assertEquals(1, PullTrace.sizeForTest())
        assertTrue(PullTrace.dumpLines().single().contains("creations=4"))
        assertTrue(PullTrace.dumpLines().single().contains("t=+0ms"))
    }

    @Test
    fun `a re-arm during formatting never mixes the old frame into the new session`() {
        PullTrace.enabled = true
        record(creations = 1)
        assertEquals(1, PullTrace.sizeForTest())

        var rearmed = false
        PullTrace.beforeAppendForTest = {
            if (!rearmed) {
                rearmed = true
                PullTrace.enabled = false
                now += 10
                PullTrace.enabled = true
            }
        }
        record(creations = 2)
        PullTrace.beforeAppendForTest = null

        assertEquals("the frame formatted before the re-arm must be dropped", 0, PullTrace.sizeForTest())
        assertTrue(PullTrace.dumpLines().isEmpty())

        record(creations = 3)
        assertEquals(1, PullTrace.sizeForTest())
        assertTrue(PullTrace.dumpLines().single().contains("creations=3"))
        assertFalse(PullTrace.dumpLines().single().contains("creations=2"))
    }

    @Test
    fun `dumpLines is a non destructive copy`() {
        PullTrace.enabled = true
        record(creations = 1)
        val snapshot = PullTrace.dumpLines()
        assertEquals(1, snapshot.size)
        record(creations = 2)
        assertEquals("the earlier snapshot must not change", 1, snapshot.size)
        assertEquals(2, PullTrace.dumpLines().size)
        assertEquals(2, PullTrace.sizeForTest())
    }

    @Test
    fun `the report dump gains a trace section only when frames exist`() {
        val without = buildDiagnosticDump("tree", "log", emptyList())
        assertEquals(
            "tree\n=== module log (from the module, no root needed) ===\nlog\n",
            without
        )
        assertFalse(without.contains("v3 trace:"))

        val frame = "v3 trace: t=+0ms surface=home fraction=1.000 block=visible alpha=1.00 " +
            "bounds=0,0,1,1 heldVisible=0 ignored=- pieces=sig,wifi,bat creations=1 reasserts=0"
        val with = buildDiagnosticDump("tree", "log", listOf(frame))
        assertTrue(with.contains("=== v3 pull trace (1 frames) ==="))
        assertTrue("the report must carry the trace lines: $with", with.contains("v3 trace: t=+0ms"))
        assertTrue(with.startsWith("tree"))
        assertTrue(with.indexOf("v3 trace:") > with.indexOf("=== module log"))
    }
}
