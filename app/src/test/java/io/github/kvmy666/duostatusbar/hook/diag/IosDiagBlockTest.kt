package io.github.kvmy666.duostatusbar.hook.diag

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.DuoGuard
import io.github.kvmy666.duostatusbar.hook.DuoMapping
import io.github.kvmy666.duostatusbar.hook.IosBatteryV2
import io.github.kvmy666.duostatusbar.hook.IosResourceEngine
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The readers/module assembler (R26 logging-upgrade §3). A home tree with the measured slot shapes
 * yields the inventory/stock/readers/state lines, a second dump re-emits the same stored snapshot
 * without another tree walk, a Compose host produces `ios compose`, OxygenOS stays empty, and a
 * non-OxygenOS family that is not on the v2 route can never be `works`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosDiagBlockTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    class FakeWifiView(context: Context) : View(context) {
        fun getSlot(): String = "wifi"
    }

    class FakeMobileCompositeView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    class Fake_mobile_type_View(context: Context) : ImageView(context)

    class FakeBatteryView(context: Context) : View(context) {
        fun getSlot(): String = "battery"
    }

    class FakeSingleBindableStatusBarComposeIconView(context: Context) : View(context) {
        fun getSlot(): String = "wifi"
    }

    /** A stock Wi-Fi slot whose visibility can be made unreadable after it is added to the tree. */
    class ThrowingWifiView(context: Context) : View(context) {
        @Volatile
        var unreadable = false

        fun getSlot(): String = "wifi"

        override fun getVisibility(): Int =
            if (unreadable) throw IllegalStateException("unreadable") else super.getVisibility()
    }

    /** A stock Wi-Fi icon with a real (non-Ios) drawable. */
    class FakeStockImageView(context: Context) : ImageView(context) {
        fun getSlot(): String = "wifi"
    }

    @Before
    fun setUp() {
        IosDiagBlock.resetForTest()
        DuoGuard.resetForTest()
        BarTint.reset()
        IosResourceEngine.resetEvidenceForTest()
        IosResourceEngine.deactivate()
        IosBatteryV2.resetCountersForTest()
        IosBatteryV2.setOwnerHooksForTest(oplusHooked = false, aospHooked = false, oplusBinderHooked = false)
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "")
    }

    @After
    fun tearDown() {
        IosDiagBlock.resetForTest()
        DuoGuard.resetForTest()
        BarTint.reset()
        IosBatteryV2.setOwnerHooksForTest(oplusHooked = false, aospHooked = false, oplusBinderHooked = false)
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "")
    }

    private fun rom(id: String): RomAdapter = RomAdapter(
        id = id,
        label = id,
        systemUiPackage = "com.android.systemui",
        containerIds = emptyList(),
        batteryId = "battery",
        notes = "test"
    )

    /** The measured slot shapes: a Wi-Fi icon, a mobile composite with a mobile_type leaf, a battery. */
    private fun home(): FrameLayout {
        val root = FrameLayout(context)
        val wifi = FakeWifiView(context).apply { contentDescription = "Wi-Fi, 3 of 3 bars" }
        root.addView(wifi, FrameLayout.LayoutParams(20, 20))
        val mobile = FakeMobileCompositeView(context).apply {
            contentDescription = "Mobile network, 5G, 4 of 4 bars"
        }
        mobile.addView(Fake_mobile_type_View(context).apply { contentDescription = "Mobile network, 5G" })
        root.addView(mobile, FrameLayout.LayoutParams(20, 20))
        val battery = FakeBatteryView(context).apply { contentDescription = "Battery 80 percent" }
        root.addView(battery, FrameLayout.LayoutParams(20, 20))
        root.layout(0, 0, 100, 40)
        return root
    }

    private fun surfaces(root: View?): List<IosSurface> = listOf(IosSurface("home", root))

    @Test
    fun `readers emits inventory stock readers and state`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val lines = IosDiagBlock.readersLines(context, settings, surfaces(home()), rom("samsung"))

        assertTrue(lines.any { it.startsWith("ios slot inventory:") })
        assertTrue(lines.any { it.startsWith("ios slot summary:") })
        assertTrue(lines.any { it.startsWith("ios stock:") })
        assertTrue(lines.any { it.startsWith("ios readers:") })
        assertTrue(lines.any { it.startsWith("ios state:") })
        assertTrue(lines.any { it.contains("compose=no") })
    }

    @Test
    fun `a second dump re-emits the same stored lines`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val root = home()
        val first = IosDiagBlock.readersLines(context, settings, surfaces(root), rom("samsung"))
        val second = IosDiagBlock.readersLines(context, settings, surfaces(root), rom("samsung"))

        assertEquals(first, second)
    }

    @Test
    fun `a compose host produces compose yes and an ios compose line`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val root = FrameLayout(context)
        root.addView(FakeSingleBindableStatusBarComposeIconView(context))
        val surface = surfaces(root)

        val readers = IosDiagBlock.readersLines(context, settings, surface, rom("samsung"))
        assertTrue(readers.any { it.startsWith("ios slot inventory:") && it.contains("compose=yes") })

        val module = IosDiagBlock.moduleLines(context, settings, surface, rom("samsung"))
        assertTrue(module.any { it.startsWith("ios compose:") && it.contains("whole=yes") })
    }

    @Test
    fun `oxygenos is disabled and emits no new lines`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true, hideOtherIcons = true)
        val surface = surfaces(home())
        val oxygenos = rom("oxygenos")

        assertFalse(IosDiagBlock.enabled(context, settings, oxygenos))
        assertTrue(IosDiagBlock.readersLines(context, settings, surface, oxygenos).isEmpty())
        assertTrue(IosDiagBlock.moduleLines(context, settings, surface, oxygenos).isEmpty())
    }

    @Test
    fun `a non oxygenos family without the v2 route is never works`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true, hideOtherIcons = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("samsung"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("device=broken") ||
            verdict.contains("device=degraded"))
        assertFalse("verdict: $verdict", verdict.contains("device=works"))
    }

    @Test
    fun `one epoch line immediately precedes the verdict and shares its install id`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("samsung"))

        val epochs = module.filter { it.startsWith("ios epoch:") }
        assertEquals("exactly one epoch line: $module", 1, epochs.size)
        val epochLine = epochs.single()
        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertEquals(
            "the epoch line must be the line immediately before the verdict: $module",
            module.indexOf(verdict!!) - 1,
            module.indexOf(epochLine)
        )

        val install = Regex("(?:^| )install=([^ ]+)")
        val epochInstall = install.find(epochLine)?.groupValues?.get(1)
        val verdictInstall = install.find(verdict)?.groupValues?.get(1)
        assertNotNull("the epoch line must carry install=: $epochLine", epochInstall)
        assertTrue("the epoch install must be a real id, not '-': $epochLine", epochInstall != "-")
        assertEquals("the epoch and verdict must name the same install", verdictInstall, epochInstall)
        assertTrue("epoch line: $epochLine", epochLine.contains("pid="))
        assertTrue("epoch line: $epochLine", epochLine.contains("activatedAt="))
        assertTrue("epoch line: $epochLine", epochLine.contains("generation="))
        assertTrue("epoch line: $epochLine", epochLine.contains("build="))
        assertTrue("epoch line: $epochLine", epochLine.contains("epoch="))
    }

    @Test
    fun `battery counts parse installs and failures with fields between them`() {
        val line = "ios v2 battery: active=true installed=true views=5 installs=4 " +
            "reasserts=0 retries=2 failures=1 firstFailure=none level=80 state=live"
        assertEquals(4 to 1, IosDiagBlock.parseBatteryCounts(line))
        assertEquals(0 to 0, IosDiagBlock.parseBatteryCounts(null))
        assertEquals(3 to 0, IosDiagBlock.parseBatteryCounts("installs=3"))
    }

    private fun slotFact(role: String): IosSlotFact = IosSlotFact(
        surface = "home",
        slot = role,
        role = role,
        occ = 1,
        view = "View",
        drawable = "none",
        compose = false,
        boxW = 0,
        boxH = 0,
        vis = 0,
        slotSrc = "field",
        cd = "none"
    )

    @Test
    fun `v2 never requests a hide for a core role while Duo does`() {
        val v2 = ModuleSettings.DEFAULT.copy(iosMode = true, hideOtherIcons = true)
        val duo = ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true)

        // v2 replaces the core icons in place; only a non-core role the settings target counts.
        assertFalse(IosDiagBlock.hideRequestedFor(slotFact("wifi"), v2))
        assertFalse(IosDiagBlock.hideRequestedFor(slotFact("mobile"), v2))
        assertFalse(IosDiagBlock.hideRequestedFor(slotFact("battery"), v2))
        assertTrue(IosDiagBlock.hideRequestedFor(slotFact("other"), v2))

        // A hiddenStockIcons entry for a core role is likewise ignored under v2.
        val v2HiddenCore = v2.copy(hiddenStockIcons = "battery")
        assertFalse(IosDiagBlock.hideRequestedFor(slotFact("battery"), v2HiddenCore))

        // Duo hides the replaced core kinds itself, so they count there.
        assertTrue(IosDiagBlock.hideRequestedFor(slotFact("wifi"), duo))
    }

    @Test
    fun `a v2 dump with hideOtherIcons cannot aggregate hide failed for a drawn core slot`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        root.addView(FakeWifiView(activity), FrameLayout.LayoutParams(20, 20))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(40, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 100, 40)

        val settings = ModuleSettings.DEFAULT.copy(iosMode = true, hideOtherIcons = true)
        val module = IosDiagBlock.moduleLines(
            activity,
            settings,
            listOf(IosSurface("home", root)),
            rom("samsung")
        )

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertFalse("a drawn core slot must never aggregate hide=failed: $verdict",
            verdict!!.contains("hide=failed"))
        assertTrue(
            "the core wifi hide row must be stock, not failed: $module",
            module.none { it.startsWith("ios hide:") && it.contains("slot=wifi") && it.contains("state=failed") }
        )
    }

    @Test
    fun `an unreadable hide proof is stock and never proven`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val root = FrameLayout(context)
        val view = ThrowingWifiView(context)
        root.addView(view)
        view.unreadable = true

        val module = IosDiagBlock.moduleLines(
            context,
            settings,
            listOf(IosSurface("home", root)),
            rom("samsung")
        )

        val hide = module.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=wifi") }
        assertNotNull("a hide row must be emitted: $module", hide)
        assertTrue("an unreadable proof must be stock: $hide", hide!!.contains("state=stock"))
        assertFalse("an unreadable proof must never be proven: $hide", hide.contains("state=proven"))
    }

    @Test
    fun `a hidden stock slot is not a blank outside the v2 route`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val wifi = FakeStockImageView(activity).apply {
            setImageDrawable(ColorDrawable(Color.WHITE))
            alpha = 0f
        }
        root.addView(wifi, FrameLayout.LayoutParams(20, 20))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(40, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 100, 40)

        val module = IosDiagBlock.moduleLines(
            activity,
            ModuleSettings.DEFAULT.copy(iosMode = true),
            listOf(IosSurface("home", root)),
            rom("samsung")
        )

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("a non-v2 route owns no blanks: $verdict", verdict!!.contains("blanks=none"))
        assertFalse("a hidden stock slot must not become a blank: $verdict", verdict.contains("blanks=wifi"))
    }

    @Test
    fun `a second dump re-emits the first tint after the bar colour changes`() {
        BarTint.reset()
        BarTint.setClockForTest { 1000L }
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val root = FrameLayout(context)
        val owner = View(context)
        root.addView(owner)
        assertTrue(BarTint.update(DuoMapping.BLACK, owner, 1000L))

        val first = IosDiagBlock.moduleLines(
            context,
            settings,
            listOf(IosSurface("home", root)),
            rom("samsung")
        )
        val firstTint = first.firstOrNull { it.startsWith("ios tint:") && it.contains("surface=home") }
        assertNotNull("the first dump must record a tint: $first", firstTint)
        assertTrue("the first tint must be black: $firstTint", firstTint!!.contains("color=BLACK"))

        // Move the live bar to white (two readings at least the confirm gap apart commit it).
        assertFalse(BarTint.update(DuoMapping.WHITE, owner, 5000L))
        assertTrue(BarTint.update(DuoMapping.WHITE, owner, 6000L))

        val second = IosDiagBlock.moduleLines(
            context,
            settings,
            listOf(IosSurface("home", root)),
            rom("samsung")
        )
        val secondTint = second.firstOrNull { it.startsWith("ios tint:") && it.contains("surface=home") }
        assertNotNull("the second dump must re-emit a tint: $second", secondTint)
        assertTrue(
            "the stored first observation must survive a later colour change: $secondTint",
            secondTint!!.contains("color=BLACK")
        )
    }

    @Test
    fun `the ios module lines trail the existing settings block`() {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/Diag.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("Diag.kt not found from ${File(".").absolutePath}")
        val code = file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
        val settings = code.indexOf("settings?.let {")
        val ios = code.indexOf("IosDiagBlock.moduleLines(")
        assertTrue("the settings block must exist", settings >= 0)
        assertTrue("the ios module block must exist", ios >= 0)
        assertTrue(
            "the ios module lines must follow the settings block (settings=$settings ios=$ios)",
            ios > settings
        )
    }
}
