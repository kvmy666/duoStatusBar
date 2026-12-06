package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37-A4: Duo dots / iOS bars follow what the SYSTEM bar draws (stock b of N), not `raw + 1`.
 *
 * Owner table: no service -> 0; N=5 -> [0,1,1,2,3,4]; N=4 -> identity; other N proportional with a
 * lit bar never below one dot. The reader half is driven with fake platform objects carrying the same
 * method names SystemUI reads (R37 inventory A2, E2).
 */
class StockSignalMappingTest {

    // ---- Step 1: the pure owner table ----

    @Test
    fun `five drawn bars follow the owner table`() {
        assertEquals(listOf(0, 1, 1, 2, 3, 4), (0..5).map { SignalMapping.dotsForStockBars(it, 5, true) })
    }

    @Test
    fun `four drawn bars are identity`() {
        assertEquals(listOf(0, 1, 2, 3, 4), (0..4).map { SignalMapping.dotsForStockBars(it, 4, true) })
    }

    @Test
    fun `six drawn bars are proportional and a lit bar is never zero`() {
        assertEquals(
            listOf(0, 1, 1, 2, 3, 3, 4),
            (0..6).map { SignalMapping.dotsForStockBars(it, 6, true) }
        )
        for (n in 1..8) for (b in 1..n) {
            assertTrue("b=$b N=$n", SignalMapping.dotsForStockBars(b, n, true) in 1..4)
        }
        assertEquals(listOf(0, 1, 3, 4), (0..3).map { SignalMapping.dotsForStockBars(it, 3, true) })
    }

    @Test
    fun `no service is zero for every count and bar`() {
        for (n in 1..8) for (b in 0..n) assertEquals(0, SignalMapping.dotsForStockBars(b, n, false))
    }

    @Test
    fun `out of range bars are clamped to the drawn count`() {
        assertEquals(4, SignalMapping.dotsForStockBars(9, 5, true))
        assertEquals(4, SignalMapping.dotsForStockBars(9, 4, true))
        assertEquals(0, SignalMapping.dotsForStockBars(-1, 4, true))
        assertEquals(0, SignalMapping.dotsForStockBars(2, 0, true))
    }

    // ---- the vendor level pair (stock non-CT branch) ----

    @Test
    fun `vendor pair picks the first level, the second when the first is empty`() {
        assertEquals(3, SignalMapping.vendorShownLevel(intArrayOf(3, 1), 0, 0))
        assertEquals(2, SignalMapping.vendorShownLevel(intArrayOf(0, 2), 0, 0))
    }

    @Test
    fun `vendor pair uses the data level when only data is registered`() {
        assertEquals(1, SignalMapping.vendorShownLevel(intArrayOf(3, 1), 1, 0))
        assertEquals(3, SignalMapping.vendorShownLevel(intArrayOf(3, 1), 1, 1))
        assertEquals(3, SignalMapping.vendorShownLevel(intArrayOf(3, 1), null, null))
    }

    @Test
    fun `an unusable vendor pair falls back to the platform mirror`() {
        assertNull(SignalMapping.vendorShownLevel(null, 0, 0))
        assertNull(SignalMapping.vendorShownLevel(intArrayOf(3), 0, 0))
        assertNull(SignalMapping.vendorShownLevel(intArrayOf(1, 2, 3), 0, 0))
        assertNull(SignalMapping.vendorShownLevel(intArrayOf(5, 1), 0, 0))
        assertNull(SignalMapping.vendorShownLevel(intArrayOf(-1, 1), 0, 0))
    }

    // ---- stockFromInputs: N and b the way SystemUI computes them ----

    @Test
    fun `vendor path draws four bars and ignores inflate`() {
        val s = SignalMapping.stockFromInputs(intArrayOf(4, 0), aospLevel = 2, voiceReg = 0, dataReg = 0, inflate = true)
        assertEquals(StockSignal(4, 4, true, SignalMapping.STOCK_SRC_VENDOR), s)
    }

    @Test
    fun `aosp path without inflate is level of four`() {
        assertEquals(
            listOf(0, 1, 2, 3, 4),
            (0..4).map { SignalMapping.stockFromInputs(null, it, 0, 0, inflate = false).bars }
        )
        assertEquals(4, SignalMapping.stockFromInputs(null, 3, 0, 0, false).levels)
    }

    @Test
    fun `aosp path with inflate is level plus one of five`() {
        val s = (0..4).map { SignalMapping.stockFromInputs(null, it, 0, 0, inflate = true) }
        assertEquals(listOf(1, 2, 3, 4, 5), s.map { it.bars })
        assertTrue(s.all { it.levels == 5 && it.src == SignalMapping.STOCK_SRC_PLATFORM })
    }

    @Test
    fun `not in service draws nothing on both paths`() {
        val vendor = SignalMapping.stockFromInputs(intArrayOf(4, 4), 4, voiceReg = 1, dataReg = 1, inflate = false)
        val aosp = SignalMapping.stockFromInputs(null, 4, voiceReg = 2, dataReg = 1, inflate = true)
        assertEquals(0, vendor.bars)
        assertEquals(0, aosp.bars)
        assertEquals(0, SignalMapping.dotsFor(vendor))
        assertEquals(0, SignalMapping.dotsFor(aosp))
    }

