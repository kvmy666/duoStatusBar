package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * L2-6: the dual-SIM `cell label` line that the module log already printed must also appear in the dump,
 * immediately after `cellRaw`. The measured dual-SIM report is 20261130-153728:
 * `cellRaw=4 … cellSubs=[2, 1] cellPickedSub=2` plus a label line with subs [2, 1], default 2, LTE/LTE.
 */
class DiagCellLabelTest {

    private fun sample(slot: Int, sub: Int, dots: Int, rat: String = "LTE") = CellSample(
        slot = slot,
        subscriptionId = sub,
        raw = dots,
        count = 5,
        maxIndex = 4,
        rat = rat,
        dbm = -90,
        metric = "level",
        dots = dots,
        src = SignalMapping.SRC_PER_SUB,
        airplane = false
    )

    @Test
    fun `a dual-SIM reading appends the exact label line`() {
        val reading = CellReading(
            samples = listOf(sample(0, 2, 4), sample(1, 1, 3)),
            count = 5,
            defaultRaw = 4,
            defaultMaxIndex = 4,
            defaultDots = 4,
            defaultSub = 2,
            defaultSrc = SignalMapping.SRC_DEFAULT,
            airplane = false
        )
        val detail = GenerationDetail(2, 0, 13, "4G", "per-sub-data", true)

        assertEquals(
            "cell label sub=2 slot=0 netType=13 gen=4G src=per-sub-data dataEnabled=true",
            Diag.cellLabelLine(reading, detail)
        )
    }

    @Test
    fun `a single-SIM reading adds no line`() {
        val reading = CellReading(
            samples = listOf(sample(0, 1, 4)),
            count = 5,
            defaultRaw = 4,
            defaultMaxIndex = 4,
            defaultDots = 4,
            defaultSub = 1,
            defaultSrc = SignalMapping.SRC_DEFAULT,
            airplane = false
        )
        val detail = GenerationDetail(1, 0, 13, "4G", "per-sub-data", true)
        assertNull("a single SIM keeps the frozen dump: no label line", Diag.cellLabelLine(reading, detail))
    }

    @Test
    fun `appendReaders calls the label line after cellRaw`() {
        val code = diagSource().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
        val raw = code.indexOf("cellRaw=")
        val label = code.indexOf("cellLabelLine(cells, CellReader.lastGenerationDetail())")
        assertTrue("appendReaders must call cellLabelLine", label >= 0)
        assertTrue("the label line must follow cellRaw", label > raw)
    }

    /** Reads Diag.kt from the app module or its parents. */
    private fun diagSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/Diag.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("Diag.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
