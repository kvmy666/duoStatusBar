package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.BatteryMeterView
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R-HIDE on the runtime: the host row's container hides Wi-Fi/cell plus the user's `slot:` keys,
 * refuses airplane, never hides the battery that is the host, and restores every added slot on stop.
 * `hideOtherIcons` is the archive parse/scan route (`slot:` only).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoRuntimeHideTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class FakeStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }
    }

    private class SlotView(context: Context, private val slot: String) : FrameLayout(context) {
        fun getSlot(): String = slot
    }

    private class Row(
        val row: FrameLayout,
        val container: FakeStatusIconContainer,
        val battery: View
    )

    private fun tree(battery: View = BatteryMeterView(context)): Row {
        val row = FrameLayout(context)
        val container = FakeStatusIconContainer(context)
        val wifi = SlotView(context, "wifi")
        val mobile = SlotView(context, "mobile")
        val bluetooth = SlotView(context, "bluetooth")
        val volte = SlotView(context, "volte")
        val airplane = SlotView(context, "airplane")
        val alarm = SlotView(context, "alarm")
        for (child in listOf(wifi, mobile, bluetooth, volte, airplane, alarm)) {
            container.addView(child)
            child.layout(0, 0, 8, 8)
        }
        row.addView(container)
        row.addView(battery)
        row.layout(0, 0, 195, 63)
        container.layout(0, 0, 190, 63)
        battery.layout(195 - 86, 0, 195, 63)
        return Row(row, container, battery)
    }

    private fun settings(hidden: String = "", hideOther: Boolean = false) =
        ModuleSettings.DEFAULT.copy(
            enabled = true,
            sizePercent = 135,
            designStyle = DuoPrefs.DESIGN_OLD,
            hiddenStockIcons = hidden,
            hideOtherIcons = hideOther
        )

    private fun features() = FeatureSet(
        BarOwner.DUO,
        DuoRenderer.CANVAS,
        setOf(DuoFeature.RING),
        SharedHook.entries.toSet()
    )

    private fun runtime(row: Row, settings: ModuleSettings): DuoRuntime {
        val registry = ActiveRegistry()
        return DuoRuntime(
            context = context,
            classLoader = context.classLoader,
            registry = registry,
            roots = DuoRoots(home = { row.row }, bar = { row.row }),
            settingsProvider = { settings },
            featuresProvider = { features() },
            surfaces = setOf(IosV3Surface.HOME),
            installHooks = false,
            startMonitor = false
        )
    }

    @Before
    fun setUp() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoHideHold.releaseAll()
        DuoProbe.resetForTest()
        BarTint.reset()
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoHideHold.releaseAll()
        DuoProbe.resetForTest()
        BarTint.reset()
    }

    @Test
    fun `user slots and wifi cell are applied and restored while the battery host stays`() {
        val row = tree()
        val duo = runtime(
            row,
            settings(hidden = "slot:bluetooth,slot:volte,slot:battery,slot:airplane")
        )
        try {
            duo.start()

            assertTrue(row.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile", "bluetooth", "volte")))
            assertFalse("airplane is refused", row.container.mIgnoredSlots.contains("airplane"))
            assertFalse("the host battery is never hidden", row.container.mIgnoredSlots.contains("battery"))
            assertTrue("an unselected vendor slot stays", row.container.mIgnoredSlots.contains("alarm_clock"))
            assertEquals(View.VISIBLE, row.battery.visibility)

            val slots = duo.hideSlotsForTest(row.battery)
            assertTrue(slots.containsAll(listOf("wifi", "mobile", "bluetooth", "volte")))
            assertFalse(slots.contains("airplane"))
            assertFalse(slots.contains("battery"))
            assertEquals(
                setOf("wifi", "mobile", "bluetooth", "volte"),
                duo.hideResultForTest(row.battery)!!.addedSlots.toSet()
            )
        } finally {
            duo.stop()
        }
        assertEquals("release restores every added slot", listOf("alarm_clock"), row.container.mIgnoredSlots)
        assertEquals(View.VISIBLE, row.battery.visibility)
    }

    @Test
    fun `a resolved hide proof clears the stale surface line`() {
        val row = tree()
        val duo = runtime(row, settings())
        try {
            // The container's own layout pass re-lays its children from their (unmeasured) 0x0 size,
            // so pin the two requested leaves to a measured box before probing.
            row.container.getChildAt(0).layout(0, 0, 8, 8)
            row.container.getChildAt(1).layout(8, 0, 16, 8)
            val leak = DuoHideProof.probeNow(
                surface = "home",
                slots = listOf("wifi", "mobile"),
                widthBefore = row.container.width,
                widthAfter = row.container.width,
                container = row.container,
                root = row.row,
                globalVisibleOf = { true },
                isShownOf = { true }
            )
            assertNotNull("the still-visible stock slots are a leak", leak)
            duo.recordHideProof("home", leak)
            assertTrue(
                "a leak is published in the report rows",
                duo.diagnosticRows().any { it.startsWith("duo hide proof: surface=home") }
            )

            // The next layout resolves the leak: both requested leaves are now GONE.
            row.container.getChildAt(0).visibility = View.GONE
            row.container.getChildAt(1).visibility = View.GONE
            val resolved = DuoHideProof.probeNow(
                surface = "home",
                slots = listOf("wifi", "mobile"),
                widthBefore = row.container.width,
                widthAfter = row.container.width,
                container = row.container,
                root = row.row,
                globalVisibleOf = { true },
                isShownOf = { true }
            )
            assertNull("nothing leaks after the hide", resolved)
            duo.recordHideProof("home", resolved)
            assertFalse(
                "the resolved leak must not keep printing its old line",
                duo.diagnosticRows().any { it.contains("duo hide proof:") }
            )
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `hide other icons scans the row slots but never the battery or airplane`() {
        val row = tree()
        val duo = runtime(row, settings(hideOther = true))
        try {
            duo.start()

            assertTrue("wifi/mobile are always hidden", row.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
            assertTrue("the scan hides the remaining user-visible slot", row.container.mIgnoredSlots.contains("alarm"))
            assertTrue(row.container.mIgnoredSlots.contains("bluetooth"))
            assertFalse(row.container.mIgnoredSlots.contains("airplane"))
            assertFalse("the host battery is never scanned as a target", row.container.mIgnoredSlots.contains("battery"))
        } finally {
            duo.stop()
        }
        assertEquals(listOf("alarm_clock"), row.container.mIgnoredSlots)
    }
}