    @Test
    fun `data-only registration counts as in service`() {
        assertTrue(SignalMapping.stockInService(1, 0))
        assertTrue(SignalMapping.stockInService(null, null))
        assertEquals(false, SignalMapping.stockInService(1, null))
    }

    // ---- end to end: owner table to Duo dots and iOS bars ----

    @Test
    fun `aosp five-bar carrier maps the owner table end to end`() {
        // inflate on: stock b = level + 1 of 5 -> dots [1,1,2,3,4] for level 0..4.
        val dots = (0..4).map { SignalMapping.dotsFor(SignalMapping.stockFromInputs(null, it, 0, 0, true)) }
        assertEquals(listOf(1, 1, 2, 3, 4), dots)
    }

    @Test
    fun `p152 capture maps to the bars the stock icon drew`() {
        // tree-off-home.txt / off-home.png 07:45:16: stock drew sub2 4/4, sub1 3/4 while getLevel was 2 and 3.
        val sub2 = SignalMapping.stockFromInputs(intArrayOf(4, 0), aospLevel = 2, voiceReg = 0, dataReg = 0, inflate = false)
        val sub1 = SignalMapping.stockFromInputs(intArrayOf(3, 0), aospLevel = 3, voiceReg = 0, dataReg = 0, inflate = false)
        val samples = listOf(sample(0, 2, sub2), sample(1, 1, sub1))
        // Duo: the SIM selection draws the sample dots.
        assertEquals(4, SignalMapping.selectCell("sim1", samples, 0, 2).dots)
        assertEquals(3, SignalMapping.selectCell("sim2", samples, 0, 2).dots)
        // iOS: SimSignal.level is the same dots value (IosBlockGeometry cellBars/cellDots).
        val sims = samples.map { SimSignal(it.slot, it.subscriptionId, it.dots) }
        assertEquals(listOf(4, 3), sims.map { it.level })
        assertTrue(samples.all { SignalMapping.cellSampleDotsProven(it) })
    }

    @Test
    fun `cell map line carries stock source service and dots`() {
        val s = StockSignal(3, 4, true, SignalMapping.STOCK_SRC_VENDOR)
        assertEquals(
            "cell map sim=0 stock=3/4 src=platform-vendor service=true dots=3",
            SignalMapping.cellMapLine("0", s, SignalMapping.dotsFor(s))
        )
    }

    // ---- the reader with fake platform objects ----

    @Suppress("unused")
    class FakeVendorStrength(private val level: Int, private val pair: IntArray) {
        fun getLevel(): Int = level
        fun getSignalStrengthLevel(): IntArray = pair
    }

    @Suppress("unused")
    class FakeHiddenVendorStrength(private val level: Int, private val pair: IntArray) {
        fun getLevel(): Int = level
        private fun getSignalStrengthLevel(): IntArray = pair
    }

    @Suppress("unused")
    class FakeAospStrength(private val level: Int) {
        fun getLevel(): Int = level
    }

    @Suppress("unused")
    class FakeServiceState(private val voice: Int, private val data: Int) {
        fun getVoiceRegState(): Int = voice
        fun getDataRegState(): Int = data
    }

    @Suppress("unused")
    class FakePublicServiceState(private val voice: Int) {
        fun getState(): Int = voice
    }

    @Test
    fun `reader prefers the vendor pair and never asks for inflate`() {
        var asked = 0
        val s = CellReader.stockSignal(FakeVendorStrength(2, intArrayOf(4, 0)), FakeServiceState(0, 0)) {
            asked++
            true
        }
        assertEquals(StockSignal(4, 4, true, SignalMapping.STOCK_SRC_VENDOR), s)
        assertEquals(0, asked)
    }

    @Test
    fun `reader reads a non-public vendor getter`() {
        val s = CellReader.stockSignal(FakeHiddenVendorStrength(1, intArrayOf(3, 0)), FakeServiceState(0, 0)) { false }
        assertEquals(3, s.bars)
        assertEquals(SignalMapping.STOCK_SRC_VENDOR, s.src)
    }

    @Test
    fun `reader falls back to the aosp mirror with carrier inflate`() {
        var asked = 0
        val s = CellReader.stockSignal(FakeAospStrength(3), FakeServiceState(0, 0)) {
            asked++
            true
        }
        assertEquals(StockSignal(4, 5, true, SignalMapping.STOCK_SRC_PLATFORM), s)
        assertEquals(1, asked)
        assertEquals(3, SignalMapping.dotsFor(s))
    }

    @Test
    fun `reader maps out of service to zero and keeps a failed inflate read off`() {
        val off = CellReader.stockSignal(FakeAospStrength(4), FakePublicServiceState(1)) { false }
        assertEquals(0, SignalMapping.dotsFor(off))
        val failed = CellReader.stockSignal(FakeAospStrength(2), null) { error("binder died") }
        assertEquals(StockSignal(2, 4, true, SignalMapping.STOCK_SRC_PLATFORM), failed)
    }

    private fun sample(slot: Int, sub: Int, stock: StockSignal) = CellSample(
        slot = slot,
        subscriptionId = sub,
        raw = -1,
        count = 5,
        maxIndex = 4,
        rat = "Lte",
        dbm = -105,
        metric = "rsrp",
        dots = SignalMapping.dotsFor(stock),
        src = SignalMapping.SRC_PER_SUB,
        airplane = false,
        stock = stock
    )
}
