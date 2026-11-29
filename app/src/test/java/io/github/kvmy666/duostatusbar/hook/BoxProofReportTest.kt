package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Rule 4: ONE proof line per surface per process, at most once; a passing proof emits nothing. */
class BoxProofReportTest {

    private val self = BoxNode(
        className = "DuoCanvasView",
        idName = "duo_canvas",
        left = 0,
        translationX = 0f,
        clipChildren = false,
        visibility = 0,
        alpha = 1f,
        bounds = Bounds(963, 34, 1016, 94),
        measuredWidth = 53,
        measuredHeight = 60,
        lpWidth = -1,
        lpHeight = -1,
        weight = 0f,
        clipToPadding = false,
        paddingLeft = 0,
        paddingRight = 0,
        paddingTop = 0,
        paddingBottom = 0,
        contentBounds = Bounds(963, 34, 1016, 94)
    )

    private fun result(
        surface: String = "main",
        failure: BoxFailure,
        chain: List<BoxNode> = listOf(self),
        globalVisibleRect: Bounds = Bounds(963, 34, 1016, 94)
    ): BoxProofResult {
        val facts = BoxFacts(
            attached = failure != BoxFailure.DETACHED,
            parentOk = failure != BoxFailure.WRONG_PARENT,
            selfVisible = failure != BoxFailure.VIEW_GONE,
            ancestorVisible = failure != BoxFailure.ANCESTOR_GONE &&
                failure != BoxFailure.ANCESTOR_INVISIBLE,
            ancestorInvisible = failure == BoxFailure.ANCESTOR_INVISIBLE,
            ancestorGone = failure == BoxFailure.ANCESTOR_GONE,
            alpha = if (failure == BoxFailure.ALPHA0) 0f else 1f,
            width = if (failure == BoxFailure.ZERO_SIZE) 0 else 53,
            height = if (failure == BoxFailure.ZERO_SIZE) 0 else 60,
            windowVisible = failure != BoxFailure.WINDOW_HIDDEN,
            windowSized = failure != BoxFailure.WINDOW_UNSIZED,
            viewRect = Bounds(963, 34, 1016, 94),
            windowRect = Bounds(0, 0, 1080, 2400),
            globalVisibleRect = globalVisibleRect,
            clipped = failure == BoxFailure.CLIPPED
        )
        val culprit = BoxProof.firstCulprit(failure, chain, facts.viewRect)
        return BoxProofResult(
            surface = surface,
            failure = failure,
            facts = facts,
            viewRect = facts.viewRect,
            windowWidth = 1080,
            windowHeight = 2400,
            culprit = culprit,
            chain = chain
        )
    }

    @Before
    fun reset() {
        BoxProofReport.resetForTest()
        L.clearRecentForTest()
    }

    @Test
    fun `a passing proof records and logs nothing`() {
        assertFalse(BoxProofReport.record(result(failure = BoxFailure.OK)))
        assertNull(BoxProofReport.line("main"))
        assertTrue(BoxProofReport.dumpLines().isEmpty())
        assertFalse(L.recentText().contains("visibility proof failed"))
    }

    @Test
    fun `only the first failure per surface is retained`() {
        val first = result(failure = BoxFailure.OFFSCREEN)
        assertTrue(BoxProofReport.record(first))

        val second = result(failure = BoxFailure.ZERO_SIZE)
        assertFalse("the surface already has its one line", BoxProofReport.record(second))

        assertEquals(first.line, BoxProofReport.line("main"))
        val dump = BoxProofReport.dumpLines()
        assertTrue("main line in dump", dump.any { it == "  " + first.line })
        assertFalse("the later reason is not retained", dump.any { it.contains("zero-size") })
        // A second surface gets its own line.
        assertTrue(BoxProofReport.record(result(surface = "shade header", failure = BoxFailure.ALPHA0)))
        assertEquals(2, BoxProofReport.dumpLines().count { it.startsWith("  visibility proof failed") })
    }

    @Test
    fun `the dump retains the ancestor chain`() {
        assertTrue(BoxProofReport.record(result(failure = BoxFailure.OFFSCREEN)))
        val dump = BoxProofReport.dumpLines()
        assertTrue("one line plus one chain node", dump.size >= 2)
        assertTrue(dump.any { it.contains("DuoCanvasView#duo_canvas") })
    }

    @Test
    fun `reset clears the process-wide record`() {
        assertTrue(BoxProofReport.record(result(failure = BoxFailure.OFFSCREEN)))
        BoxProofReport.resetForTest()
        assertTrue(BoxProofReport.dumpLines().isEmpty())
        assertNull(BoxProofReport.line("main"))
    }
}
