// evidence: u1130 20261130-010945 diagnostics-dump.txt: keyguard battery -> BatteryMeterView id=battery 0x0 vis=8 + visible ComposeView 64x36; shade battery_meter_composable_view; emu17-r22/after2/B/01-home/last_dump.txt: system_icons -> StatusIconContainer + ComposeView id=battery_meter_composable_view 80x34, battery -> no such id
package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.rom.RomDetection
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
 * L1 merge note: iOS mode had no equivalent of the Duo-side structural battery hide.
 *
 * Report 20261130-010945 measured `owner=ios stage=0` with a GONE/0x0 `BatteryMeterView id=battery`
 * beside a visible `ComposeView 64x36` in the keyguard bar, and `battery_meter_composable_view` in the
 * shade; the A17 emulator has the same Compose sibling in `system_icons` (80x34). This owner hides only
 * the structural Compose host, because the ImageView leaf belongs to [IosBatteryV2].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosStructuralBatteryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val rom = RomDetection.forThisRom("unknown", "unknown", "unknown", "unknown")

    private val activity: Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    @Before
    fun setUp() {
        IosV2Log.resetForTest()
    }

    @After
    fun tearDown() {
        IosStructuralBattery.restore()
        IosV2Log.resetForTest()
    }

    private fun attachedRoot(): FrameLayout {
        val root = FrameLayout(activity)
        activity.setContentView(root)
        root.layout(0, 0, 1080, 200)
        return root
    }

    /** A status-icons container named like the ones every ROM keeps. */
    private class FakeStatusIconContainer(context: Context) : View(context)

    /** A GONE/0x0 battery leftover, as the measured keyguard bar holds. */
    private class FakeBatteryMeterView(context: Context) : View(context)

    /** An ImageView battery host: [IosBatteryV2]'s leaf, never ours to hide. */
    private class FakeBatteryView(context: Context) : ImageView(context)

    /** A generic Compose host, as the measured battery sibling is (class name ends with `ComposeView`). */
    private class ComposeView(context: Context) : FrameLayout(context)

    /** The keyguard bar: its simpleName is what [ContainerFinder.findBar] measures the strip by. */
    private class FakeKeyguardStatusBar(context: Context) : FrameLayout(context)

    /** The shade header bar, the second bar of the same shade window. */
    private class FakeShadeHeader(context: Context) : FrameLayout(context)

    @Test
    fun `v3 active never applies the structural hide`() {
        // R29: the v3 engine owns the block and its own hiding; a V2 INVISIBLE host makes the
        // visible-only finder refuse the shade battery. The decision is pure, so no hider is faked.
        assertFalse(iosStructuralHideApplies(iosV3Active = true))
        assertTrue(iosStructuralHideApplies(iosV3Active = false))
    }

    @Test
    fun `a GONE battery stub and a visible Compose host hide the host and restore it`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val stub = FakeBatteryMeterView(activity).apply { visibility = View.GONE }
        val icons = FakeStatusIconContainer(activity)
        val compose = ComposeView(activity)
        strip.addView(stub)
        strip.addView(icons)
        strip.addView(compose)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        stub.layout(0, 0, 0, 0)
        icons.layout(0, 0, 60, 34)
        compose.layout(60, 0, 140, 34)

        IosStructuralBattery.apply(strip, context, rom)

        assertEquals(View.INVISIBLE, compose.visibility)
        assertEquals("the GONE leftover is untouched", View.GONE, stub.visibility)
        assertEquals("the icons container is untouched", View.VISIBLE, icons.visibility)

        IosStructuralBattery.restore()
        assertEquals(View.VISIBLE, compose.visibility)
    }

    @Test
    fun `an ImageView battery host is left untouched`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val battery = FakeBatteryView(activity)
        strip.addView(icons)
        strip.addView(battery)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        battery.layout(60, 0, 100, 34)

        IosStructuralBattery.apply(strip, context, rom)

        assertEquals(View.VISIBLE, battery.visibility)
    }

    @Test
    fun `a Compose host that contains an ImageView is left untouched`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val compose = ComposeView(activity)
        compose.addView(ImageView(activity))
        strip.addView(icons)
        strip.addView(compose)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        compose.layout(60, 0, 140, 34)

        IosStructuralBattery.apply(strip, context, rom)

        assertEquals(View.VISIBLE, compose.visibility)
    }

    @Test
    fun `no battery leaves the strip untouched`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val other = View(activity)
        strip.addView(icons)
        strip.addView(other)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        other.layout(60, 0, 100, 34)

        IosStructuralBattery.apply(strip, context, rom)

        assertEquals(View.VISIBLE, other.visibility)
    }

    @Test
    fun `two Compose candidates are left untouched`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val battery = ComposeView(activity)
        val chip = ComposeView(activity)
        strip.addView(icons)
        strip.addView(battery)
        strip.addView(chip)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        battery.layout(60, 0, 140, 34)
        chip.layout(140, 0, 200, 34)

        IosStructuralBattery.apply(strip, context, rom)

        assertEquals(View.VISIBLE, battery.visibility)
        assertEquals(View.VISIBLE, chip.visibility)
    }

    @Test
    fun `a second layout pass does not hide the host twice`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val compose = ComposeView(activity)
        strip.addView(icons)
        strip.addView(compose)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        compose.layout(60, 0, 140, 34)

        IosStructuralBattery.apply(strip, context, rom)
        IosStructuralBattery.apply(strip, context, rom)

        assertEquals(View.INVISIBLE, compose.visibility)
    }

    @Test
    fun `two bars of one window each hide their own Compose host`() {
        // Report 010945 measured the keyguard Compose battery and the shade `battery_meter_composable_view`
        // as two bars of the same shade window. The old root-wide "still hidden" short-circuit skipped the
        // shade header once the keyguard host was hidden, leaving the second stock battery on screen.
        val window = attachedRoot()
        val header = FakeShadeHeader(activity)
        val keyguard = FakeKeyguardStatusBar(activity)
        val keyguardStrip = LinearLayout(activity)
        val headerStrip = LinearLayout(activity)
        val keyguardIcons = FakeStatusIconContainer(activity)
        val headerIcons = FakeStatusIconContainer(activity)
        val keyguardCompose = ComposeView(activity)
        val headerCompose = ComposeView(activity)

        keyguardStrip.addView(keyguardIcons)
        keyguardStrip.addView(keyguardCompose)
        keyguard.addView(keyguardStrip)
        headerStrip.addView(headerIcons)
        headerStrip.addView(headerCompose)
        header.addView(keyguard)
        header.addView(headerStrip)
        window.addView(header)

        window.layout(0, 0, 1080, 200)
        header.layout(0, 0, 1080, 200)
        keyguard.layout(0, 0, 400, 40)
        keyguardStrip.layout(0, 0, 400, 40)
        headerStrip.layout(500, 0, 900, 40)
        keyguardIcons.layout(0, 0, 60, 34)
        keyguardCompose.layout(60, 0, 140, 34)
        headerIcons.layout(500, 0, 560, 34)
        headerCompose.layout(560, 0, 640, 34)

        IosStructuralBattery.apply(keyguard, context, rom)
        assertEquals("the keyguard Compose host is hidden", View.INVISIBLE, keyguardCompose.visibility)

        IosStructuralBattery.apply(header, context, rom)
        assertEquals(
            "the shade header host is not skipped after the keyguard host",
            View.INVISIBLE,
            headerCompose.visibility
        )

        IosStructuralBattery.restore()
        assertEquals(View.VISIBLE, keyguardCompose.visibility)
        assertEquals(View.VISIBLE, headerCompose.visibility)
    }
}
