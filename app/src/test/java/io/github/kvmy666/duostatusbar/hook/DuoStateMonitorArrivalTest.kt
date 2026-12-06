package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Looper
import android.view.Display
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * R37-LOCK bug 2: unlocking must not replay the FR-25 arrival.
 *
 * Owner video `.pm/evidence/unlock153/unlock153c.mp4` shows the percentage drop to 0 and count back up
 * after every unlock, while the level was already settled. The cause is [DuoStateMonitor]'s
 * `ACTION_USER_PRESENT` handler calling `onScreenOn()`, whose arrival path runs [restartFill]: the
 * reveal fill animates from 0 again. A true `ACTION_SCREEN_ON` must keep that arrival (FR-25).
 *
 * These tests drive the real registered receiver, not a source check: a battery broadcast settles the
 * ring at 43, then the lock broadcast must not render a level below it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoStateMonitorArrivalTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private lateinit var host: RecordingHost
    private lateinit var monitor: DuoStateMonitor

    @Before
    fun setUp() {
        // The arrival path only runs while the display is really on; Robolectric's default display
        // state is not guaranteed, so pin it.
        val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        shadowOf(displays.getDisplay(Display.DEFAULT_DISPLAY)).setState(Display.STATE_ON)

        host = RecordingHost(context)
        monitor = DuoStateMonitor(context, host)
        monitor.start(
            FeatureSet(
                BarOwner.DUO,
                DuoRenderer.CANVAS,
                setOf(DuoFeature.EVENT_UNLOCK, DuoFeature.ARRIVAL, DuoFeature.ANIMATIONS),
                SharedHook.entries.toSet()
            )
        )

        // Drive the battery to a known non-zero level and let the fill animation settle there.
        sendBattery(43)
        idle(3_000)
    }

    @Test
    fun `unlock does not replay the arrival from zero`() {
        assertEquals("precondition: the ring settled at the real level", 43, host.levels.last())
        val before = host.levels.size

        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        idle(500)

        val after = host.levels.drop(before)
        assertFalse(
            "unlock must not drop the ring to 0 (owner report: the battery counts up on every " +
                "unlock); rendered=$after",
            after.contains(0)
        )
        assertTrue(
            "the last level after unlock must stay at or above the settled level; rendered=$after",
            (after.lastOrNull() ?: -1) >= 43
        )
    }

    @Test
    fun `screen on still restarts the arrival from zero`() {
        val before = host.levels.size

        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle(200)

        val after = host.levels.drop(before)
        assertTrue(
            "a true screen-on must keep the FR-25 arrival (ring re-fills from 0); rendered=$after",
            after.contains(0)
        )
    }

    private fun sendBattery(level: Int) {
        context.sendBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, level)
                .putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
                .putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        )
    }

    private fun idle(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    private class FakeElement(context: Context) : DuoElement {
        override val ui: View = View(context)
        override var part: DuoPart = DuoPart.ALL
        override val rendererName: String = "fake"
        override val isReady: Boolean = true

        override fun start(): Boolean = true
        override fun onReady(action: () -> Unit) = action()
        override fun onFailed(action: () -> Unit) = Unit
        override fun render(v: DuoVisual) = Unit
        override fun reveal(ms: Int) = Unit
        override fun teardown() = Unit
    }

    private class RecordingHost(context: Context) : DuoStateHost {
        private val element = FakeElement(context)

        /** The percentage drawn on each render, in order. */
        val levels = mutableListOf<Int>()

        override val duo: DuoElement? = element

        override fun tintProbeFor(element: DuoElement): View? = null

        override fun render(v: DuoVisual, fgFor: ((DuoElement) -> Int)?) {
            v.percentText.trim().toIntOrNull()?.let { levels += it }
        }

        override fun eventEnabled(type: LiveEventType): Boolean = true
        override fun setElementsVisible(visible: Boolean) = Unit
        override fun refreshBurnIn() = Unit
        override fun shakeAll() = Unit
        override fun setDownloadTap(active: Boolean, onTap: () -> Unit) = Unit
        override fun revealAll(ms: Int) = Unit
        override fun resetThrash() = Unit
        override fun reapplyHiding() = Unit

        override val burnInEnabled: Boolean = false
        override val downloadProgressEnabled: Boolean = false
        override val arrivalEnabled: Boolean = true
        override val revealMs: Int = 1000
        override val departureEnabled: Boolean = false
        override val middleSlot: String = DuoPrefs.MIDDLE_SLOT_AUTO
        override val animationsEnabled: Boolean = true
        override val iconColor: String = "white"
        override val simChoice: String = "auto"
        override val showChargingBolt: Boolean = true
        override val showPercent: Boolean = true
        override val percentHeight: Int = 100
        override val showAirplane: Boolean = true
        override val showDnd: Boolean = true
        override val showWifiGlyph: Boolean = true
        override val showCellDots: Boolean = true
        override val wifiDots: Boolean = false
        override val dndMode: String = DuoPrefs.DND_OFF
        override val chargingEnabled: Boolean = false
    }
}
