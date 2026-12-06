package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R4 probe contract: the exact `DuoRiveOff` strings, token flattening, and the switch gate (silent
 * while the probe is off, exactly one `DuoProbe DuoRiveOff …` line while on). No native renderer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoRiveProbeTest {

    private lateinit var context: Context

    private class FakeInstaller : DuoProbe.ProbeHookInstaller {
        override fun install(loader: ClassLoader): Int = 1
        override fun uninstall() = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DuoProbe.resetForTest()
        L.clearRecentForTest()
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 0)
    }

    @After
    fun tearDown() {
        DuoProbe.resetForTest()
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 0)
        L.clearRecentForTest()
    }

    private fun setProbe(value: Int) {
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, value)
        DuoProbe.apply(context)
    }

    private fun riveOffLines(): Int =
        L.recentText().lineSequence().count { it.contains("DuoProbe DuoRiveOff") }

    @Test
    fun `the init format is exact and ok forces reason none`() {
        assertEquals(
            "DuoRiveOff init ms=12 ok=true reason=none",
            DuoRiveProbe.init(12, ok = true, reason = "ignored")
        )
        assertEquals(
            "DuoRiveOff init ms=0 ok=false reason=none",
            DuoRiveProbe.init(0, ok = false, reason = "")
        )
        assertEquals(
            "DuoRiveOff init ms=7 ok=false reason=No_frame_in_time!",
            DuoRiveProbe.init(7, ok = false, reason = "No frame  in  time!")
        )
    }

    @Test
    fun `the frame and idle formats are exact`() {
        assertEquals(
            "DuoRiveOff frame ms=3 n=12 settle=false",
            DuoRiveProbe.frame(3, 12, settle = false)
        )
        assertEquals(
            "DuoRiveOff frame ms=0 n=0 settle=true",
            DuoRiveProbe.frame(0, 0, settle = true)
        )
        assertEquals("DuoRiveOff idle frames=0", DuoRiveProbe.idle(0))
        assertEquals("DuoRiveOff idle frames=37", DuoRiveProbe.idle(37))
    }

    @Test
    fun `tokens are whitespace collapsed, trimmed and bounded`() {
        assertEquals("abc_def", DuoRiveProbe.token("  abc \n def "))
        assertEquals("none", DuoRiveProbe.token("   "))
        assertEquals("39 chars", 39, DuoRiveProbe.token("x".repeat(80)).length)
        assertEquals(
            "IllegalStateException_boom",
            DuoRiveProbe.token(IllegalStateException("boom"))
        )
    }

    @Test
    fun `emit is silent while the probe is off`() {
        DuoProbe.setInstallerForTest { FakeInstaller() }
        setProbe(0)
        L.clearRecentForTest()
        DuoRiveProbe.emit(DuoRiveProbe.idle(0))
        assertEquals(0, riveOffLines())
        assertFalse("no probe line at all while off", L.recentText().contains("DuoProbe"))
    }

    @Test
    fun `emit writes exactly one prefixed line while the probe is on`() {
        DuoProbe.setInstallerForTest { FakeInstaller() }
        setProbe(1)
        L.clearRecentForTest()
        DuoRiveProbe.emit(DuoRiveProbe.frame(4, 9, settle = false))
        assertEquals(1, riveOffLines())
        assertTrue(
            L.recentText().contains("DuoProbe DuoRiveOff frame ms=4 n=9 settle=false")
        )
    }

    @Test
    fun `an init failure line obeys the probe switch`() {
        DuoProbe.setInstallerForTest { FakeInstaller() }
        setProbe(0)
        L.clearRecentForTest()
        DuoRiveProbe.emit(DuoRiveProbe.init(5, ok = false, reason = "boom_timeout"))
        assertEquals("no init failure line while off", 0, riveOffLines())
        assertFalse(L.recentText().contains("DuoProbe"))

        setProbe(1)
        L.clearRecentForTest()
        DuoRiveProbe.emit(DuoRiveProbe.init(5, ok = false, reason = "boom_timeout"))
        assertEquals(1, riveOffLines())
        assertTrue(
            L.recentText().contains("DuoProbe DuoRiveOff init ms=5 ok=false reason=boom_timeout")
        )
    }
}
