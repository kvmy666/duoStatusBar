package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * L2-2: each status-bar surface (main strip, shade header, keyguard container) carries its own colour.
 *
 * The One UI 9 dump 20261130-122727 has three independent `StatusBarIconView` bars - main `system_icons`
 * (`diagnostics-dump.txt:123-130`), shade `shade_header_system_icons` (`:364-388`) and keyguard
 * `system_icons_container` (`:478-502`) - and two Duo elements (`:164-165,543-544`). The old single
 * process-wide colour let the last callback win for all of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BarTintSurfaceTest {

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `each surface keeps its own colour and the global state is untouched`() {
        BarTint.reset()
        assertTrue(BarTint.update(BarTint.BLACK, "main", 0L))
        assertTrue(BarTint.update(BarTint.WHITE, "keyguard", 0L))

        assertEquals(BarTint.BLACK, BarTint.fgColor(context(), "main"))
        assertEquals(BarTint.WHITE, BarTint.fgColor(context(), "keyguard"))

        // The global capture is still empty, so it falls back to the system day/night setting
        // (Robolectric's default is day) instead of taking either surface's colour.
        assertEquals(BarTint.BLACK, BarTint.fgColor(context()))
        assertEquals(BarTint.BLACK, BarTint.fgColor(context(), "unknown-surface"))
    }

    @Test
    fun `a surface change does not overwrite the global capture`() {
        BarTint.reset()
        assertTrue(BarTint.update(BarTint.WHITE)) // owner == null: the old global path
        assertEquals(BarTint.WHITE, BarTint.fgColor(context()))

        assertTrue(BarTint.update(BarTint.BLACK, "shade", 0L))
        assertEquals(BarTint.BLACK, BarTint.fgColor(context(), "shade"))
        assertEquals(BarTint.WHITE, BarTint.fgColor(context()))
    }

    @Test
    fun `a surface real change settles after the quiet window`() {
        BarTint.reset()
        assertTrue(BarTint.update(BarTint.BLACK, "main", 0L))
        // One white callback is not committed immediately (the 16 ms pair may follow).
        assertFalse(BarTint.update(BarTint.WHITE, "main", 1000L))
        assertEquals(BarTint.BLACK, BarTint.fgColor(context(), "main"))

        BarTint.settleForTest(1000L + TintStabilizer.QUIET_MS)
        assertEquals(BarTint.WHITE, BarTint.fgColor(context(), "main"))
    }

    @Test
    fun `a 16 ms pair for one surface is one commit and one listener call`() {
        BarTint.reset()
        var fired = 0
        BarTint.setSettledListener { fired++ }
        try {
            assertTrue(BarTint.update(BarTint.BLACK, "main", 0L))
            // Report 20261130-122727: the same transition reaches both hooks about 16 ms apart. The
            // per-surface stabiliser must treat the pair as one transition, not two repaints.
            assertFalse(BarTint.update(BarTint.WHITE, "main", 1000L))
            assertFalse(BarTint.update(BarTint.WHITE, "main", 1016L))
            assertEquals("the pair must not commit before the quiet window", 0, fired)

            BarTint.settleForTest(1016L + TintStabilizer.QUIET_MS)
            assertEquals("the 16 ms pair is one commit", 1, fired)
            assertEquals(BarTint.WHITE, BarTint.fgColor(context(), "main"))

            // The pair already settled; another quiet pass must stay silent.
            BarTint.settleForTest(1016L + TintStabilizer.QUIET_MS * 2)
            assertEquals(1, fired)
        } finally {
            BarTint.setSettledListener(null)
        }
    }

    @Test
    fun `a settled surface change notifies the listener exactly once`() {        BarTint.reset()
        var fired = 0
        BarTint.setSettledListener { fired++ }
        try {
            // The first reading commits directly through update(), not through a settle pass.
            assertTrue(BarTint.update(BarTint.BLACK, "main", 0L))
            assertEquals(0, fired)

            // One new colour schedules a settle and does not commit yet.
            assertFalse(BarTint.update(BarTint.WHITE, "main", 1000L))
            assertEquals(0, fired)

            BarTint.settleForTest(1000L + TintStabilizer.QUIET_MS)
            assertEquals("a settle commit must trigger one redraw", 1, fired)
            assertEquals(BarTint.WHITE, BarTint.fgColor(context(), "main"))

            // The surface has not moved again, so a second settle must stay silent.
            BarTint.settleForTest(1000L + TintStabilizer.QUIET_MS * 2)
            assertEquals(1, fired)
        } finally {
            BarTint.setSettledListener(null)
        }
    }

    @Test
    fun `the surface map is weak and reset empties it`() {
        BarTint.reset()
        assertTrue(
            "the surface capture must use weak keys so it cannot leak a detached bar tree",
            BarTint.isWeakForTest()
        )
        BarTint.update(BarTint.BLACK, "main", 0L)
        BarTint.update(BarTint.WHITE, "keyguard", 0L)
        assertEquals(2, BarTint.surfaceCountForTest())

        BarTint.reset()
        assertEquals(0, BarTint.surfaceCountForTest())
    }

    @Test
    fun `a non-monochrome callback is reduced to the nearer extreme`() {
        BarTint.reset()
        // The contract is monochrome (class KDoc, evidence 20261130-122727). A themed ARGB callback is
        // not claimed as "mirrored": the element uses black/white, and semantic states stay separate.
        assertEquals(BarTint.BLACK, BarTint.monochrome(0xFF3366CC.toInt()))
        assertEquals(BarTint.WHITE, BarTint.monochrome(0xFFFFEE00.toInt()))

        assertTrue(BarTint.update(0xFF3366CC.toInt(), "main", 0L))
        assertEquals(BarTint.BLACK, BarTint.fgColor(context(), "main"))
    }

    @Test
    fun `reset clears every surface and the global colour`() {
        BarTint.reset()
        BarTint.update(BarTint.WHITE)
        BarTint.update(BarTint.BLACK, "keyguard", 0L)
        BarTint.reset()

        // Global and surface captures are gone: both fall back to day/night.
        assertEquals(BarTint.BLACK, BarTint.fgColor(context()))
        assertEquals(BarTint.BLACK, BarTint.fgColor(context(), "keyguard"))
    }
}
