package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bar-colour capture must read the resolved tint and never a `darkIntensity`.
 *
 * HyperOS 3 passes `onDarkChanged`'s intensity as an int, and the old "first int" rule read that 0..255
 * value as a colour, so the element flipped black/white several times a second. Only an opaque ARGB value
 * may be taken as the tint.
 */
class BarTintTest {

    @Test
    fun `the trailing opaque int is the tint`() {
        // onDarkChanged(areas, darkIntensity, tint): the tint is the last int, and it is opaque.
        assertEquals(
            BarTint.WHITE,
            BarTint.pickTint(arrayOf(arrayListOf<Any>(), 0.5f, BarTint.WHITE))
        )
        assertEquals(
            BarTint.BLACK,
            BarTint.pickTint(arrayOf<Any?>(arrayListOf<Any>(), 0.5f, BarTint.BLACK))
        )
    }

    @Test
    fun `an int dark-intensity is not mistaken for a colour`() {
        // A 0..255 intensity has a zero alpha byte, so it is skipped; the real tint after it wins.
        assertEquals(BarTint.BLACK, BarTint.pickTint(arrayOf(arrayListOf<Any>(), 200, BarTint.BLACK)))
        // Intensity alone cannot be a colour: nothing is captured.
        assertEquals(0, BarTint.pickTint(arrayOf(arrayListOf<Any>(), 200)))
        assertEquals(0, BarTint.pickTint(arrayOf(1)))
    }

    @Test
    fun `no int arguments means no capture`() {
        assertEquals(0, BarTint.pickTint(arrayOf("x", 0.5f, true)))
        assertEquals(0, BarTint.pickTint(emptyArray()))
    }

    @Test
    fun `the first reading commits immediately`() {
        BarTint.reset()
        assertEquals(true, BarTint.update(BarTint.WHITE))
    }

    @Test
    fun `a real change needs two consecutive readings`() {
        BarTint.reset()
        BarTint.update(BarTint.WHITE)
        // One black reading is not enough; the scrim may still be animating.
        assertEquals(false, BarTint.update(BarTint.BLACK))
        // The second agreeing reading commits the switch.
        assertEquals(true, BarTint.update(BarTint.BLACK))
    }

    @Test
    fun `an alternating stream never repaints`() {
        BarTint.reset()
        BarTint.update(BarTint.WHITE)
        // The Samsung Android 17 report: onDarkChanged alternates every callback. None of these may
        // commit, so the element does not flicker.
        repeat(6) {
            assertEquals(false, BarTint.update(BarTint.BLACK))
            assertEquals(false, BarTint.update(BarTint.WHITE))
        }
    }

    // ------------------------------------------------------------ R27 observed source

    @Test
    fun `an observation captures the source raw colour intensity and areas`() {
        val floatShape = BarTint.observationOf(
            arrayOf<Any?>(arrayListOf<Any>(1, 2), 0.5f, BarTint.WHITE),
            "onDarkChanged"
        )
        assertEquals("onDarkChanged", floatShape.source)
        assertEquals(BarTint.WHITE, floatShape.rawColor)
        assertEquals("0.5", floatShape.intensity)
        assertEquals(2, floatShape.areas)

        // HyperOS 3 passes the intensity as an int; the areas may be a primitive array.
        val intShape = BarTint.observationOf(
            arrayOf<Any?>(intArrayOf(1, 2, 3), 200, BarTint.BLACK),
            "setIconColor"
        )
        assertEquals("setIconColor", intShape.source)
        assertEquals(BarTint.BLACK, intShape.rawColor)
        assertEquals("200", intShape.intensity)
        assertEquals(3, intShape.areas)
    }

    @Test
    fun `an unknown shape yields no areas and no intensity instead of guessing`() {
        val observation = BarTint.observationOf(arrayOf<Any?>("x", true, BarTint.BLACK), "onDarkChanged")
        assertEquals(0, observation.areas)
        assertEquals("-", observation.intensity)
        assertEquals(BarTint.BLACK, observation.rawColor)
    }

