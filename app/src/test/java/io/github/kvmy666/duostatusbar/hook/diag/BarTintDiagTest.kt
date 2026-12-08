package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.hook.BarTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37 B3: the per-surface tint facts are black/white tokens, never raw ARGB, and a white effective
 * tint over a black stock strip is the only mismatch.
 */
class BarTintDiagTest {

    @Test
    fun `a white effective tint over a black stock strip is a mismatch`() {
        val line = BarTintDiag.line(
            surface = "shade",
            source = "seed",
            commit = BarTint.WHITE,
            color = BarTint.WHITE,
            stock = BarTint.BLACK,
            shadeMeasured = false,
            commits = 3
        )
        assertEquals(
            "bar tint: surface=shade source=seed commit=WHITE color=WHITE stock=BLACK " +
                "shadeMeasured=false commits=3 mismatch=1",
            line
        )
        assertFalse("no raw ARGB: $line", line.contains("0x"))
    }

    @Test
    fun `matching effective and stock tints are not a mismatch`() {
        val line = BarTintDiag.line(
            surface = "home",
            source = "onDarkChanged",
            commit = BarTint.BLACK,
            color = BarTint.BLACK,
            stock = BarTint.BLACK,
            shadeMeasured = true,
            commits = 1
        )
        assertTrue(line, line.contains("commit=BLACK color=BLACK stock=BLACK"))
        assertTrue(line, line.endsWith("commits=1 mismatch=0"))
    }

    @Test
    fun `an absent source and colour stay none`() {
        val line = BarTintDiag.line(
            surface = "qs",
            source = "-",
            commit = 0,
            color = 0,
            stock = 0,
            shadeMeasured = true,
            commits = 0
        )
        assertEquals(
            "bar tint: surface=qs source=none commit=none color=none stock=none " +
                "shadeMeasured=true commits=0 mismatch=0",
            line
        )
    }

    @Test
    fun `a never-committed colour over a stock strip is not a mismatch`() {
        // Red before the C-lane measured rule: the effective tint fell back to `color` (BLACK), so it
        // disagreed with a WHITE stock even though nothing was ever committed (`commits=0`).
        val line = BarTintDiag.line(
            surface = "shade",
            source = "-",
            commit = 0,
            color = BarTint.BLACK,
            stock = BarTint.WHITE,
            shadeMeasured = true,
            commits = 0
        )
        assertTrue(line, line.contains("commit=none color=BLACK stock=WHITE"))
        assertTrue("no measured commit can never be a mismatch: $line", line.endsWith("mismatch=0"))
    }

    @Test
    fun `an unmeasured commit over a stock strip is not a mismatch`() {
        // Red before the C-lane measured rule: `effective` fell back to the commit (WHITE) and
        // disagreed with BLACK, even though the commit count proves the surface was never measured.
        val line = BarTintDiag.line(
            surface = "keyguard",
            source = "-",
            commit = BarTint.WHITE,
            color = 0,
            stock = BarTint.BLACK,
            shadeMeasured = false,
            commits = 0
        )
        assertTrue(line, line.contains("commit=WHITE color=none stock=BLACK"))
        assertTrue("an unmeasured commit can never be a mismatch: $line", line.endsWith("mismatch=0"))
    }
}
