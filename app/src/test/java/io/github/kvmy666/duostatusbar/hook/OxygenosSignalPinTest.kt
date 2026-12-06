package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37-INT owner decision (2026-12-06): on the OxygenOS path the stock cell icon is drawn from the
 * vendor level pair with **four** bars (A4's vendor-level source, N=4), so Duo's dots and iOS's bars
 * follow those bars one to one. Wi-Fi is the four-level source that keeps its existing 4 -> 3 arc
 * compression unchanged.
 *
 * This file pins both rules on that vendor path. The five-bar cell table belongs to ROMs that really
 * draw five bars and is deliberately not exercised here.
 */
class OxygenosSignalPinTest {

    // ---- cell: vendor level pair present, the stock icon draws N=4 ----

    @Test
    fun `oxygenos vendor pair draws four bars for zero through four`() {
        for (b in 0..4) {
            assertEquals(
                "vendor bar b=$b",
                StockSignal(b, 4, true, SignalMapping.STOCK_SRC_VENDOR),
                SignalMapping.stockFromInputs(
                    intArrayOf(b, 0),
                    aospLevel = 0,
                    voiceReg = SignalMapping.REG_IN_SERVICE,
                    dataReg = SignalMapping.REG_IN_SERVICE,
                    inflate = false
                )
            )
        }
    }

    @Test
    fun `oxygenos four bars are identity dots and no service is zero`() {
        // No five-bar option on this phone: stock b of four maps straight onto b dots (0 -> 0).
        assertEquals(listOf(0, 1, 2, 3, 4), (0..4).map { SignalMapping.dotsForStockBars(it, 4, true) })
        for (b in 0..4) {
            assertEquals("no service at b=$b", 0, SignalMapping.dotsForStockBars(b, 4, false))
        }
    }

    @Test
    fun `oxygenos vendor pair not in service draws zero dots`() {
        val out = SignalMapping.stockFromInputs(
            intArrayOf(4, 0),
            aospLevel = 4,
            voiceReg = 1,
            dataReg = 1,
            inflate = false
        )
        assertEquals(StockSignal(0, 4, false, SignalMapping.STOCK_SRC_VENDOR), out)
        assertEquals(0, SignalMapping.dotsFor(out))
    }

    @Test
    fun `oxygenos vendor samples flow one to one into ios sim levels`() {
        // p152 capture (07:45:16): stock drew slot0/sub2 = 4/4 and slot1/sub1 = 3/4 on the vendor pair
        // while getLevel was 2 and 3, so the drawn vendor level (not raw + 1) is the source.
        val sub2 = SignalMapping.stockFromInputs(
            intArrayOf(4, 0), aospLevel = 2, voiceReg = 0, dataReg = 0, inflate = false
        )
        val sub1 = SignalMapping.stockFromInputs(
            intArrayOf(3, 0), aospLevel = 3, voiceReg = 0, dataReg = 0, inflate = false
        )
        val samples = listOf(
            sample(slot = 0, sub = 2, stock = sub2),
            sample(slot = 1, sub = 1, stock = sub1)
        )

        // Duo: the SIM selection draws each sample's dots.
        assertEquals(4, SignalMapping.selectCell("sim1", samples, defaultDots = 0, defaultSub = 2).dots)
        assertEquals(3, SignalMapping.selectCell("sim2", samples, defaultDots = 0, defaultSub = 2).dots)

        // iOS: SimSignal.level is the same dots value (IosBlockGeometry cellBars/cellDots).
        val sims = samples.map { SimSignal(it.slot, it.subscriptionId, it.dots) }
        assertEquals(listOf(4, 3), sims.map { it.level })
        assertEquals(listOf(4, 3), samples.map { it.dots })
        assertTrue(samples.all { SignalMapping.cellSampleDotsProven(it) })
    }

    // ---- Wi-Fi: the four-level stock source keeps its three-arc compression ----

    @Test
    fun `oxygenos four level wifi source keeps its three arc compression`() {
        // Stock bars 1-2 -> arc 1, 3 -> arc 2, 4 -> arc 3; 0 is no signal.
        assertEquals(
            listOf(0, 1, 1, 2, 3),
            (0..4).map { SignalMapping.wifiDotsForStockBars(it) }
        )
        // The existing Duo name resolves to the same rule for the bars a link actually has.
        assertEquals(listOf(1, 1, 2, 3), (1..4).map { DuoMapping.wifiBars(it) })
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
