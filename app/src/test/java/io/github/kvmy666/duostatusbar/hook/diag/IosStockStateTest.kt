package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §3.4: the raw content description is parsed before sanitising, the label comes from the mobile_type
 * leaf (recorded resource name, else its content-description generation), and an unreadable leaf is
 * `none/none`. The generator/label mapping is additionally covered by IosSanitizeTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosStockStateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    class FakeBatteryView(context: Context) : View(context) {
        fun getSlot(): String = "battery"
    }

    class FakeMobileCompositeView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    class Fake_mobile_type_View(context: Context) : ImageView(context)

    /** A leaf with a recorded drawable id, so the resource-entry-name path is exercised. */
    class Fake_mobile_type_WithIdView(context: Context) : ImageView(context) {
        @Suppress("unused")
        private val mDrawableId: Int = android.R.id.background
    }

    @Test
    fun `parseBars reads a battery percentage`() {
        assertEquals(Triple("80", "100", "-"), IosStockState.parseBars("Battery 80 percent"))
    }

    @Test
    fun `parseBars reads wifi bars`() {
        assertEquals(Triple("-", "3", "3"), IosStockState.parseBars("Wi-Fi, 3 of 3 bars"))
    }

    @Test
    fun `parseBars reads a mobile generation next to bars`() {
        assertEquals(
            Triple("-", "4", "4"),
            IosStockState.parseBars("Mobile network, 5G, 4 of 4 bars, SIM 1")
        )
    }

    @Test
    fun `parseBars is dashed when nothing is readable`() {
        assertEquals(Triple("-", "-", "-"), IosStockState.parseBars(null))
        assertEquals(Triple("-", "-", "-"), IosStockState.parseBars(""))
        assertEquals(Triple("-", "-", "-"), IosStockState.parseBars("No service"))
    }

    @Test
    fun `readLabel uses a recorded resource entry name`() {
        val composite = FrameLayout(context)
        composite.addView(Fake_mobile_type_WithIdView(context))
        val pair = IosStockState.readLabel(composite)
        assertEquals("background", pair.second)
        assertEquals("other", pair.first)
    }

    @Test
    fun `readLabel falls back to the content-description generation`() {
        val composite = FrameLayout(context)
        val leaf = Fake_mobile_type_View(context)
        leaf.contentDescription = "Mobile network, 5G"
        composite.addView(leaf)
        assertEquals("5g" to "5g", IosStockState.readLabel(composite))
    }

    @Test
    fun `readLabel is none without a readable leaf`() {
        assertEquals("none" to "none", IosStockState.readLabel(FrameLayout(context)))
    }

    @Test
    fun `facts include one mobile and one battery line`() {
        val root = FrameLayout(context)
        val composite = FakeMobileCompositeView(context)
        composite.contentDescription = "Mobile network, 5G, 4 of 4 bars, SIM 1"
        val leaf = Fake_mobile_type_View(context)
        leaf.contentDescription = "Mobile network, 5G"
        composite.addView(leaf)
        root.addView(composite)
        val battery = FakeBatteryView(context)
        battery.contentDescription = "Battery 80 percent"
        root.addView(battery)

        val scan = IosSlotInventory.scan("home", root)
        val facts = IosStockState.facts(context, scan)
        assertEquals(2, facts.size)

        val mobile = facts.first { it.slot == "mobile" }
        assertEquals("-", mobile.level)
        assertEquals("4", mobile.max)
        assertEquals("4", mobile.bars)
        assertEquals("5g", mobile.label)
        assertEquals("5g", mobile.res)
        assertEquals("home", mobile.surface)

        val batteryFact = facts.first { it.slot == "battery" }
        assertEquals("80", batteryFact.level)
        assertEquals("100", batteryFact.max)
        assertEquals("-", batteryFact.bars)
        assertEquals("none", batteryFact.label)
        assertEquals("none", batteryFact.res)
    }

    @Test
    fun `facts never throw for a null-view scan`() {
        val empty = IosScan("home", emptyList(), 0, false, emptyList())
        assertTrue(IosStockState.facts(context, empty).isEmpty())
    }
}
