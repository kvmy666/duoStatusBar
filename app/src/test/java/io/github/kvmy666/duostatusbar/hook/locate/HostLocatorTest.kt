package io.github.kvmy666.duostatusbar.hook.locate

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryKind
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R41-A locator tests: synthetic view trees shaped like the measured field reports (generic class
 * names only, no vendor literal). Every case pins one rule from the design — ink, cap, GONE ancestry,
 * the top band, the ink filter and the deterministic score order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HostLocatorTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    // ---------------------------------------------------------------------------------------------
    // (a) owner: classic battery 86x63 with a GONE percentage, cap from a 1272x141 window
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `owner battery ink and frozen seat`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply {
            id = percentId
            visibility = View.GONE
        }
        battery.addView(percent)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1272, 141)
        place(row, 0, 0, 200, 63)
        place(battery, 0, 0, 86, 63)
        place(percent, 0, 0, 40, 63)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        choice!!
        assertEquals(86, choice.ink.widthPx)
        assertEquals(63, choice.ink.heightPx)
        assertEquals(141, choice.capPx)
        assertSame(root, choice.capRow)
        assertEquals(HostSurface.HOME, choice.surface)
        assertEquals(107, HostSize.sidePx(choice.ink.widthPx, 135, DuoPrefs.DESIGN_OLD, choice.capPx))
        assertEquals(121, HostSize.heightPx(107))
    }

    // ---------------------------------------------------------------------------------------------
    // (b) a GONE 0x0 legacy battery beside a visible measured battery in one row
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `visible battery beats a gone zero ink legacy battery`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val legacy = StandBatteryMeterView(context).apply { visibility = View.GONE }
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply {
            id = percentId
            visibility = View.GONE
        }
        battery.addView(percent)
        row.addView(legacy)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1272, 110)
        place(row, 0, 0, 300, 94)
        place(legacy, 0, 0, 0, 0)
        place(battery, 0, 0, 89, 94)
        place(percent, 60, 0, 29, 94)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        choice!!
        assertEquals(89, choice.ink.widthPx)
        assertEquals(94, choice.ink.heightPx)
        assertEquals(110, choice.capPx)
        assertEquals(82, HostSize.sidePx(choice.ink.widthPx, 100, DuoPrefs.DESIGN_OLD, choice.capPx))
    }

    // ---------------------------------------------------------------------------------------------
    // (c) a visible percentage stacked beside the icon narrows the ink
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `visible percentage is removed from the ink width`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply { id = percentId }
        battery.addView(percent)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1272, 141)
        place(row, 0, 0, 300, 60)
        place(battery, 0, 0, 153, 60)
        place(percent, 90, 0, 63, 60)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        choice!!
        assertEquals(90, choice.ink.widthPx)
        assertEquals(60, choice.ink.heightPx)
        assertEquals(141, choice.capPx)
        assertEquals(83, HostSize.sidePx(choice.ink.widthPx, 100, DuoPrefs.DESIGN_OLD, choice.capPx))
    }

    // ---------------------------------------------------------------------------------------------
    // (d) dead classic 0x0 loses to the visible Compose; no zero-ink choice survives
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `visible compose beats a dead classic and zero ink rows are dropped`() {
        val ids = IdRegistry()
        val composeId = ids.id("battery_meter_composable_view")
        val context = context(ids)
        val root = TestFrame(context)
        val deadRow = TestFrame(context)
        val dead = StandBatteryMeterView(context).apply { visibility = View.GONE }
        val composeRow = TestFrame(context)
        val compose = StandComposeView(context).apply { id = composeId }
        deadRow.addView(dead)
        composeRow.addView(compose)
        root.addView(deadRow)
        root.addView(composeRow)
        place(root, 0, 0, 1080, 141)
        place(deadRow, 0, 0, 100, 50)
        place(dead, 0, 0, 0, 0)
        place(composeRow, 100, 0, 300, 42)
        place(compose, 0, 0, 207, 42)

        val ranked = HostLocator.ranked(root)
        assertEquals(1, ranked.size)
        assertEquals(IosV3BatteryKind.COMPOSE, ranked[0].node.kind)
        assertEquals(207, ranked[0].ink.widthPx)
        assertEquals(42, ranked[0].ink.heightPx)
        assertTrue(ranked.all { it.ink.widthPx > 0 })
    }

    // ---------------------------------------------------------------------------------------------
    // (e) a battery under a GONE ancestor is rejected outright
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `gone ancestor battery is rejected`() {
        val context = context(IdRegistry())
        val root = TestFrame(context)
        val gone = TestFrame(context).apply { visibility = View.GONE }
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        row.addView(battery)
        gone.addView(row)
        root.addView(gone)
        place(root, 0, 0, 1272, 141)
        place(gone, 0, 0, 400, 100)
        place(row, 0, 0, 300, 63)
        place(battery, 0, 0, 86, 63)

        assertTrue(HostLocator.ranked(root).isEmpty())
        assertNull(HostLocator.locate(HostSurface.HOME, root))
    }

    // ---------------------------------------------------------------------------------------------
    // (f) with one inked row, the zero-ink row does not survive
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `only inked rows survive when any ink exists`() {
        val context = context(IdRegistry())
        val root = TestFrame(context)
        val deadRow = TestFrame(context)
        val dead = StandBatteryMeterView(context)
        val inkRow = TestFrame(context)
        val ink = StandBatteryMeterView(context)
        deadRow.addView(dead)
        inkRow.addView(ink)
        root.addView(deadRow)
        root.addView(inkRow)
        place(root, 0, 0, 1080, 141)
        place(deadRow, 0, 0, 100, 50)
        place(dead, 0, 0, 0, 0)
        place(inkRow, 100, 0, 200, 63)
        place(ink, 0, 0, 86, 63)

        val ranked = HostLocator.ranked(root)
        assertEquals(1, ranked.size)
        assertEquals(86, ranked[0].ink.widthPx)
    }

    // ---------------------------------------------------------------------------------------------
    // (g) the lower-band (AOD) row loses to the top-band row
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `lower band row is not a status bar host`() {
        val context = context(IdRegistry())
        val root = TestFrame(context)
        val topRow = TestFrame(context)
        val topBattery = StandBatteryMeterView(context)
        val aodRow = TestFrame(context)
        val aodBattery = StandBatteryMeterView(context)
        topRow.addView(topBattery)
        aodRow.addView(aodBattery)
        root.addView(topRow)
        root.addView(aodRow)
        place(root, 0, 0, 1080, 2340)
        place(topRow, 0, 32, 300, 63)
        place(topBattery, 0, 0, 86, 63)
        place(aodRow, 0, 1246, 300, 64)
        place(aodBattery, 0, 0, 57, 64)

        val ranked = HostLocator.ranked(root)
        assertEquals(1, ranked.size)
        assertEquals(32, ranked[0].row.top)
        assertTrue(ranked.none { it.row.top == 1246 })
    }

    // ---------------------------------------------------------------------------------------------
    // (h) cap: root 1 px high falls back to the row, and 1 px row leaves the cap unknown
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `cap falls back to the host row then to unknown`() {
        val context = context(IdRegistry())

        val shortRoot = TestFrame(context)
        val tallRow = TestFrame(context)
        val tallBattery = StandBatteryMeterView(context)
        tallRow.addView(tallBattery)
        shortRoot.addView(tallRow)
        place(shortRoot, 0, 0, 1080, 1)
        place(tallRow, 0, 0, 200, 90)
        place(tallBattery, 0, 0, 86, 63)

        val tallChoice = HostLocator.locate(HostSurface.HOME, shortRoot)
        assertNotNull(tallChoice)
        tallChoice!!
        assertEquals(90, tallChoice.capPx)
        assertSame(tallRow, tallChoice.capRow)

        val flatRoot = TestFrame(context)
        val flatRow = TestFrame(context)
        val flatBattery = StandBatteryMeterView(context)
        flatRow.addView(flatBattery)
        flatRoot.addView(flatRow)
        place(flatRoot, 0, 0, 1080, 1)
        place(flatRow, 0, 0, 200, 1)
        place(flatBattery, 0, 0, 0, 0)

        val flatChoice = HostLocator.locate(HostSurface.HOME, flatRoot)
        assertNotNull(flatChoice)
        flatChoice!!
        assertEquals(0, flatChoice.capPx)
        assertNull(flatChoice.capRow)
    }

    // A degenerate root no longer exempts every ink from the shape rule: a 981x6 bar in a 1 px root
    // is still a bar, and must never become the size base.
    @Test
    fun `a wide bar in a one pixel root is still implausible`() {
        assertFalse(
            "the root-height exemption must not let a 981x6 bar through",
            HostLocator.isPlausibleInk(981, 6, 88, 981, 1)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // (i) excludeRows / excludeRoots keep a keyguard row out of the shade
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `exclusion keeps a keyguard row out of the shade`() {
        val context = context(IdRegistry())
        val root = TestFrame(context)
        val keyguardRoot = TestFrame(context)
        val keyguardRow = TestFrame(context)
        val keyguardBattery = StandBatteryMeterView(context)
        val shadeRow = TestFrame(context)
        val shadeBattery = StandBatteryMeterView(context)
        keyguardRow.addView(keyguardBattery)
        keyguardRoot.addView(keyguardRow)
        shadeRow.addView(shadeBattery)
        root.addView(keyguardRoot)
        root.addView(shadeRow)
        place(root, 0, 0, 1272, 141)
        place(keyguardRoot, 0, 0, 400, 60)
        place(keyguardRow, 0, 0, 400, 60)
        place(keyguardBattery, 0, 0, 200, 60)
        place(shadeRow, 0, 0, 400, 60)
        place(shadeBattery, 0, 0, 50, 60)

        // Without exclusion the larger keyguard battery takes the higher area tie-break.
        val base = HostLocator.locate(HostSurface.SHADE, root)
        assertNotNull(base)
        assertSame(keyguardRow, base!!.row)

        val byRow = HostLocator.locate(HostSurface.SHADE, root, excludeRows = setOf(keyguardRow))
        assertNotNull(byRow)
        assertSame(shadeRow, byRow!!.row)

        val byRoot = HostLocator.locate(HostSurface.SHADE, root, excludeRoots = listOf(keyguardRoot))
        assertNotNull(byRoot)
        assertSame(shadeRow, byRoot!!.row)
    }

    // ---------------------------------------------------------------------------------------------
    // (j) one result per surface, and ranked() order is stable across calls
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `one result per surface and a stable order`() {
        val context = context(IdRegistry())
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1272, 141)
        place(row, 0, 0, 200, 63)
        place(battery, 0, 0, 86, 63)

        for (surface in HostSurface.values()) {
            val choice = HostLocator.locate(surface, root)
            assertNotNull("surface $surface", choice)
            assertEquals(surface, choice!!.surface)
        }

        val first = HostLocator.ranked(root)
        val second = HostLocator.ranked(root)
        assertEquals(first.size, second.size)
        for (index in first.indices) {
            assertSame(first[index].node.view, second[index].node.view)
            assertEquals(first[index].score, second[index].score)
        }
        assertEquals(1, first.size)
    }

    // ---------------------------------------------------------------------------------------------
    // (k) U4: the row that owns the icon strip wins over an identical box in a bare row
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `icon row outranks an identical battery in a bare row`() {
        val ids = IdRegistry()
        val composeId = ids.id("battery_composable_view")
        val classicId = ids.id("battery_bar")
        val context = context(ids)

        val root = TestFrame(context)
        // The icon row: a measured row that directly owns a status-icon strip.
        val iconRow = TestFrame(context)
        val iconStrip = StandStatusIconContainer(context)
        val compose = StandComposeView(context).apply { id = composeId }
        iconRow.addView(iconStrip)
        iconRow.addView(compose)

        // The loose duplicate: the same battery box in a bare row that starts higher in the window.
        val bareRow = TestFrame(context)
        val classic = StandBatteryMeterView(context).apply { id = classicId }
        bareRow.addView(classic)

        root.addView(iconRow)
        root.addView(bareRow)
        place(root, 0, 0, 1080, 127)
        place(iconRow, 0, 38, 276, 50)
        place(iconStrip, 0, 0, 0, 0)
        place(compose, 0, 0, 26, 29)
        place(bareRow, 0, 0, 300, 29)
        place(classic, 0, 0, 26, 29)

        val ranked = HostLocator.ranked(root)
        assertEquals(2, ranked.size)
        assertEquals(IosV3BatteryKind.COMPOSE, ranked[0].node.kind)
        assertSame(compose, ranked[0].node.view)
        // Without the icon-row score the bare row wins the top tie-break; the +5 must flip it.
        assertTrue(ranked[0].row.top > ranked[1].row.top)
    }

    // ---------------------------------------------------------------------------------------------
    // (l) V2463A: the measured icon child is the ink, not node minus percentage
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `icon child beats a percentage that overlays most of the battery`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply { id = percentId }
        val icon = StandIconView(context)
        battery.addView(percent)
        battery.addView(icon)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1080, 300)
        place(row, 0, 0, 300, 129)
        place(battery, 0, 0, 114, 129)
        place(percent, 0, 0, 105, 108)
        place(icon, 105, 0, 63, 36)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(63, choice!!.ink.widthPx)
        assertEquals(36, choice.ink.heightPx)
    }

    @Test
    fun `icon child below four fifths keeps its own box`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val iconId = ids.id("battery_icon_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply { id = percentId }
        val icon = StandIconView(context).apply { id = iconId }
        battery.addView(percent)
        battery.addView(icon)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1272, 300)
        place(row, 0, 0, 400, 159)
        place(battery, 0, 0, 141, 159)
        place(percent, 0, 0, 63, 60)
        place(icon, 3, 55, 86, 48)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(86, choice!!.ink.widthPx)
        assertEquals(48, choice.ink.heightPx)
    }

    @Test
    fun `progressbar battery view is the ink`() {
        val ids = IdRegistry()
        val progressId = ids.id("stat_battery_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val progress = StandProgressBar(context).apply { id = progressId }
        battery.addView(progress)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 720, 300)
        place(row, 0, 0, 300, 53)
        place(battery, 0, 0, 104, 53)
        place(progress, 3, 14, 48, 24)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(48, choice!!.ink.widthPx)
        assertEquals(24, choice.ink.heightPx)
    }

    @Test
    fun `icon filling the node keeps the frozen owner box`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val iconId = ids.id("battery_icon_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply {
            id = percentId
            visibility = View.GONE
        }
        val icon = StandIconView(context).apply { id = iconId }
        battery.addView(percent)
        battery.addView(icon)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1272, 141)
        place(row, 0, 0, 200, 63)
        place(battery, 0, 0, 86, 63)
        place(percent, 0, 0, 40, 63)
        place(icon, 0, 6, 82, 51)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(86, choice!!.ink.widthPx)
        assertEquals(63, choice.ink.heightPx)
    }

    @Test
    fun `wide percentage without an icon keeps the node box`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply { id = percentId }
        battery.addView(percent)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1080, 300)
        place(row, 0, 0, 300, 60)
        place(battery, 0, 0, 100, 60)
        place(percent, 0, 0, 70, 60)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(100, choice!!.ink.widthPx)
        assertEquals(60, choice.ink.heightPx)
    }

    // ---------------------------------------------------------------------------------------------
    // (m) structural percentage text: a visible TextView with no percent token is still eligible
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `structural text subtracts even without a percent token`() {
        val ids = IdRegistry()
        val labelId = ids.id("charge_label")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val label = LabelTextView(context).apply { id = labelId }
        battery.addView(label)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1080, 141)
        place(row, 0, 0, 300, 60)
        place(battery, 0, 0, 200, 60)
        place(label, 0, 0, 60, 20)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(140, choice!!.ink.widthPx)
        assertEquals(60, choice.ink.heightPx)
        assertTrue(choice.ink.evidence.contains("box_minus_percentage"))
    }

    // ---------------------------------------------------------------------------------------------
    // (n) two visible TextViews: the percent-named one wins the tie-break, not the larger label
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `percent named text wins over a larger label`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val labelId = ids.id("charge_label")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val label = LabelTextView(context).apply { id = labelId }
        val percent = PercentageTextView(context).apply { id = percentId }
        battery.addView(label)
        battery.addView(percent)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1080, 141)
        place(row, 0, 0, 300, 60)
        place(battery, 0, 0, 200, 60)
        place(label, 0, 0, 100, 40)
        place(percent, 0, 0, 60, 20)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        // The 60 px percent text wins over the 100 px label, so the ink is 200 - 60 (not 200 - 100).
        assertEquals(140, choice!!.ink.widthPx)
        assertEquals(60, choice.ink.heightPx)
    }

    // ---------------------------------------------------------------------------------------------
    // (o) structural icon: a non-text leaf with no icon/battery token is the glyph
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `structural leaf with no icon token is the ink child`() {
        val ids = IdRegistry()
        val slotId = ids.id("slot")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val slot = TestFrame(context).apply { id = slotId }
        battery.addView(slot)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1080, 141)
        place(row, 0, 0, 300, 60)
        place(battery, 0, 0, 150, 60)
        place(slot, 0, 0, 90, 40)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(90, choice!!.ink.widthPx)
        assertEquals(40, choice.ink.heightPx)
        assertTrue(choice.ink.evidence.startsWith("icon:"))
    }

    // ---------------------------------------------------------------------------------------------
    // (p) owner 86x63 with an 82x51 icon and a GONE percentage keeps the frozen box
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `owner icon under four fifths keeps 86 by 63`() {
        val ids = IdRegistry()
        val percentId = ids.id("battery_percentage_view")
        val iconId = ids.id("battery_icon_view")
        val context = context(ids)
        val root = TestFrame(context)
        val row = TestFrame(context)
        val battery = StandBatteryMeterView(context)
        val percent = PercentageTextView(context).apply {
            id = percentId
            visibility = View.GONE
        }
        val icon = StandIconView(context).apply { id = iconId }
        battery.addView(percent)
        battery.addView(icon)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 1272, 141)
        place(row, 0, 0, 200, 63)
        place(battery, 0, 0, 86, 63)
        place(percent, 0, 0, 40, 63)
        place(icon, 0, 6, 82, 51)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        assertNotNull(choice)
        assertEquals(86, choice!!.ink.widthPx)
        assertEquals(63, choice.ink.heightPx)
        assertTrue(choice.ink.evidence.contains("86x63"))
    }

    // ---------------------------------------------------------------------------------------------
    // (q) tie-break uses the row offset in the ROOT, not the parent-relative row.top
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `ranked tie-break uses the row offset in the root not row top`() {
        val context = context(IdRegistry())
        val root = TestFrame(context)
        val parentA = TestFrame(context)
        val rowA = TestFrame(context)
        val batteryA = StandBatteryMeterView(context)
        val parentB = TestFrame(context)
        val rowB = TestFrame(context)
        val batteryB = StandBatteryMeterView(context)
        rowA.addView(batteryA)
        parentA.addView(rowA)
        rowB.addView(batteryB)
        parentB.addView(rowB)
        root.addView(parentA)
        root.addView(parentB)
        place(root, 0, 0, 1080, 1600)
        place(parentA, 0, 500, 400, 63)
        place(rowA, 0, 0, 300, 63)
        place(batteryA, 0, 0, 86, 63)
        place(parentB, 0, 0, 400, 68)
        place(rowB, 0, 5, 300, 63)
        place(batteryB, 0, 0, 86, 63)

        assertEquals(0, rowA.top)
        assertEquals(5, rowB.top)
        assertEquals(500, HostLocator.topInRoot(rowA, root))
        assertEquals(5, HostLocator.topInRoot(rowB, root))

        val ranked = HostLocator.ranked(root)
        assertEquals(2, ranked.size)
        // The old parent-relative `row.top` order would pick A (0 < 5); the root offset picks B.
        assertSame(rowB, ranked[0].row)
        assertSame(rowA, ranked[1].row)
        assertSame(rowB, HostLocator.locate(HostSurface.HOME, root)!!.row)
    }

    // ---------------------------------------------------------------------------------------------
    // (r) nested header at 53/141 stays in band; nested AOD row at 1246/2340 is rejected
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `nested header stays in band while a nested aod row is outside`() {
        val context = context(IdRegistry())

        val headerRoot = TestFrame(context)
        val headerParent = TestFrame(context)
        val headerRow = TestFrame(context)
        val headerBattery = StandBatteryMeterView(context)
        headerRow.addView(headerBattery)
        headerParent.addView(headerRow)
        headerRoot.addView(headerParent)
        place(headerRoot, 0, 0, 1272, 141)
        place(headerParent, 0, 53, 400, 88)
        place(headerRow, 0, 0, 282, 60)
        place(headerBattery, 0, 0, 86, 60)

        assertEquals(53, HostLocator.topInRoot(headerRow, headerRoot))
        assertTrue(!HostLocator.isOutsideBand(headerRow, headerRoot))
        assertNotNull(HostLocator.locate(HostSurface.HOME, headerRoot))

        val aodRoot = TestFrame(context)
        val aodParent = TestFrame(context)
        val aodRow = TestFrame(context)
        val aodBattery = StandBatteryMeterView(context)
        aodRow.addView(aodBattery)
        aodParent.addView(aodRow)
        aodRoot.addView(aodParent)
        place(aodRoot, 0, 0, 1080, 2340)
        place(aodParent, 0, 1246, 300, 64)
        place(aodRow, 0, 0, 300, 64)
        place(aodBattery, 0, 0, 57, 64)

        assertEquals(1246, HostLocator.topInRoot(aodRow, aodRoot))
        assertTrue(HostLocator.isOutsideBand(aodRow, aodRoot))
        assertNull(HostLocator.locate(HostSurface.HOME, aodRoot))
    }

    // ---------------------------------------------------------------------------------------------
    // Tree helpers and stand-ins (generic names only)
    // ---------------------------------------------------------------------------------------------

    private fun context(ids: IdRegistry): Context {
        val fixed = TestResources(appContext.resources, ids.idToName())
        return TestContext(appContext, fixed)
    }

    private fun place(view: View, left: Int, top: Int, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(left, top, left + width, top + height)
    }

    private class IdRegistry {
        private val ids = LinkedHashMap<String, Int>()
        private var next = 0x7f3a0001

        fun id(name: String): Int = ids.getOrPut(name) { next++ }

        fun idToName(): Map<Int, String> = ids.entries.associate { it.value to it.key }
    }

    @Suppress("DEPRECATION")
    private class TestResources(base: Resources, private val names: Map<Int, String>) :
        Resources(base.assets, base.displayMetrics, base.configuration) {
        override fun getResourceEntryName(id: Int): String = names[id] ?: super.getResourceEntryName(id)
    }

    private class TestContext(base: Context, private val fixed: Resources) : ContextWrapper(base) {
        override fun getResources(): Resources = fixed
    }

    private class TestFrame(context: Context) : FrameLayout(context)

    private class StandBatteryMeterView(context: Context) : FrameLayout(context)

    private class StandComposeView(context: Context) : FrameLayout(context)

    private class StandStatusIconContainer(context: Context) : FrameLayout(context)

    private class StandIconView(context: Context) : ImageView(context)

    private class StandProgressBar(context: Context) : ProgressBar(context)

    private class PercentageTextView(context: Context) : TextView(context)

    private class LabelTextView(context: Context) : TextView(context)
}
