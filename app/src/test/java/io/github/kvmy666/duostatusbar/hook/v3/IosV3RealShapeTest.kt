package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Gate 1 real-shape assertions for R31 lane A (brainstorms/2026-12-03-r31 Q2/Q3/Q13).
 *
 * The trees reproduce the owner phone's dumped nodes exactly enough to exercise the structural rules:
 * keyguard `KeyguardStatusBarView#keyguard_header` > `status_icon_area` > `system_icons_container` >
 * `system_icons` > `StatBatteryMeterView#battery` (`sysui-dump.txt:22175-22256`), the real QS header
 * `OplusQuickStatusBarHeader` > `quick_qs_status_icons` (`:22309-22435`), the simple/split copies
 * (`:13923`, `:13937`, `:14065`) and the home seamless copy under
 * `status_bar_end_side_container_for_fake` (`:23464-23539`).
 *
 * The stand-ins only carry the real simple names the shape rules read; they are test-only and never
 * compiled into production. `OplusQSRootView`, `BatteryMeterView`, `ComposeView` and the resource-id
 * fixtures are declared once in this package (IosV3AttachTest/IosV3HeaderPlacementTest) and reused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3RealShapeTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    // ---- stand-ins with the measured simple names ------------------------------------------------

    internal class KeyguardStatusBarView(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    internal class KeyguardEndSideContentLayout(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    internal class StatBatteryMeterView(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    internal class OplusQuickStatusBarHeader(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    internal class OplusQSSimpleHeader(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    internal class QuickQsStatusIcons(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private object Ids {
        const val KEYGUARD_HEADER = 0x7f0a06d1
        const val STATUS_CONTENT = 0x7f0a0d67
        const val STATUS_ICON_AREA = 0x7f0a0d77
        const val SYSTEM_ICONS_CONTAINER = 0x7f0a0df9
        const val SYSTEM_ICONS = 0x7f0a0df8
        const val BATTERY = 0x7f0a01ac
        const val BATTERY_ICON = 0x7f0a01b4
        const val QUICK_QS = 0x7f0a0b64
        const val QS_AREA = 0x7f0a0b0a
        const val QS_STATUS_BAR = 0x7f0a0b55
        const val HEADER = 0x7f0a05e5
        const val HEADER_CONTAINER = 0x7f0a05e7
        const val SIMPLE_QS = 0x7f0a0ce3
        const val SPLIT_SHADE = 0x7f0a0d40
        const val SHADE_HEADER_ICONS = 0x7f0a0c9a
        const val WIFI = 0x7f0a0555
    }

    private val names = mapOf(
        Ids.KEYGUARD_HEADER to "keyguard_header",
        Ids.STATUS_CONTENT to "status_bar_content_container",
        Ids.STATUS_ICON_AREA to "status_icon_area",
        Ids.SYSTEM_ICONS_CONTAINER to "system_icons_container",
        Ids.SYSTEM_ICONS to "system_icons",
        Ids.BATTERY to "battery",
        Ids.BATTERY_ICON to "battery_icon_view",
        Ids.QUICK_QS to "quick_qs_status_icons",
        Ids.QS_AREA to "qs_container_area_layout",
        Ids.QS_STATUS_BAR to "qs_status_bar_container_layout",
        Ids.HEADER to "header",
        Ids.HEADER_CONTAINER to "header_container",
        Ids.SIMPLE_QS to "simple_qs_footer",
        Ids.SPLIT_SHADE to "split_shade_status_bar",
        Ids.SHADE_HEADER_ICONS to "shade_header_system_icons",
        Ids.WIFI to "wifi_signal"
    )

    private val viewContext: Context by lazy {
        FixedResourcesContext(appContext, NamedResources(appContext.resources, names))
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private fun layout(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
    }

    private fun hasBlock(view: View): Boolean {
        if (view is IosBlockView) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) if (hasBlock(view.getChildAt(i))) return true
        }
        return false
    }

    private fun countBlocks(view: View): Int {
        var count = if (view is IosBlockView) 1 else 0
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) count += countBlocks(view.getChildAt(i))
        }
        return count
    }

    private fun findBlock(root: View): IosBlockView? {
        if (root is IosBlockView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findBlock(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    /** The engine's own `start()` requires Mode.IOS; direct-runtime tests must enter the key first. */
    private fun enterIosKey() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : io.github.kvmy666.duostatusbar.hook.ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        assertTrue(ModeKeyController.enter(Mode.IOS).built)
    }

    private fun stockWifi(inkPx: Int = 38, boxPx: Int = 63): View {
        val image = ImageView(viewContext).apply {
            setImageDrawable(
                BitmapDrawable(viewContext.resources, Bitmap.createBitmap(1, inkPx, Bitmap.Config.ARGB_8888))
            )
            id = Ids.WIFI
            layoutParams = FrameLayout.LayoutParams(20, boxPx)
            layout(0, 0, 20, boxPx)
        }
        return FrameLayout(viewContext).apply {
            id = Ids.WIFI
            addView(image)
            layoutParams = LinearLayout.LayoutParams(20, boxPx)
            measure(
                View.MeasureSpec.makeMeasureSpec(20, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(boxPx, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 20, boxPx)
        }
    }

    /** A home row with a measurable stock Wi-Fi ink and a battery, used as the size owner. */
    private fun homeRow(): LinearLayout {
        val row = LinearLayout(viewContext)
        val battery = BatteryMeterView(viewContext).apply { id = Ids.BATTERY }
        row.addView(StatusIconContainer(viewContext))
        row.addView(battery)
        row.addView(stockWifi())
        layout(row, 125, 63)
        row.getChildAt(0).layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        row.getChildAt(2).layout(0, 0, 20, 63)
        return row
    }

    // ---- keyguard (:22175-22256) -----------------------------------------------------------------

    /**
     * The strip the hook stores is `system_icons`; the v3 header is the row identity above it, and the
     * block must still sit in `system_icons` after the battery.
     */
    @Test
    fun `keyguard header is keyguard_header and the block sits after the battery in system_icons`() {
        val window = FrameLayout(viewContext)
        val header = KeyguardStatusBarView(viewContext).apply { id = Ids.KEYGUARD_HEADER }
        val content = FrameLayout(viewContext).apply { id = Ids.STATUS_CONTENT }
        val iconArea = LinearLayout(viewContext).apply { id = Ids.STATUS_ICON_AREA }
        val container = KeyguardEndSideContentLayout(viewContext).apply {
            id = Ids.SYSTEM_ICONS_CONTAINER
        }
        val icons = LinearLayout(viewContext).apply { id = Ids.SYSTEM_ICONS }
        val battery = StatBatteryMeterView(viewContext).apply {
            id = Ids.BATTERY
            addView(ImageView(viewContext).apply {
                id = Ids.BATTERY_ICON
                layout(3, -25, 85, 26)
            })
        }
        icons.addView(StatusIconContainer(viewContext))
        icons.addView(battery)
        container.addView(icons)
        iconArea.addView(container)
        content.addView(iconArea)
        header.addView(content)
        window.addView(header)
        layout(window, 1272, 141)
        layout(header, 1272, 141)
        layout(content, 1272, 141)
        layout(iconArea, 497, 94)
        layout(container, 497, 94)
        layout(icons, 497, 74)
        layout(battery, 86, 56)

        val computed = IosV3HeaderLocator.keyguardHeader(icons, window)
        assertSame("the keyguard row is keyguard_header, not system_icons", header, computed)

        val lifecycle = IosV3SurfaceLifecycle({ IosBlockView(viewContext) })
        val adoption = lifecycle.adopt(IosV3Surface.KEYGUARD, computed!!)
        assertTrue(adoption is IosV3Adoption.Attached)
        val block = (adoption as IosV3Adoption.Attached).block
        assertSame("the block stays in the real icon row", icons, block.parent)
        assertEquals(icons.indexOfChild(battery) + 1, icons.indexOfChild(block))
    }

    /** Wave 1 hold on the same battery: the child at `3,-25-85,26` must not stay visibly drawn. */
    @Test
    fun `keyguard hold proves zero visible descendants for the child at 3 -25 85 26`() {
        val battery = StatBatteryMeterView(viewContext).apply {
            id = Ids.BATTERY
            layoutParams = ViewGroup.LayoutParams(86, 56)
            layout(0, 0, 86, 56)
        }
        battery.addView(ImageView(viewContext).apply {
            id = Ids.BATTERY_ICON
            layoutParams = ViewGroup.LayoutParams(82, 51)
            layout(3, -25, 85, 26)
        })
        val hold = IosV3BatteryHold()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()

        hold.hold(battery)
        battery.layout(0, 0, 0, 0)

        assertEquals("the child at 3,-25-85,26 must be held invisible", 0, hold.visibleDescendants(battery))
        assertTrue(hold.proven(battery))
        assertTrue("the keyguard battery is measure-gated", IosV3MeasureGate.shouldZero(battery))
        hold.releaseAll()
        assertFalse(IosV3MeasureGate.shouldZero(battery))
    }

    // ---- real QS header (:22309-22435) with the simple/split copies -------------------------------

    private fun realQsHeader(window: ViewGroup): QuickQsStatusIcons {
        val qsRoot = OplusQSRootView(viewContext)
        val area = FrameLayout(viewContext).apply { id = Ids.QS_AREA }
        val statusBar = FrameLayout(viewContext).apply { id = Ids.QS_STATUS_BAR }
        val header = OplusQuickStatusBarHeader(viewContext).apply { id = Ids.HEADER }
        val quick = QuickQsStatusIcons(viewContext).apply { id = Ids.QUICK_QS }
        quick.addView(StatBatteryMeterView(viewContext).apply { id = Ids.BATTERY })
        header.addView(quick)
        statusBar.addView(header)
        area.addView(statusBar)
        qsRoot.addView(area)
        window.addView(qsRoot)
        layout(window, 1272, 2772)
        layout(qsRoot, 1272, 2772)
        layout(area, 1272, 2772)
        layout(statusBar, 1272, 63)
        layout(header, 1020, 63)
        layout(quick, 95, 56)
        layout(quick.getChildAt(0), 86, 56)
        return quick
    }

    /** Returns the simple-QS copy row (the shade's own row on the phone). */
    private fun simpleAndSplitCopies(window: ViewGroup): QuickQsStatusIcons {
        val simple = OplusQSSimpleHeader(viewContext).apply { id = Ids.SIMPLE_QS }
        val headerContainer = LinearLayout(viewContext).apply { id = Ids.HEADER_CONTAINER }
        val fakeHeader = OplusQuickStatusBarHeader(viewContext).apply { id = Ids.HEADER }
        val fakeQuick = QuickQsStatusIcons(viewContext).apply { id = Ids.QUICK_QS }
        fakeQuick.addView(StatBatteryMeterView(viewContext).apply { id = Ids.BATTERY })
        fakeHeader.addView(fakeQuick)
        headerContainer.addView(fakeHeader)
        simple.addView(headerContainer)
        window.addView(simple)
        layout(simple, 1170, 2772)
        layout(headerContainer, 1170, 127)
        layout(fakeHeader, 1132, 101)
        layout(fakeQuick, 294, 101)
        layout(fakeQuick.getChildAt(0), 86, 101)

        val split = LinearLayout(viewContext).apply { id = Ids.SPLIT_SHADE }
        val splitQuick = QuickQsStatusIcons(viewContext).apply { id = Ids.QUICK_QS }
        splitQuick.addView(StatBatteryMeterView(viewContext).apply { id = Ids.BATTERY })
        split.addView(splitQuick)
        window.addView(split)
        layout(split, 0, 0)
        layout(splitQuick, 0, 0)
        return fakeQuick
    }

    @Test
    fun `quick qs locator picks the real OplusQuickStatusBarHeader instance`() {
        val window = FrameLayout(viewContext)
        val real = realQsHeader(window)
        simpleAndSplitCopies(window)

        val chosen = IosV3QuickQsLocator.find(window, Ids.QUICK_QS)

        assertSame("the real header instance wins over simple/split copies", real, chosen)
        assertTrue(IosV3QuickQsLocator.identity(real).contains("quick_qs_status_icons"))
    }

    // R31c item 3 (corrected): the real QS header is not the shade row on OOS16. The shown simple
    // copy under `OplusQSSimpleHeader` is its own instance (open1-dump.txt:11327,11345) while the QS
    // row lives under `panel_view_pager`/`OplusQSRootView` (:10448-10456). A captured QS container
    // therefore resolves the shade surface to the shown simple copy, not to the QS row.
    @Test
    fun `a captured qs container resolves to the shown simple shade copy`() {
        val window = FrameLayout(viewContext)
        val real = realQsHeader(window)
        val simple = simpleAndSplitCopies(window)
        val capturedHeader = real.parent as ViewGroup

        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = capturedHeader,
            window = window,
            quickQsId = Ids.QUICK_QS
        )

        assertSame("the supported simple copy is the shade row", simple, shade)
        assertFalse(
            "the shade row is not the QS row",
            IosV3QuickQsLocator.identity(real) == IosV3QuickQsLocator.identity(shade)
        )
    }

    // R31c item 3: only a real same-instance row is shared. The captured QS instance is the row the
    // QS surface resolves, so the runtime skips the shade engine and QS owns the one block.
    @Test
    fun `shared shade and qs attach exactly one block driven by qs settings`() {
        val window = FrameLayout(viewContext)
        val real = realQsHeader(window)
        simpleAndSplitCopies(window)
        val home = homeRow()
        val runtime = IosV3Runtime(
            context = appContext,
            registry = ActiveRegistry(),
            classLoader = appContext.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                when (surface) {
                    IosV3Surface.HOME -> home
                    IosV3Surface.KEYGUARD -> null
                    IosV3Surface.SHADE -> IosV3HeaderLocator.shadeRoot(
                        real,
                        window,
                        excludeKeyguard = null,
                        quickQsId = Ids.QUICK_QS
                    )
                    IosV3Surface.QS -> IosV3QuickQsLocator.find(window, Ids.QUICK_QS)
                }
            },
            settings = { ModuleSettings.DEFAULT.copy(iosMode = true, iosV3Beta = true) },
            beta = { true },
            clockId = 0
        )
        try {
            enterIosKey()
            runtime.start()
            layout(home, 125, 63)

            assertTrue("shade and QS are one header", IosV3Status.sharedShadeQs)
            assertEquals(
                "only one block in the shared row: ${IosV3Status.surfaces}",
                1,
                countBlocks(real)
            )
            assertTrue(
                "qs drives the shared block: ${IosV3Status.surfaces}",
                IosV3Status.surfaces["qs"]?.attached == true
            )
            assertTrue(
                "shade must be skipped: ${IosV3Status.surfaces}",
                IosV3Status.surfaces["shade"]?.attached != true
            )
        } finally {
            runtime.stop()
        }
    }

    // ---- AOSP split shade: distinct header and QS row ---------------------------------------------

    @Test
    fun `separate split shade and qs rows keep two blocks and are not shared`() {
        val window = FrameLayout(viewContext)
        val shade = LinearLayout(viewContext).apply { id = Ids.SPLIT_SHADE }
        val shadeIcons = LinearLayout(viewContext).apply { id = Ids.SHADE_HEADER_ICONS }
        val shadeBattery = StatBatteryMeterView(viewContext).apply { id = Ids.BATTERY }
        shadeIcons.addView(shadeBattery)
        shade.addView(shadeIcons)
        window.addView(shade)
        val real = realQsHeader(window)
        layout(shade, 300, 63)
        layout(shadeIcons, 300, 63)
        layout(shadeBattery, 86, 56)
        val home = homeRow()

        val runtime = IosV3Runtime(
            context = appContext,
            registry = ActiveRegistry(),
            classLoader = appContext.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                when (surface) {
                    IosV3Surface.HOME -> home
                    IosV3Surface.KEYGUARD -> null
                    IosV3Surface.SHADE -> IosV3HeaderLocator.shadeRoot(
                        null,
                        window,
                        excludeKeyguard = null,
                        quickQsId = Ids.QUICK_QS
                    )
                    IosV3Surface.QS -> IosV3QuickQsLocator.find(window, Ids.QUICK_QS)
                }
            },
            settings = { ModuleSettings.DEFAULT.copy(iosMode = true, iosV3Beta = true) },
            beta = { true },
            clockId = 0
        )
        try {
            enterIosKey()
            runtime.start()
            layout(home, 125, 63)

            assertFalse("distinct headers are not shared", IosV3Status.sharedShadeQs)
            assertEquals(
                "the shade row owns one block: ${IosV3Status.surfaces}",
                1,
                countBlocks(shade)
            )
            assertEquals(
                "the QS row owns one block: ${IosV3Status.surfaces}",
                1,
                countBlocks(real)
            )
        } finally {
            runtime.stop()
        }
    }

    // ---- home seamless copy (:23464-23539) --------------------------------------------------------

    @Test
    fun `home for fake tree anchors on system_icons`() {
        val window = FrameLayout(viewContext)
        val endSide = FrameLayout(viewContext)
        val forFake = FrameLayout(viewContext)
        val endSideContent = EndSideContentLayout(viewContext)
        val icons = LinearLayout(viewContext).apply { id = Ids.SYSTEM_ICONS }
        val battery = StatBatteryMeterView(viewContext).apply { id = Ids.BATTERY }
        icons.addView(StatusIconContainer(viewContext))
        icons.addView(battery)
        endSideContent.addView(icons)
        forFake.addView(endSideContent)
        endSide.addView(forFake)
        window.addView(endSide)
        layout(window, 1272, 141)
        layout(endSide, 584, 94)
        layout(forFake, 240, 94)
        layout(endSideContent, 240, 94)
        layout(icons, 240, 74)
        layout(battery, 86, 56)

        val lifecycle = IosV3SurfaceLifecycle({ IosBlockView(viewContext) })
        val adoption = lifecycle.adopt(IosV3Surface.HOME, window)
        assertTrue(adoption is IosV3Adoption.Attached)
        val block = (adoption as IosV3Adoption.Attached).block
        assertEquals("the for_fake home row is system_icons", icons, block.parent)
        assertEquals(icons.indexOfChild(battery) + 1, icons.indexOfChild(block))
    }

    @After
    fun tearDown() {
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
    }
}
