package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.DuoMapping
import io.github.kvmy666.duostatusbar.hook.TintObservation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §3.7: the read-only, per-surface tint snapshot over [BarTint]'s recorded owner facts. Two bars each
 * keep their own committed colour; a surface without a committed owner below it reports `none` and
 * never borrows a sibling bar's colour (R26-REV D7). The source/intensity/areas/commits are the values
 * the producer observed, never inferred.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosTintSnapshotTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        BarTint.reset()
        BarTint.setClockForTest { 1000L }
    }

    @After
    fun tearDown() {
        BarTint.reset()
    }

    private class Bar(context: Context) {
        val root = FrameLayout(context)
        val owner = View(context)

        init {
            root.addView(owner)
        }
    }

    /** A callback in the AOSP shape: `(areas, darkIntensity, tint)`. */
    private fun observation(color: Int, source: String, intensity: Float = 0.5f): TintObservation =
        BarTint.observationOf(
            arrayOf<Any?>(arrayListOf<Any>(1, 2), intensity, color),
            source
        )

    @Test
    fun `two bars keep distinct colours and do not borrow`() {
        val home = Bar(context)
        val keyguard = Bar(context)
        assertTrue(
            BarTint.update(
                DuoMapping.BLACK, home.owner, 1000L,
                observation(DuoMapping.BLACK, "onDarkChanged")
            )
        )
        assertTrue(
            BarTint.update(
                DuoMapping.WHITE, keyguard.owner, 1000L,
                observation(DuoMapping.WHITE, "onDarkChanged", 0.9f)
            )
        )

        val facts = IosTintSnapshot.lines(
            listOf(IosSurface("home", home.root), IosSurface("keyguard", keyguard.root))
        )

        assertEquals(2, facts.size)
        assertEquals("home", facts[0].surface)
        assertEquals("the observed callback must be reported", "onDarkChanged", facts[0].source)
        assertEquals("BLACK", facts[0].color)
        assertEquals("0.5", facts[0].intensity)
        assertEquals("2", facts[0].areas)
        assertEquals(1, facts[0].commits)
        assertEquals("keyguard", facts[1].surface)
        assertEquals("WHITE", facts[1].color)
        assertEquals("0.9", facts[1].intensity)
        assertEquals(1, facts[1].commits)
        assertTrue("the owner must carry its class and identity", facts[0].owner.contains("#"))
        assertTrue("the owner must carry its class and identity", facts[1].owner.contains("#"))
    }

    @Test
    fun `a surface with no committed owner below it is none`() {
        val home = Bar(context)
        BarTint.update(
            DuoMapping.BLACK, home.owner, 1000L,
            observation(DuoMapping.BLACK, "onDarkChanged")
        )
        val empty = FrameLayout(context)

        val facts = IosTintSnapshot.lines(
            listOf(IosSurface("home", home.root), IosSurface("keyguard", empty))
        )

        assertEquals("BLACK", facts[0].color)
        assertEquals("none", facts[1].source)
        assertEquals("none", facts[1].color)
        assertEquals("none", facts[1].owner)
        assertEquals(0, facts[1].commits)
    }

    @Test
    fun `the recorded source and true commit count are used`() {
        val home = Bar(context)
        assertTrue(
            BarTint.update(
                DuoMapping.BLACK, home.owner, 1000L,
                observation(DuoMapping.BLACK, "onDarkChanged")
            )
        )
        // Two readings of the same new colour at least the confirm gap apart commit it once.
        assertTrue(
            !BarTint.update(
                DuoMapping.WHITE, home.owner, 5000L,
                observation(DuoMapping.WHITE, "setIconColor", 0.75f)
            )
        )
        assertTrue(
            BarTint.update(
                DuoMapping.WHITE, home.owner, 6000L,
                observation(DuoMapping.WHITE, "setIconColor", 0.75f)
            )
        )

        val fact = IosTintSnapshot.lines(listOf(IosSurface("home", home.root))).single()

        assertEquals("setIconColor", fact.source)
        assertEquals("WHITE", fact.color)
        assertEquals("0.75", fact.intensity)
        assertEquals("the producer counts real commits, not owners", 2, fact.commits)
    }

    @Test
    fun `no callback is the documented none fact`() {
        val facts = IosTintSnapshot.lines(listOf(IosSurface("home", FrameLayout(context))))

        assertEquals(1, facts.size)
        assertEquals("none", facts[0].source)
        assertEquals("none", facts[0].color)
        assertEquals("-", facts[0].intensity)
        assertEquals("-", facts[0].areas)
        assertEquals("none", facts[0].owner)
        assertEquals(0, facts[0].commits)
    }

    @Test
    fun `a null root is none`() {
        val facts = IosTintSnapshot.lines(listOf(IosSurface("keyguard", null)))
        assertEquals("none", facts[0].source)
        assertEquals(0, facts[0].commits)
    }
}
