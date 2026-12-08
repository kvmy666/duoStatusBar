package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.provider.Settings
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R36 P0 probe: default-off switch, rate limits, every required line, and the veil that nothing is
 * emitted while the switch is off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoProbeTest {

    private lateinit var context: Context

    private class FakeInstaller : DuoProbe.ProbeHookInstaller {
        var installs = 0
        var uninstalls = 0

        override fun install(loader: ClassLoader): Int {
            installs++
            return 1
        }

        override fun uninstall() {
            uninstalls++
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DuoProbe.resetForTest()
        ModeKeyController.resetForTest()
        L.clearRecentForTest()
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 0)
    }

    @After
    fun tearDown() {
        DuoProbe.resetForTest()
        ModeKeyController.resetForTest()
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 0)
    }

    private fun setProbe(value: Int) {
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, value)
        DuoProbe.apply(context)
    }

    private fun removeProbe() {
        context.contentResolver.delete(Settings.Global.getUriFor(DuoProbe.KEY), null, null)
        DuoProbe.apply(context)
    }

    /**
     * Counts probe occurrences in the ring, not rendered lines: `L`'s dedupe folds identical messages
     * into one entry with a ` ×N first=… last=…` suffix, so a line's recurrence counter is how many
     * times the probe really emitted it. A line without the suffix (or any other line) counts once.
     */
    private fun probeLines(): Int {
        val recurrence = Regex(""" ×(\d+) first=""")
        return L.recentText().lineSequence()
            .filter { it.contains("DuoProbe ") }
            .sumOf { line ->
                recurrence.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            }
    }

    private fun text(): String = L.recentText()

    // ---------------------------------------------------------------------------------------------
    // 1. switch
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `switch reads absent 0 and 2 as off and 1 and 3 as on`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }

        removeProbe()
        assertFalse("absent must be off", DuoProbe.enabled)
        assertEquals(0, fake.installs)

        setProbe(0)
        assertFalse("0 must be off", DuoProbe.enabled)
        assertEquals(0, fake.installs)

        setProbe(2)
        assertFalse("2 must be off", DuoProbe.enabled)
        assertEquals(0, fake.installs)

        setProbe(1)
        assertTrue("1 must be on", DuoProbe.enabled)
        assertFalse("1 keeps the hand-off", DuoProbe.handoffOff)
        assertEquals("one install on the off->on transition", 1, fake.installs)

        setProbe(3)
        assertTrue("3 must stay on", DuoProbe.enabled)
        assertTrue("3 disables the hand-off", DuoProbe.handoffOff)
        assertEquals("an on->on value change must not reinstall", 1, fake.installs)
    }

    // ---------------------------------------------------------------------------------------------
    // 2 + 6. nothing at all while off
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `probe off installs nothing and emits no probe line from any entry point`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(0)
        L.clearRecentForTest()

        val view = View(context)
        view.layout(0, 0, 40, 20)
        val container = FrameLayout(context)

        DuoProbe.registerBattery("home", view)
        DuoProbe.registerRow("home", container, view)
        DuoProbe.snapshot(TextureView(context))
        DuoProbe.noteHandoffOff()
        DuoProbe.noteEntry("ios", "rowHideIsCurrent")
        DuoProbe.emitForTest("not emitted")
        DuoProbe.onBatteryPropertyForTest(view)
        DuoProbe.onBatteryBoundsForTest(view)
        DuoProbe.sampleFrameForTest()
        DuoProbe.batteryHostForTest("home", view, 1, intArrayOf(107, 121))
        DuoProbe.timeHandler("off") { }
        DuoProbe.onPanel("panel", 1f)
        DuoProbe.onPanel(null, 0f)

        assertEquals("no probe hook while off", 0, fake.installs)
        assertFalse("no probe line while off", text().contains("DuoProbe"))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. install / uninstall once
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `off uninstalls exactly once`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }

        setProbe(1)
        assertEquals(1, fake.installs)

        setProbe(0)
        assertEquals("the on->off transition unhooks once", 1, fake.uninstalls)

        setProbe(0)
        assertEquals("a repeated off apply must not unhook again", 1, fake.uninstalls)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. rate limits
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `pull budget is 300 lines and resets on the next pull`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)
        L.clearRecentForTest()

        DuoProbe.beginPullForTest()
        repeat(350) { DuoProbe.emitForTest("line") }
        assertEquals("per-pull cap", 300, probeLines())

        DuoProbe.endPullForTest()
        DuoProbe.beginPullForTest()
        repeat(350) { DuoProbe.emitForTest("line") }
        assertEquals("the second pull gets a fresh budget", 600, probeLines())
    }

    @Test
    fun `process budget stops at 2000 lines`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)
        L.clearRecentForTest()

        repeat(10) {
            DuoProbe.beginPullForTest()
            repeat(300) { DuoProbe.emitForTest("line") }
            DuoProbe.endPullForTest()
        }

        assertEquals("process-wide cap", 2000, DuoProbe.emittedForTest())
    }

    @Test
    fun `an off-on apply inside one process keeps the process budget`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)
        repeat(5) { DuoProbe.emitForTest("line") }
        assertEquals(5, DuoProbe.emittedForTest())

        setProbe(0)
        setProbe(1)

        assertEquals(
            "the process budget must not reset on an off->on apply",
            5,
            DuoProbe.emittedForTest()
        )
    }

    @Test
    fun `the isolation line takes the reserved last slot of the pull`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        ModeKeyController.attachLegacyDuo { }
        setProbe(1)
        L.clearRecentForTest()

        DuoProbe.beginPullForTest()
        repeat(299) { DuoProbe.emitForTest("line") }
        DuoProbe.noteEntry("ios", "rowHideIsCurrent")
        DuoProbe.endPullForTest()

        assertEquals("299 normal lines plus the reserved isolation line", 300, probeLines())
        assertTrue(text().contains("DuoProbe isolation mode=duo foreignCalls=1"))
    }

    // ---------------------------------------------------------------------------------------------
    // 5. each required line
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `battery change line carries the required tokens`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)

        val view = View(context)
        view.layout(0, 0, 40, 20)
        DuoProbe.registerBattery("home", view)
        L.clearRecentForTest()

        view.visibility = View.INVISIBLE
        DuoProbe.onBatteryPropertyForTest(view)

        val text = text()
        assertTrue(text.contains("DuoProbe battery row=home"))
        assertTrue(text.contains("vis=I"))
        assertTrue(text.contains("by="))
    }

    @Test
    fun `battery layout line is tagged by layout`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)

        val view = View(context)
        view.layout(0, 0, 40, 20)
        DuoProbe.registerBattery("home", view)
        L.clearRecentForTest()

        view.layout(0, 0, 50, 20)
        DuoProbe.onBatteryBoundsForTest(view)

        assertTrue(text().contains("by=layout"))
    }

    @Test
    fun `battery draw line is emitted during a pull`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)

        val view = View(context)
        view.layout(0, 0, 40, 20)
        view.visibility = View.VISIBLE
        view.alpha = 1f
        DuoProbe.registerBattery("home", view)
        DuoProbe.beginPullForTest()
        L.clearRecentForTest()

        DuoProbe.sampleFrameForTest()

        val text = text()
        assertTrue(text.contains("DuoProbe battery-draw row=home"))
        assertTrue(text.contains("draw=1"))
    }

    @Test
    fun `row geometry line is emitted during a pull`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val container = FrameLayout(activity)
        val element = View(activity)
        container.addView(element)
        activity.setContentView(container)
        container.layout(0, 0, 100, 20)
        element.layout(0, 0, 10, 10)

        DuoProbe.registerRow("home", container, element)
        DuoProbe.beginPullForTest()
        L.clearRecentForTest()

        DuoProbe.sampleFrameForTest()

        assertTrue(text().contains("DuoProbe row role=home w="))
        controller.destroy()
    }

    @Test
    fun `snapshot line is emitted from a TextureView`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)

        val view = TextureView(context)
        view.layout(0, 0, 32, 32)
        L.clearRecentForTest()

        DuoProbe.snapshot(view)

        val text = text()
        assertTrue(text.contains("DuoProbe snapshot ms="))
        assertTrue(text.contains("w×h=32×32"))
    }

    @Test
    fun `slow handler line reports views and reflection with an injected clock`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)

        var calls = 0
        DuoProbe.setNanoClockForTest { if (calls++ == 0) 0L else 9_000_000L }
        L.clearRecentForTest()

        DuoProbe.timeHandler("t") {
            DuoProbe.addWalked(3)
            DuoProbe.addReflection(2)
        }

        val text = text()
        assertTrue(text.contains("DuoProbe slow handler=t ms="))
        assertTrue(text.contains("views=3 reflection=2"))
    }

    @Test
    fun `host draw line reports the gate count and size once per row per window`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(1)
        // F6: apply now logs the required `DuoProbe enabled=true` transition; isolate the battery line.
        L.clearRecentForTest()
        val host = View(context)

        DuoProbe.batteryHostForTest("home", host, 1, intArrayOf(107, 121))
        val first = text()
        assertTrue(first.contains("DuoProbe battery row=home draw=1"))
        assertTrue(first.contains("lastPx=107x121 host=0x"))

        DuoProbe.batteryHostForTest("home", host, 2, intArrayOf(107, 121))
        assertEquals("a later frame is not another line", 1, probeLines())

        DuoProbe.batteryHostForTest("keyguard", host, 1, intArrayOf(107, 121))
        assertTrue("a second row reports too", text().contains("DuoProbe battery row=keyguard draw=1"))
    }

    @Test
    fun `host draw line needs a real draw and is probe off free`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        val host = View(context)

        setProbe(0)
        DuoProbe.batteryHostForTest("home", host, 1, intArrayOf(107, 121))
        assertEquals("probe off emits nothing", 0, probeLines())

        setProbe(1)
        L.clearRecentForTest()
        DuoProbe.batteryHostForTest("home", host, 0, null)
        assertEquals("no registered draw, no line", 0, probeLines())
    }

    @Test
    fun `handoff line is emitted for value 3`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        setProbe(3)
        L.clearRecentForTest()

        DuoProbe.noteHandoffOff()

        assertTrue(text().contains("DuoProbe handoff=off"))
    }

    @Test
    fun `isolation line counts a foreign mode entry`() {
        val fake = FakeInstaller()
        DuoProbe.setInstallerForTest { fake }
        ModeKeyController.attachLegacyDuo { }
        setProbe(1)
        L.clearRecentForTest()

        DuoProbe.beginPullForTest()
        DuoProbe.noteEntry("ios", "rowHideIsCurrent")
        DuoProbe.endPullForTest()

        val text = text()
        assertTrue(text.contains("DuoProbe isolation mode=duo foreignCalls=1"))
        assertTrue(text.contains("rowHideIsCurrent:1"))
    }
}
