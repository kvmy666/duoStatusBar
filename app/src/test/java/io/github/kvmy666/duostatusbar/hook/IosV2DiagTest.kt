package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.content.res.Resources
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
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
import org.robolectric.shadows.ShadowBuild

/**
 * REL210: the additive `ios v2 diag:` block (surfaces/slots, clock, classes, counters, settings) and
 * the one-shot failure gate. The block is on only while iOS mode is on, so an off dump stays
 * byte-identical to the historical one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV2DiagTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        IosV2Log.resetForTest()
        IosSlotLayout.resetForTest()
        IosExtras.resetForTest()
        IosResourceEngine.resetEvidenceForTest()
        RiveBindReport.resetForTest()
        L.clearRecentForTest()
    }

    @After
    fun tearDown() {
        IosSlotLayout.restoreAll()
        IosSlotLayout.resetForTest()
        IosExtras.resetForTest()
        IosV2Log.resetForTest()
        IosResourceEngine.resetEvidenceForTest()
        RiveBindReport.resetForTest()
        L.clearRecentForTest()
    }

    /** A home tree with the real measured three-level chains for Wi-Fi, cell and battery. */
    private class Tree(context: Context) {
        val root = FrameLayout(context)
        val container = LinearLayout(context)

        val wifiOuter = FrameLayout(context)
        val wifiGroup = LinearLayout(context)
        val wifiCombo = FrameLayout(context)
        val wifiSignal = ImageView(context)

        val mobileOuter = FrameLayout(context)
        val mobileGroup = LinearLayout(context)
        val mobileCombo = FrameLayout(context)
        val signal = ImageView(context)
        val label = ImageView(context)

        val battery = FrameLayout(context)
        val batteryLeaf = ImageView(context)

        init {
            container.orientation = LinearLayout.HORIZONTAL
            root.addView(container)

            wifiOuter.addView(wifiGroup, FrameLayout.LayoutParams(70, 63))
            wifiGroup.addView(wifiCombo, LinearLayout.LayoutParams(70, 51))
            wifiCombo.addView(wifiSignal, FrameLayout.LayoutParams(60, 51))
            container.addView(wifiOuter, LinearLayout.LayoutParams(70, 63))

            mobileOuter.addView(mobileGroup, FrameLayout.LayoutParams(80, 63))
            mobileGroup.addView(mobileCombo, LinearLayout.LayoutParams(80, 63))
            mobileCombo.addView(signal, FrameLayout.LayoutParams(60, 51))
            mobileCombo.addView(label, FrameLayout.LayoutParams(20, 16))
            container.addView(mobileOuter, LinearLayout.LayoutParams(80, 63))

            battery.addView(batteryLeaf, FrameLayout.LayoutParams(82, 51))
            container.addView(battery, LinearLayout.LayoutParams(86, 63))
        }
    }

    private fun glyph(kind: IosIconKind, visual: IosVisual, w: Int, h: Int): IosGlyphDrawable =
        IosDrawables.create(
            kind,
            visual,
            w,
            h,
            relativeSize = false,
            captureColorFilter = true
        )

    private fun registerAll(tree: Tree) {
        IosSlotLayout.screenWidthOverrideForTest = 1272
        IosSlotLayout.hostInkOverrideForTest = 33.48f
        // Production activates the layout before a bind registers a slot (DuoHook).
        IosSlotLayout.activate(ModuleSettings.DEFAULT)

        tree.wifiSignal.setImageDrawable(
            glyph(IosIconKind.WIFI, IosVisual(wifiLevel = 3f), 60, 51)
        )
        assertTrue(IosSlotLayout.registerWifi(tree.wifiSignal))

        tree.signal.setImageDrawable(
            glyph(IosIconKind.CELL, IosVisual(cellBars = 3f), 60, 51)
        )
        tree.label.visibility = View.VISIBLE
        tree.label.setImageDrawable(
            glyph(
                IosIconKind.WIFI,
                IosVisual(wifiSlot = IosWifiSlot.DataType("5G")),
                20,
                16
            )
        )
        assertTrue(IosSlotLayout.registerMobile(tree.signal, tree.label))

        tree.batteryLeaf.setImageDrawable(
            glyph(IosIconKind.BATTERY, IosVisual(batteryLevel = 0.5f), 82, 51)
        )
        assertTrue(IosSlotLayout.registerBattery(tree.battery, tree.batteryLeaf))
    }

    private fun iosSettings(): ModuleSettings = ModuleSettings.DEFAULT.copy(
        iosMode = true,
        iosBatteryScale = 120,
        iosBatteryOffset = 5,
        iosWifiScale = 90,
        iosWifiOffset = -3,
        iosCellScale = 110,
        iosCellOffset = 2,
        hideExtras = false,
        simDisplay = "dual",
        iosPercentInside = true
    )

    private fun blockLines(tree: Tree, settings: ModuleSettings, stage: Int = 0): List<String> {
        val shade = FrameLayout(context)
        val dump = Diag.collect(
            context,
            tree.root,
            stage,
            settings,
            null,
            extraRoots = listOf("shade window" to shade)
        )
        return dump.lines()
    }

    private fun lineAfter(lines: List<String>, prefix: String): String =
        lines.firstOrNull { it.trimStart().startsWith(prefix) } ?: ""

    // ----------------------------------------------------------------------------- the block

    @Test
    fun `block is present only when iOS mode is on`() {
        val tree = Tree(context)
        registerAll(tree)

        val on = blockLines(tree, iosSettings())
        assertEquals(1, on.count { it.trim() == "ios v2 diag:" })

        val off = Diag.collect(context, tree.root, 0, ModuleSettings.DEFAULT, null)
        assertFalse(off.lines().any { it.contains("ios v2 diag:") })
        // Two off dumps are byte-identical: nothing was added on the off path.
        assertEquals(off, Diag.collect(context, tree.root, 0, ModuleSettings.DEFAULT, null))
    }

    @Test
    fun `surface line carries outer leaf and label px and an empty surface says none`() {
        val tree = Tree(context)
        registerAll(tree)
        val lines = blockLines(tree, iosSettings())

        val home = lineAfter(lines, "slots home:")
        assertTrue("home line: $home", home.contains("wifi(outer="))
        assertTrue("home line: $home", home.contains("leaf="))
        assertTrue("home line: $home", home.contains("cell(outer="))
        assertTrue("home line: $home", home.contains("label="))
        assertTrue("home line: $home", home.contains("battery(outer="))

        // A supplied surface with no registered slot is still named, with slots=none.
        assertTrue(
            lines.any { it.trim().startsWith("slots shade_window:") && it.contains("slots=none") }
        )
    }

    @Test
    fun `clock line carries the last cap source and id state`() {
        val tree = Tree(context)
        registerAll(tree)

        val missing = lineAfter(blockLines(tree, iosSettings()), "clock cap=")
        assertTrue("clock line: $missing", missing.contains("cap=31px"))
        assertTrue("clock line: $missing", missing.contains("source=host"))
        assertTrue("clock line: $missing", missing.contains("id=missing"))

        IosSlotLayout.configure(0x7f0a0123, "com.android.systemui")
        val resolved = lineAfter(blockLines(tree, iosSettings()), "clock cap=")
        assertTrue("clock line: $resolved", resolved.contains("id=resolved"))
        assertTrue("clock line: $resolved", resolved.contains("0x7f0a0123"))
    }

    @Test
    fun `hook class fields and counters and settings are reported`() {
        val tree = Tree(context)
        registerAll(tree)

        IosV2Log.failureOnce("unit.site", IllegalStateException("boom-counter"))
        IosV2Log.retry("unit.retry", "no reading")
        val lines = blockLines(tree, iosSettings())

        val hooks = lineAfter(lines, "hooks engine=")
        assertTrue("hooks: $hooks", hooks.contains("engine=${IosResourceEngine.hookClassesForDiagnostics}"))
        assertTrue("hooks: $hooks", hooks.contains("battery=${IosBatteryV2.hookClassesForDiagnostics}"))

        val hooks2 = lineAfter(lines, "hooks2 stacked=")
        assertTrue("hooks2: $hooks2", hooks2.contains("stacked=${IosStackedSim.hookClassesForDiagnostics}"))
        assertTrue("hooks2: $hooks2", hooks2.contains("placement=${IosMobileTypePlacement.hookClassesForDiagnostics}"))
        assertTrue("hooks2: $hooks2", hooks2.contains("extras=${IosExtras.hookClassesForDiagnostics}"))
        assertTrue("hooks2: $hooks2", hooks2.contains("order=${IosIconOrder.hookClassesForDiagnostics}"))

        val counters = lineAfter(lines, "counters ")
        assertTrue("counters: $counters", counters.contains("failures=1"))
        assertTrue("counters: $counters", counters.contains("retries=1"))
        assertTrue("counters: $counters", counters.contains("firstFailure="))
        assertTrue("counters: $counters", counters.contains("orderPasses="))
        assertTrue("counters: $counters", counters.contains("extrasHidden="))
        assertTrue("counters: $counters", counters.contains("engineCalls="))
        assertTrue("counters: $counters", counters.contains("stackedSwaps="))

        val settings = lineAfter(lines, "settings ")
        assertTrue("settings: $settings", settings.contains("batteryScale=120"))
        assertTrue("settings: $settings", settings.contains("batteryOffset=5"))
        assertTrue("settings: $settings", settings.contains("wifiScale=90"))
        assertTrue("settings: $settings", settings.contains("wifiOffset=-3"))
        assertTrue("settings: $settings", settings.contains("cellScale=110"))
        assertTrue("settings: $settings", settings.contains("cellOffset=2"))
        assertTrue("settings: $settings", settings.contains("hideExtras=false"))
        assertTrue("settings: $settings", settings.contains("simDisplay=dual"))
        assertTrue("settings: $settings", settings.contains("percentInside=true"))
    }

    @Test
    fun `timing delivery inventory and a structured rive bind line are reported`() {
        val tree = Tree(context)
        registerAll(tree)
        RiveBindReport.beginAttempt()
        RiveBindReport.record("poll", "no view model instance after 25 polls")

        // A failure is only current at Rive stage; a stage 0 dump must not print it.
        val stage0 = blockLines(tree, iosSettings(), stage = 0)
        assertFalse(
            "stage 0 must not print a rive bind line: $stage0",
            stage0.any { it.trim().startsWith("rive bind:") }
        )

        val lines = blockLines(tree, iosSettings(), stage = 2)

        val timing = lineAfter(lines, "ios v2 timing:")
        assertTrue("timing: $timing", timing.contains("activatedAt="))
        assertTrue("timing: $timing", timing.contains("mapReadyAt="))
        assertTrue("timing: $timing", timing.contains("buildMs="))
        assertTrue("timing: $timing", timing.contains("callsBeforeMap="))
        assertTrue("timing: $timing", timing.contains("calls="))

        val delivery = lineAfter(lines, "ios v2 delivery:")
        assertTrue("delivery: $delivery", delivery.contains("resourcesImpl calls="))
        assertTrue("delivery: $delivery", delivery.contains("viewIcons="))
        assertTrue(
            "delivery must inventory the bar's icon ImageViews: $delivery",
            delivery.contains("ImageView:IosWifiDrawable")
        )
        if (delivery.contains("calls=0")) {
            assertTrue(
                "a zero-call delivery line must say the bar was not observed: $delivery",
                delivery.contains("not observed")
            )
        }

        assertEquals(
            "rive bind: reason=poll detail=no_view_model_instance_after_25_polls",
            lineAfter(lines, "rive bind:").trim()
        )
    }

    @Test
    fun `counters and timing carry the epoch and install on a non oxygenos family`() {
        ShadowBuild.setManufacturer("samsung")
        ShadowBuild.setBrand("samsung")
        ShadowBuild.setProduct("SM-S928B")
        IosResourceEngine.deactivate()
        try {
            val lines = IosV2Report.lines(context, iosSettings(), FrameLayout(context), emptyList())
            val counters = lineAfter(lines, "counters ")
            val timing = lineAfter(lines, "ios v2 timing:")
            assertTrue("counters: $counters", counters.contains(" epoch="))
            assertTrue("counters: $counters", counters.contains(" install="))
            assertTrue("timing: $timing", timing.contains(" epoch="))
            assertTrue("timing: $timing", timing.contains(" install="))

            val pair = Regex(" epoch=([^ ]+) install=([^ ]+)")
            val counterPair = pair.find(counters)
            val timingPair = pair.find(timing)
            assertNotNull("counters pair: $counters", counterPair)
            assertNotNull("timing pair: $timing", timingPair)
            assertEquals(
                "both lines must name the same epoch",
                counterPair!!.groupValues[1],
                timingPair!!.groupValues[1]
            )
            assertEquals(
                "both lines must name the same install",
                counterPair.groupValues[2],
                timingPair.groupValues[2]
            )
        } finally {
            ShadowBuild.reset()
        }
    }

    @Test
    fun `counters and timing stay unchanged on oxygenos`() {
        ShadowBuild.setManufacturer("OnePlus")
        ShadowBuild.setBrand("OnePlus")
        ShadowBuild.setProduct("CPH2747")
        IosResourceEngine.deactivate()
        try {
            val lines = IosV2Report.lines(context, iosSettings(), FrameLayout(context), emptyList())
            val counters = lineAfter(lines, "counters ")
            val timing = lineAfter(lines, "ios v2 timing:")
            assertFalse("counters must stay frozen: $counters", counters.contains(" epoch="))
            assertFalse("counters must stay frozen: $counters", counters.contains(" install="))
            assertFalse("timing must stay frozen: $timing", timing.contains(" epoch="))
            assertFalse("timing must stay frozen: $timing", timing.contains(" install="))
        } finally {
            ShadowBuild.reset()
        }
    }

    // ------------------------------------------------------------------ R18 miss gating

    @Test
    fun `a non oxygenos family reports one per piece capability line and oxygenos omits it`() {
        ShadowBuild.setManufacturer("samsung")
        ShadowBuild.setBrand("samsung")
        ShadowBuild.setProduct("SM-S928B")
        // Force the resolver to answer from the build identity, not a stale active engine.
        IosResourceEngine.deactivate()
        try {
            val samsung = IosV2Report.lines(
                context,
                iosSettings(),
                FrameLayout(context),
                emptyList()
            )
            val lines = samsung.filter { it.startsWith("ios v2 capability:") }
            assertEquals("exactly one capability line: $samsung", 1, lines.size)
            val line = lines.single()
            assertTrue("capability line: $line", line.contains("family=samsung"))
            assertTrue("capability line: $line", line.contains("stacked=UNSUPPORTED"))
            assertTrue("capability line: $line", line.contains("engine=PARTIAL"))

            ShadowBuild.setManufacturer("OnePlus")
            ShadowBuild.setBrand("OnePlus")
            ShadowBuild.setProduct("CPH2747")
            val oxygenos = IosV2Report.lines(
                context,
                iosSettings(),
                FrameLayout(context),
                emptyList()
            )
            assertFalse(
                "oxygenos must keep its frozen dump: $oxygenos",
                oxygenos.any { it.startsWith("ios v2 capability:") }
            )
        } finally {
            ShadowBuild.reset()
        }
    }

    @Test
    fun `capability line drops fast path aliases and unknown rows and names the canonical family`() {
        // Blank, the frozen OxygenOS family and every alias of it stay silent.
        for (silent in listOf("", "oxygenos", "oneplus", "oxygen", "bogus_family")) {
            assertNull(
                "family '$silent' must not write a capability line",
                IosV2Report.capabilityLine(silent)
            )
        }
        // A genuine AOSP row keeps its line; a non-AOSP alias resolves to its canonical id.
        val aosp = IosV2Report.capabilityLine("aosp")
        assertTrue("aosp keeps its own line: $aosp", aosp != null && aosp.contains("family=aosp"))
        val samsung = IosV2Report.capabilityLine("oneui")
        assertTrue(
            "an alias must print the canonical family: $samsung",
            samsung != null && samsung.startsWith("ios v2 capability: family=samsung ")
        )
    }

    @Test
    fun `an installed battery owner never prints a battery miss but a real absence does`() {
        // The report resolves its family from the ROM when the engine is inactive.
        ShadowBuild.setManufacturer("OnePlus")
        ShadowBuild.setBrand("OnePlus")
        ShadowBuild.setProduct("CPH2747")
        // Force the report to resolve the family from the ROM instead of a stale active engine.
        IosResourceEngine.deactivate()
        IosBatteryV2.resetCountersForTest()
        try {
            // The owner report's first token is a zero-size boot retry, not a miss.
            val root = FrameLayout(context)
            val image = ImageView(context)
            root.addView(image)
            val controller =
                IosBatteryV2.Controller(root, image, IntArray(0), context, false, 20)
            assertFalse(controller.install(IosBatteryReading(level = 70, plugged = false, status = 0)))
            IosBatteryV2.noteInstallRefused(controller)
            assertEquals("retry_stock_size_0x0_<=_0", IosBatteryV2.firstFailureForDiagnostics)

            IosBatteryV2.setOwnerHooksForTest(
                oplusHooked = true,
                aospHooked = true,
                oplusBinderHooked = true
            )
            assertTrue(IosBatteryV2.installedFor("oxygenos"))
            val installed = IosV2Report.lines(
                context,
                iosSettings(),
                FrameLayout(context),
                emptyList()
            )
            assertFalse(
                "an installed owner must not report piece=battery: $installed",
                installed.any { it.contains("piece=battery") }
            )

            IosBatteryV2.setOwnerHooksForTest(oplusHooked = false, aospHooked = false)
            assertFalse(IosBatteryV2.installedFor("oxygenos"))
            val missing = IosV2Report.lines(
                context,
                iosSettings(),
                FrameLayout(context),
                emptyList()
            )
            assertTrue(
                "a real absence keeps the exact measured text: $missing",
                missing.contains(
                    "ios v2 miss family=oxygenos piece=battery " +
                        "tried=StatBatteryMeterView,BatteryViewBinder,BatteryMeterView"
                )
            )
        } finally {
            IosBatteryV2.setOwnerHooksForTest(oplusHooked = false, aospHooked = false)
            IosBatteryV2.resetCountersForTest()
            ShadowBuild.reset()
        }
    }

    @Test
    fun `optional stacked candidates alone never print a stacked miss`() {
        ShadowBuild.setManufacturer("OnePlus")
        ShadowBuild.setBrand("OnePlus")
        ShadowBuild.setProduct("CPH2747")
        // Force the report to resolve the family from the ROM instead of a stale active engine.
        IosResourceEngine.deactivate()
        // No test seam exists on IosStackedSim and this task may not edit it; mutate its diagnostic
        // fact set through reflection, then restore it exactly.
        val facts = stackedClassFacts()
        val saved = synchronized(facts) { facts.toList() }
        try {
            synchronized(facts) {
                facts.clear()
                facts.add("missing:TMOStatusBarMobileViewBinder")
                facts.add("missing:SprintStatusBarMobileViewBinder")
                facts.add("missing:BigTypeStatusBarMobileViewBinder")
            }
            val optionalOnly = IosV2Report.lines(
                context,
                iosSettings(),
                FrameLayout(context),
                emptyList()
            )
            assertFalse(
                "optional-only candidates must not print a stacked miss: $optionalOnly",
                optionalOnly.any { it.contains("piece=stacked") }
            )

            synchronized(facts) {
                facts.clear()
                facts.add("missing:OplusStatusBarMobileViewBinder")
            }
            val realMiss = IosV2Report.lines(
                context,
                iosSettings(),
                FrameLayout(context),
                emptyList()
            )
            assertTrue(
                "a missing Oplus binder is the real stacked miss: $realMiss",
                realMiss.contains(
                    "ios v2 miss family=oxygenos piece=stacked " +
                        "tried=OplusStatusBarMobileViewBinder"
                )
            )
        } finally {
            synchronized(facts) {
                facts.clear()
                facts.addAll(saved)
            }
            ShadowBuild.reset()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun stackedClassFacts(): MutableSet<String> {
        val field = IosStackedSim::class.java.getDeclaredField("classFacts")
        field.isAccessible = true
        return field.get(IosStackedSim) as MutableSet<String>
    }

    @Test
    fun `a keyguard root is named keyguard`() {
        val tree = Tree(context)
        registerAll(tree)
        val dump = Diag.collect(
            context,
            tree.root,
            0,
            iosSettings(),
            null,
            extraRoots = listOf("shade window" to KeyguardRootView(context))
        )
        assertTrue(
            dump.lines().any { it.trim().startsWith("slots keyguard:") && it.contains("slots=none") }
        )
    }

    private class KeyguardRootView(context: Context) : FrameLayout(context)

    // ---------------------------------------------------------------- swallowed failure -> once

    /** A group whose resources throw, to exercise a real guarded catch without Xposed. */
    private class ThrowingGroup(context: Context) : FrameLayout(context) {
        var fail = false

        override fun getResources(): Resources =
            if (fail) throw IllegalStateException("boom-resource") else super.getResources()
    }

    @Test
    fun `a swallowed failure logs exactly once with site and reason`() {
        val root = ThrowingGroup(context)
        root.fail = true
        IosExtras.apply(true)

        assertFalse(IosExtras.registerWifiFrom(root))
        assertFalse(IosExtras.registerWifiFrom(root))

        val matches = L.recentText().lines().filter {
            it.contains("ios v2 extras.identifier.wifi_signal failed:")
        }
        assertEquals("expected exactly one once-line, got: $matches", 1, matches.size)
        assertTrue(matches.single(), matches.single().contains("IllegalStateException"))
        assertTrue(matches.single(), matches.single().contains("boom-resource"))
        assertTrue("the counter still counts both occurrences", IosV2Log.failures >= 2)
    }
}