    @Test
    fun `the observed source token is distinct per callback`() {
        val args = arrayOf<Any?>(arrayListOf<Any>(), 0.5f, BarTint.BLACK)
        assertNotEquals(
            BarTint.observationOf(args, "onDarkChanged").source,
            BarTint.observationOf(args, "setIconColor").source
        )
    }

    @Test
    fun `the snapshot counts true commits across a burst and a settle`() {
        BarTint.reset()
        val owner = Any()
        val first = BarTint.observationOf(
            arrayOf<Any?>(arrayListOf<Any>(1), 0.5f, BarTint.BLACK),
            "onDarkChanged"
        )
        assertTrue(BarTint.update(BarTint.BLACK, owner, 0L, first))

        val white = BarTint.observationOf(
            arrayOf<Any?>(arrayListOf<Any>(1, 2), 0.2f, BarTint.WHITE),
            "setIconColor"
        )
        // One white reading is not a commit; the second 50 ms later is.
        assertFalse(BarTint.update(BarTint.WHITE, owner, 1000L, white))
        assertTrue(BarTint.update(BarTint.WHITE, owner, 1050L, white))

        val fact = BarTint.diagnosticSnapshot().single()
        assertSame(owner, fact.owner)
        assertEquals("setIconColor", fact.source)
        assertEquals(BarTint.WHITE, fact.rawColor)
        assertEquals(BarTint.WHITE, fact.color)
        assertEquals("0.2", fact.intensity)
        assertEquals(2, fact.areas)
        assertEquals("two stabilizer commits, not two captured owners", 2, fact.commits)
        assertEquals(1050L, fact.lastAtMs)
    }

    @Test
    fun `a settle commit reuses the last observation`() {
        BarTint.reset()
        val owner = Any()
        assertTrue(
            BarTint.update(
                BarTint.BLACK,
                owner,
                0L,
                BarTint.observationOf(arrayOf<Any?>(arrayListOf<Any>(1), 0.5f, BarTint.BLACK), "onDarkChanged")
            )
        )
        assertFalse(
            BarTint.update(
                BarTint.WHITE,
                owner,
                1000L,
                BarTint.observationOf(arrayOf<Any?>(arrayListOf<Any>(1), 0.9f, BarTint.WHITE), "setIconColor")
            )
        )
        BarTint.settleForTest(1000L + TintStabilizer.QUIET_MS)

        val fact = BarTint.diagnosticSnapshot().single()
        assertEquals("a settle has no callback of its own", "setIconColor", fact.source)
        assertEquals(BarTint.WHITE, fact.rawColor)
        assertEquals("0.9", fact.intensity)
        assertEquals(2, fact.commits)
    }

    @Test
    fun `a pending reading does not overwrite the observation that produced the commit`() {
        BarTint.reset()
        val owner = Any()
        assertTrue(
            BarTint.update(
                BarTint.BLACK,
                owner,
                0L,
                BarTint.observationOf(arrayOf<Any?>(arrayListOf<Any>(1), 0.5f, BarTint.BLACK), "onDarkChanged")
            )
        )
        assertFalse(
            BarTint.update(
                BarTint.WHITE,
                owner,
                1000L,
                BarTint.observationOf(arrayOf<Any?>(arrayListOf<Any>(1), 0.9f, BarTint.WHITE), "setIconColor")
            )
        )

        val fact = BarTint.diagnosticSnapshot().single()
        assertEquals("the last commit is still the black onDarkChanged reading", "onDarkChanged", fact.source)
        assertEquals(BarTint.BLACK, fact.rawColor)
        assertEquals(1, fact.commits)
    }

    @Test
    fun `the diagnostic snapshot is a copy that cannot mutate the capture`() {
        BarTint.reset()
        val owner = Any()
        BarTint.update(
            BarTint.BLACK,
            owner,
            0L,
            BarTint.observationOf(arrayOf<Any?>(arrayListOf<Any>(1), 0.5f, BarTint.BLACK), "onDarkChanged")
        )
        val first = BarTint.diagnosticSnapshot()
        assertEquals(1, first.size)

        @Suppress("UNCHECKED_CAST")
        (first as MutableList<Any?>).clear()
        assertEquals("clearing the returned list must not clear the capture", 1, BarTint.diagnosticSnapshot().size)
    }
}
