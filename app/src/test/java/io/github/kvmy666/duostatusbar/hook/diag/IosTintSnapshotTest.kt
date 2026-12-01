package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.DuoMapping
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §3.7: the read-only, per-surface tint snapshot over [BarTint]'s weak owner map. Two bars each keep
 * their own owner and colour; a surface without an owner below it reports `none` and never borrows a
 * sibling bar's colour (R26-REV D7).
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

    @Test
    fun `two bars keep distinct colours and do not borrow`() {
        val home = Bar(context)
        val keyguard = Bar(context)
        assertTrue(BarTint.update(DuoMapping.BLACK, home.owner, 1000L))
        assertTrue(BarTint.update(DuoMapping.WHITE, keyguard.owner, 1000L))

        val facts = IosTintSnapshot.lines(
            listOf(IosSurface("home", home.root), IosSurface("keyguard", keyguard.root))
        )

        assertEquals(2, facts.size)
        assertEquals("home", facts[0].surface)
        assertEquals("onDarkChanged", facts[0].source)
        assertEquals("BLACK", facts[0].color)
        assertEquals(1, facts[0].commits)
        assertEquals("keyguard", facts[1].surface)
        assertEquals("WHITE", facts[1].color)
        assertEquals(1, facts[1].commits)
        assertTrue("the owner must carry its class and identity", facts[0].owner.contains("#"))
        assertTrue("the owner must carry its class and identity", facts[1].owner.contains("#"))
    }

    @Test
    fun `a surface with no owner below it is none`() {
        val home = Bar(context)
        BarTint.update(DuoMapping.BLACK, home.owner, 1000L)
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
