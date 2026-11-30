package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.hook.TintStabilizer.TintDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The colour stabiliser, replayed from the measured One UI 9 report 20261130-122727.
 *
 * Evidence: `.pm/evidence/u1130/duo-report-20261130-122727/module-log.txt:103,125-126,133-155,162-163`
 * (27 `icon colour ->` lines in 7.48 s). The first reading is black at `1796021695606`; the callbacks
 * then arrive in pairs 16 ms apart (`...698142`/`...698158`, `...698957`/`...698958`) and the shade/keyguard
 * attach produces 22 flips between `...698957` and `...699074` (117 ms). The last reading is black at
 * `...703089`. A 16 ms pair is one transition, not two; a 117 ms burst is one transition, not 22.
 */
class TintStabilizerTest {

    private fun commits(decisions: List<TintDecision>): List<Int> =
        decisions.filterIsInstance<TintDecision.Commit>().map { it.color }

    @Test
    fun `the 122727 burst commits at most twice and settles on the last colour`() {
        val stabilizer = TintStabilizer()
        // Exact measured stream (module-log.txt:103,125-126,133-155,162-163), last six digits of the
        // report's monotonic timestamps. The `icon colour ->` line is logged only when the resolved
        // colour changes, so this is the resolved stream, not the raw callback stream (which repeats
        // each of these because both onDarkChanged and setIconColor are hooked - the duplicate tests
        // below cover the 16 ms repeat).
        val measured = listOf(
            695606L to BarTint.BLACK,
            698142L to BarTint.WHITE,
            698158L to BarTint.BLACK,
            698957L to BarTint.WHITE,
            698958L to BarTint.BLACK,
            698965L to BarTint.WHITE,
            698966L to BarTint.BLACK,
            698987L to BarTint.WHITE,
            698989L to BarTint.BLACK,
            699003L to BarTint.WHITE,
            699005L to BarTint.BLACK,
            699015L to BarTint.WHITE,
            699017L to BarTint.BLACK,
            699031L to BarTint.WHITE,
            699032L to BarTint.BLACK,
            699040L to BarTint.WHITE,
            699042L to BarTint.BLACK,
            699049L to BarTint.WHITE,
            699052L to BarTint.BLACK,
            699057L to BarTint.WHITE,
            699059L to BarTint.BLACK,
            699066L to BarTint.WHITE,
            699067L to BarTint.BLACK,
            699073L to BarTint.WHITE,
            699074L to BarTint.BLACK,
            703038L to BarTint.WHITE,
            703089L to BarTint.BLACK,
        )
        val decisions = measured.map { (at, color) -> stabilizer.reading(color, at) }
        val quietAt = 703089L + TintStabilizer.QUIET_MS
        val settle = stabilizer.settle(quietAt)
        // A quiescent surface must not re-commit on the next settle pass.
        val secondSettle = stabilizer.settle(quietAt + 1000L)
        val all = commits(decisions + settle + secondSettle)

        assertTrue("the burst must not repaint per callback: $all", all.size <= 2)
        // The stream ends on the committed black (703089), so the settle has nothing new to apply.
        assertEquals("no re-commit once the burst has settled", TintDecision.None, settle)
        assertEquals("a second quiet settle must not commit again", TintDecision.None, secondSettle)
    }

    @Test
    fun `a quiescent surface does not re-commit on later settles`() {
        val stabilizer = TintStabilizer()
        assertEquals(TintDecision.Commit(BarTint.BLACK), stabilizer.reading(BarTint.BLACK, 0L))
        // Nothing has moved since the commit: every quiet pass is a no-op.
        assertEquals(TintDecision.None, stabilizer.settle(TintStabilizer.QUIET_MS))
        assertEquals(TintDecision.None, stabilizer.settle(TintStabilizer.QUIET_MS + 1000L))
    }

    @Test
    fun `a real change commits on a second reading 40 ms later`() {
        val stabilizer = TintStabilizer()
        assertEquals(TintDecision.Commit(BarTint.BLACK), stabilizer.reading(BarTint.BLACK, 0L))
        assertEquals(TintDecision.Schedule(TintStabilizer.QUIET_MS), stabilizer.reading(BarTint.WHITE, 1000L))
        // 50 ms is above the 40 ms pairing gap, so this is a real second reading, not a paired callback.
        assertEquals(TintDecision.Commit(BarTint.WHITE), stabilizer.reading(BarTint.WHITE, 1050L))
    }

    @Test
    fun `a single real change commits after the quiet window`() {
        val stabilizer = TintStabilizer()
        stabilizer.reading(BarTint.BLACK, 0L)
        assertTrue(stabilizer.reading(BarTint.WHITE, 1000L) is TintDecision.Schedule)
        assertEquals(TintDecision.Commit(BarTint.WHITE), stabilizer.settle(1000L + TintStabilizer.QUIET_MS))
    }

    @Test
    fun `a 16 ms paired duplicate does not commit before the quiet window`() {
        val stabilizer = TintStabilizer()
        stabilizer.reading(BarTint.BLACK, 0L)
        assertTrue(stabilizer.reading(BarTint.WHITE, 1000L) is TintDecision.Schedule)
        // Both hooks deliver the same colour 16 ms apart: one transition, not two confirmations.
        assertTrue(stabilizer.reading(BarTint.WHITE, 1016L) is TintDecision.Schedule)
        // 84 ms of quiet is not the 150 ms window yet.
        assertTrue(stabilizer.settle(1100L) !is TintDecision.Commit)
        assertEquals(TintDecision.Commit(BarTint.WHITE), stabilizer.settle(1016L + TintStabilizer.QUIET_MS))
    }

    @Test
    fun `a reading equal to the current colour clears a pending candidate`() {
        val stabilizer = TintStabilizer()
        stabilizer.reading(BarTint.BLACK, 0L)
        stabilizer.reading(BarTint.WHITE, 1000L)
        assertEquals(TintDecision.None, stabilizer.reading(BarTint.BLACK, 1010L))
        // The burst ended on the committed colour; the settle must neither flip it to white nor
        // re-commit the black that is already on screen.
        assertEquals(TintDecision.None, stabilizer.settle(1010L + TintStabilizer.QUIET_MS))
    }

    @Test
    fun `M17 still accepts only an opaque int as the tint`() {
        // 200 is a dark-intensity int (zero alpha), never a colour.
        assertEquals(BarTint.BLACK, BarTint.pickTint(arrayOf(arrayListOf<Any>(), 200, BarTint.BLACK)))
        assertEquals(0, BarTint.pickTint(arrayOf(arrayListOf<Any>(), 200)))
        assertEquals(BarTint.BLACK, BarTint.pickTint(arrayOf(0xFF000000.toInt())))
        assertEquals(BarTint.WHITE, BarTint.pickTint(arrayOf(0xFFFFFFFF.toInt())))
        assertEquals(0, BarTint.pickTint(arrayOf(0x00FFFFFF)))
    }
}
