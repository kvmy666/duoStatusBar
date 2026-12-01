package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R27 addendum regression: the live `showAirplane` toggle must not leave the home bar with zero
 * airplanes. The real sequence from the dump is modelled here: airplane mode on, a ready Rive element
 * drawing the middle airplane, then the user switches the airplane off, then on again.
 *
 * The host is driven through its real [DuoIconHost.render] and [DuoIconHost.refreshSettings] paths so a
 * later edit that only detects a `hideOtherIcons` change, or that re-hides with the previous owned set,
 * fails this test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostAirplaneToggleTest {

    class FakeAirplaneView(context: Context) : View(context) {
        fun getSlot(): String = "airplane"
    }

    private class FakeRiveElement(override val ui: View) : DuoElement {
        override var part: DuoPart = DuoPart.ALL
        override val rendererName: String = "Rive"
        override val isReady: Boolean = true
        override val drawsMiddleAirplane: Boolean = true
        override fun start(): Boolean = true
        override fun onReady(action: () -> Unit) = action()
        override fun onFailed(action: () -> Unit) {}
        override fun render(v: DuoVisual) {}
        override fun reveal(ms: Int) {}
        override fun teardown() {}
    }

    private fun set(host: DuoIconHost, name: String, value: Any?) {
        val field = DuoIconHost::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(host, value)
    }

    /** Airplane mode on with Wi-Fi off, so the only middle occupant is controlled by showAirplane. */
    private fun airplaneVisual(showAirplane: Boolean): DuoVisual = DuoMapping.visual(
        level = 50,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 0,
        cellLevel = 0,
        airplane = true,
        wifiOn = false,
        showAirplane = showAirplane
    )

    private fun snapshotFor(settings: ModuleSettings): SettingsSnapshot =
        DuoGuard.resolveSnapshot(
            previous = null,
            read = settings,
            unreachable = false,
            fromBridge = false,
            iosAvailable = false
        )

    @Test
    fun `showAirplane off restores the stock airplane and on hides it again`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val airplane = FakeAirplaneView(activity)
        root.addView(airplane, FrameLayout.LayoutParams(47, 58))
        val elementView = View(activity)
        root.addView(elementView, FrameLayout.LayoutParams(49, 58))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(58, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 200, 58)

        val base = ModuleSettings.DEFAULT.copy(
            enabled = true,
            useRive = true,
            liveApply = false,
            systemClockFont = false,
            showAirplane = true
        )
        val host = DuoIconHost(activity)
        set(host, "root", root)
        set(host, "host", root)
        set(host, "flowHost", root)
        set(host, "hideStrip", root)
        set(host, "settings", base)
        set(host, "element", FakeRiveElement(elementView))

        // Airplane on + Rive draws it: the stock airplane is owned and hidden.
        host.render(airplaneVisual(showAirplane = true))
        assertEquals(
            "a ready Rive drawing the middle airplane must hide the stock one",
            View.GONE,
            airplane.visibility
        )

        // The user switches the airplane off through the app: the stock icon must come back now,
        // before (and without) a render.
        val off = base.copy(showAirplane = false, revision = base.revision + 1)
        host.refreshSettings(snapshot = snapshotFor(off))
        assertEquals(
            "showAirplane=false must restore the stock airplane immediately",
            View.VISIBLE,
            airplane.visibility
        )

        // The next render sees a non-airplane middle mode and must not re-hide with a stale set.
        host.render(airplaneVisual(showAirplane = false))
        assertEquals(
            "a later render must leave the stock airplane visible",
            View.VISIBLE,
            airplane.visibility
        )

        // Switching it back on hides it again while Rive still draws it.
        val onAgain = off.copy(showAirplane = true, revision = off.revision + 1)
        host.refreshSettings(snapshot = snapshotFor(onAgain))
        host.render(airplaneVisual(showAirplane = true))
        assertEquals(
            "showAirplane=true must hide the stock airplane again",
            View.GONE,
            airplane.visibility
        )
    }
}
