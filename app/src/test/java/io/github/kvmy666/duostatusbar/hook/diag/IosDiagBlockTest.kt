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
import io.github.kvmy666.duostatusbar.hook.HideSlotFact
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.surface.StatusSurface
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceSnapshot
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SurfaceStatus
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
 * The readers/module assembler (R26 logging-upgrade §3, refreshed per dump by R27-A2). A home tree with
 * the measured slot shapes yields the inventory/stock/readers/state lines, a second dump reports the
 * current tree (a colour/hide/visibility change updates the same line), a Compose host produces
 * `ios compose`, Duo on OxygenOS stays empty while a live iOS mode there emits the verdict, and a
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

    class FakeAirplaneView(context: Context) : View(context) {
        fun getSlot(): String = "airplane"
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
        IosDiagBlock.setSynchronousScanForTest(true)
        DuoGuard.resetForTest()
        BarTint.reset()
        IosV3Status.reset()
        // reset() keeps the persisted beta; the fixture must still start beta-off with no surfaces.
        IosV3Status.beta = false
        IosV3Status.sharedShadeQs = false
        IosV3Status.publish(emptyMap())
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "")
    }

    @After
    fun tearDown() {
        IosDiagBlock.resetForTest()
        DuoGuard.resetForTest()
        BarTint.reset()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.sharedShadeQs = false
        IosV3Status.publish(emptyMap())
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

    // R41-B3: the surface line used to hard-code row=no even when the measured tree held a battery.
    @Test
    fun `the surface row fact follows the measured battery slot`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val withBattery = IosDiagBlock.moduleLines(
            context, settings, surfaces(home()), rom("samsung")
        )
        val surfaceLine = withBattery.firstOrNull { it.startsWith("ios surface: surface=home ") }
        assertNotNull("the home surface line must exist: $withBattery", surfaceLine)
        assertTrue("a measured battery slot is a row: $surfaceLine", surfaceLine!!.contains("row=yes"))

        val empty = FrameLayout(context)
        val withoutBattery = IosDiagBlock.moduleLines(
            context, settings, surfaces(empty), rom("samsung")
        )
        val emptyLine = withoutBattery.firstOrNull { it.startsWith("ios surface: surface=home ") }
        assertNotNull("the empty home surface line must exist: $withoutBattery", emptyLine)
        assertFalse("an empty tree has no battery row: $emptyLine", emptyLine!!.contains("row=yes"))
        assertTrue(emptyLine.contains("row=no"))
    }

    @Test
    fun `an oxygenos duo dump is disabled and emits no new lines`() {
        // R39-KG item 2: the frozen contract is Duo on OxygenOS (iosMode=false). The hide toggles must
        // not open the gate there; only a live iOS mode or a live v3 runtime does.
        val settings = ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true)
        val surface = surfaces(home())
        val oxygenos = rom("oxygenos")

        assertFalse(IosDiagBlock.enabled(context, settings, oxygenos))
        assertTrue(IosDiagBlock.readersLines(context, settings, surface, oxygenos).isEmpty())
        assertTrue(IosDiagBlock.moduleLines(context, settings, surface, oxygenos).isEmpty())
    }

    @Test
    fun `an active v3 runtime opens the gate on oxygenos despite a stale ios mode snapshot`() {
        // A freeze/stale settings snapshot can read iosMode=false while the v3 runtime owns the bar;
        // the runtime's own active flag is the truthful "iOS is active" fact, so the verdict must exist.
        IosV3Status.active = true
        IosV3Status.beta = true
        val settings = ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true)
        val oxygenos = rom("oxygenos")

        assertTrue(IosDiagBlock.enabled(context, settings, oxygenos))
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), oxygenos)
        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("an active v3 run must emit the verdict: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("route=v3"))
        assertFalse("an active v3 run must not read device=n/a: $verdict", verdict.contains("device=n/a"))
    }

    @Test
    fun `a replayed oxygenos dump with ios mode on emits the ios verdict line`() {
        // Field shape (realme RMX5210 A17): the dump resolved to `id=oxygenos` while `iosMode=true`, so
        // the old gate returned false before the iOS-mode check and no verdict was emitted even though
        // the v3 runtime was attaching/hiding. The module must emit its own line, not the app sentinel.
        IosV3Status.active = true
        IosV3Status.beta = true
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true, hideOtherIcons = false)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("oxygenos"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("the oxygenos ios-mode dump must carry a verdict: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("route=v3"))
        assertFalse(
            "the app sentinel must not stand in for the module verdict: $verdict",
            verdict.contains("missing:no ios verdict line")
        )
    }

    @Test
    fun `a non oxygenos family without a live v3 route is never works`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true, hideOtherIcons = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("samsung"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("device=broken") ||
            verdict.contains("device=degraded"))
        assertFalse("verdict: $verdict", verdict.contains("device=works"))
    }

    @Test
    fun `an active v3 runtime names the v3 route and the beta flag`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("samsung"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("route=v3"))
        assertTrue("verdict: $verdict", verdict.contains("beta=on "))
    }

    @Test
    fun `a v3 verdict builds surfaces from the published v3 status map`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        IosV3Status.publish(
            mapOf(
                "home" to IosV3SurfaceStatus(attached = true, reason = "attached", creations = 1),
                "keyguard" to IosV3SurfaceStatus(
                    attached = false,
                    reason = "no_battery_node",
                    creations = 0
                ),
                "shade" to IosV3SurfaceStatus(
                    attached = false,
                    reason = "unsupported_root",
                    creations = 0
                ),
                "qs" to IosV3SurfaceStatus(
                    attached = false,
                    reason = "shared_with_shade",
                    creations = 0
                )
            )
        )
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("samsung"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("route=v3"))
        assertTrue(
            "the v3 statuses must drive the surfaces field, not the v2 facts: $verdict",
            verdict.contains("surfaces=home:ok,keyguard:unmeasured,shade:failed,qs:na")
        )
    }

    @Test
    fun `a shared shade qs runtime reports v3SharedShadeQs true in the verdict`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        IosV3Status.sharedShadeQs = true
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("v3SharedShadeQs=true"))
    }

    @Test
    fun `distinct shade and qs report v3SharedShadeQs false`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        IosV3Status.sharedShadeQs = false
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("v3SharedShadeQs=false"))
    }

    @Test
    fun `shared row refusals map to na instead of a failure`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        IosV3Status.publish(
            mapOf(
                "home" to IosV3SurfaceStatus(attached = true, reason = "attached", creations = 1),
                "keyguard" to IosV3SurfaceStatus(attached = true, reason = "attached", creations = 1),
                "shade" to IosV3SurfaceStatus(false, "shared_with_qs", 0),
                "qs" to IosV3SurfaceStatus(false, "shared_row_proven", 0)
            )
        )
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue(
            "both shared-row refusals are expected: $verdict",
            verdict!!.contains("surfaces=home:ok,keyguard:ok,shade:na,qs:na")
        )
    }

    /** The final AOSP emulator's v3 surface facts: three attached surfaces and a QS refusal. */
    private fun publishEmulatorV3(
        proof: String = "ok",
        hideFailures: List<String> = emptyList()
    ) {
        val routes = mapOf(
            "battery" to "hold",
            "wifi" to "ignored_slots",
            "mobile" to "ignored_slots",
            "data" to "none"
        )
        fun attachedStatus(): IosV3SurfaceStatus = IosV3SurfaceStatus(
            attached = true,
            reason = "anchor_hidden",
            creations = 1,
            hideRoutes = routes,
            hideFailures = hideFailures,
            tintSource = "seed",
            proof = proof
        )
        IosV3Status.publish(
            mapOf(
                "home" to attachedStatus(),
                "keyguard" to attachedStatus(),
                "shade" to attachedStatus(),
                "qs" to IosV3SurfaceStatus(
                    attached = false,
                    reason = "no_battery_row",
                    creations = 0
                )
            )
        )
    }

    @Test
    fun `the v3 proof facts make the emulator dump works`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        publishEmulatorV3()
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)

        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue(
            "the v3 proof must drive the verdict: $verdict",
            verdict!!.contains("route=v3 beta=on v3SharedShadeQs=false device=works")
        )
        assertTrue(
            "surfaces: $verdict",
            verdict.contains("surfaces=home:ok,keyguard:ok,shade:ok,qs:na")
        )
        assertTrue("hide: $verdict", verdict.contains("hide=proven"))
        assertTrue(
            "pieces: $verdict",
            verdict.contains("pieces=wifi:ok,cell:ok,label:stock,battery:ok")
        )
        assertTrue("tint: $verdict", verdict.contains("tint=ok"))
        assertTrue("reason: $verdict", verdict.contains("reason=none"))
    }

    @Test
    fun `a pending v3 proof is pending and never works`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        publishEmulatorV3(proof = "pending:unmeasured")
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)

        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue(
            "an attached surface with a pending proof is pending, not ok: $verdict",
            verdict!!.contains("surfaces=home:pending,keyguard:pending,shade:pending,qs:na")
        )
        assertFalse("a pending proof must not read hide=proven: $verdict", verdict.contains("hide=proven"))
        assertFalse("a pending proof must not be works: $verdict", verdict.contains("device=works"))
    }

    @Test
    fun `a failed v3 proof is never works`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        publishEmulatorV3(proof = "failed:battery:hide_threw", hideFailures = listOf("battery:hide_threw"))
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)

        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertFalse("a failed v3 proof must not be works: $verdict", verdict!!.contains("device=works"))
        assertTrue("the hide must read failed: $verdict", verdict.contains("hide=failed"))
        assertTrue(
            "a failed proof must mark its surfaces failed even when attached: $verdict",
            verdict.contains("surfaces=home:failed,keyguard:failed,shade:failed,qs:na")
        )
    }

    @Test
    fun `a vendor fight hide names its own token and is broken`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        publishEmulatorV3(
            proof = "failed:hide:vendor_fight",
            hideFailures = listOf("hide:vendor_fight")
        )
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)

        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("the vendor fight is named: $verdict", verdict!!.contains("hide=vendor_fight"))
        assertTrue("the vendor fight is broken: $verdict", verdict.contains("device=broken"))
        assertTrue("the reason names the fight: $verdict", verdict.contains("reason=hide_vendor_fight"))

        // The surface formatter keeps the same token (SURFACE_HIDES).
        val surface = IosDiagFormat.surface(
            IosSurfaceLineFact(
                surface = "home", root = "View", attached = true, row = true,
                hide = "vendor_fight", reason = "none"
            )
        )
        assertTrue("the surface line keeps the token: $surface", surface.contains("hide=vendor_fight"))
    }

    @Test
    fun `the hide aggregate prefers vendor fight over failed and pending`() {
        val fight = IosV3SurfaceStatus(
            attached = true,
            reason = "attached",
            creations = 1,
            hideFailures = listOf("hide:vendor_fight"),
            proof = "pending:unmeasured"
        )
        assertEquals("vendor_fight", IosDiagBlock.v3Hide(listOf(fight)))
        // The engine folds the failures into the verdict, so a proof-only observation is a fight too.
        val proofOnly = IosV3SurfaceStatus(
            attached = true,
            reason = "attached",
            creations = 1,
            proof = "failed:hide:vendor_fight"
        )
        assertEquals("vendor_fight", IosDiagBlock.v3Hide(listOf(proofOnly)))
    }

    @Test
    fun `an ignored slot unavailable v3 hide is never works`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        publishEmulatorV3(
            proof = "failed:wifi:ignored_slots_unavailable",
            hideFailures = listOf("wifi:ignored_slots_unavailable")
        )
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)

        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertFalse(
            "ignored_slots_unavailable must not be works: $verdict",
            verdict!!.contains("device=works")
        )
        assertTrue("the hide must read failed: $verdict", verdict.contains("hide=failed"))
    }

    @Test
    fun `a battery hold that does not reach zero is never works`() {
        IosV3Status.active = true
        IosV3Status.beta = true
        publishEmulatorV3(
            proof = "failed:battery:not_zero",
            hideFailures = listOf("battery:not_zero")
        )
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)

        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("aosp"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertFalse(
            "a battery that did not reach 0x0 must not be works: $verdict",
            verdict!!.contains("device=works")
        )
        assertTrue("the hide must read failed: $verdict", verdict.contains("hide=failed"))
    }

    @Test
    fun `an inactive dump reports route none and beta off`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val module = IosDiagBlock.moduleLines(context, settings, surfaces(home()), rom("samsung"))

        val verdict = module.firstOrNull { it.startsWith("ios verdict:") }
        assertNotNull("a verdict line must be emitted: $module", verdict)
        assertTrue("verdict: $verdict", verdict!!.contains("beta=off "))
        assertTrue("verdict: $verdict", verdict.contains("route=none"))
        assertFalse("verdict: $verdict", verdict.contains("route=v3"))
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
    fun `iOS mode never requests an inventory hide for a core role while Duo does`() {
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
    fun `an iOS dump with hideOtherIcons cannot aggregate hide failed for a drawn core slot`() {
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

    /** An attached, laid-out home strip whose Wi-Fi child can be driven to DRAWN or HIDDEN. */
    private fun attachedHome(): Pair<Activity, Pair<FrameLayout, FakeWifiView>> {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val wifi = FakeWifiView(activity)
        root.addView(wifi, FrameLayout.LayoutParams(20, 20))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(40, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 100, 40)
        return activity to (root to wifi)
    }

    @Test
    fun `a recorded applied hide and a drawn proof are a vendor re-show with the recorded culprit`() {
        val (activity, pair) = attachedHome()
        val (root, _) = pair
        val fact = HideSlotFact(
            surface = "home",
            slot = "slot:wifi",
            mode = "gone",
            applied = true,
            reasserts = 2,
            culprit = "FakeStockImageView#4242",
            atMs = 1000L
        )

        val module = IosDiagBlock.moduleLines(
            activity,
            ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true),
            listOf(IosSurface("home", root)),
            rom("samsung"),
            hideFacts = listOf(fact)
        )

        val hide = module.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=wifi") }
        assertNotNull("a hide row must be emitted: $module", hide)
        assertTrue("a recorded applied hide is the view route: $hide", hide!!.contains("route=view"))
        assertTrue("a DRAWN proof stays failed/vendor_reshown: $hide", hide.contains("reason=vendor_reshown"))
        assertTrue("the recorded culprit is used: $hide", hide.contains("culprit=FakeStockImageView#4242"))
        assertTrue("the recorded re-assert count is used: $hide", hide.contains("reasserts=2"))
        val failed = module.firstOrNull { it.startsWith("hide failed slot=wifi") }
        assertNotNull("a separate failure line must be emitted: $module", failed)
        assertTrue("the failure line names the culprit: $failed",
            failed!!.contains("culprit=FakeStockImageView#4242"))
        assertTrue("the failure line carries the reason: $failed", failed.contains("reason=vendor_reshown"))
    }

    @Test
    fun `a recorded applied hide with a hidden proof is proven and takes the view route`() {
        val (activity, pair) = attachedHome()
        val (root, wifi) = pair
        wifi.alpha = 0f
        val fact = HideSlotFact("home", "slot:wifi", "gone", true, 1, "FakeIcon#7", 1000L)

        val module = IosDiagBlock.moduleLines(
            activity,
            ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true),
            listOf(IosSurface("home", root)),
            rom("samsung"),
            hideFacts = listOf(fact)
        )

        val hide = module.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=wifi") }
        assertNotNull("a hide row must be emitted: $module", hide)
        assertTrue("a hidden proof is proven: $hide", hide!!.contains("state=proven"))
        assertTrue("a recorded applied hide is the view route: $hide", hide.contains("route=view"))
        assertTrue("a proven hide has no failure reason: $hide", hide.contains("reason=none"))
        assertTrue("the recorded culprit is carried: $hide", hide.contains("culprit=FakeIcon#7"))
        assertTrue("no failure line for a proven hide: $module",
            module.none { it.startsWith("hide failed slot=wifi") })
    }

    /** An attached, laid-out home strip holding one airplane view, before its visibility is chosen. */
    private fun airplaneHome(): Pair<Activity, Pair<FrameLayout, FakeAirplaneView>> {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val airplane = FakeAirplaneView(activity)
        root.addView(airplane, FrameLayout.LayoutParams(47, 58))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(58, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 200, 58)
        return activity to (root to airplane)
    }

    @Test
    fun `a GONE airplane with an applied hide fact is proven and takes the view route`() {
        // hideOtherIcons opens the module section (the dump is gated on a real iOS/Duo hide request).
        val (activity, pair) = airplaneHome()
        val (root, airplane) = pair
        // The real dump has a laid-out box (47x58) left behind by a GONE + 0x0 hide; the inventory
        // still reports vis=8 for the same view the proof reads.
        airplane.visibility = View.GONE
        val fact = HideSlotFact("home", "slot:airplane", "gone", applied = true, reasserts = 0,
            culprit = "none", atMs = 1000L)

        val module = IosDiagBlock.moduleLines(
            activity,
            ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true),
            listOf(IosSurface("home", root)),
            rom("samsung"),
            hideFacts = listOf(fact)
        )

        val hide = module.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=airplane") }
        assertNotNull("a hide row must be emitted: $module", hide)
        assertTrue("a GONE view is proven, never stock: $hide", hide!!.contains("state=proven"))
        assertTrue("an applied hide fact is the view route: $hide", hide.contains("route=view"))
    }

    @Test
    fun `a visible airplane with no hide fact is stock with no route`() {
        val (activity, pair) = airplaneHome()
        val (root, _) = pair

        val module = IosDiagBlock.moduleLines(
            activity,
            ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true),
            listOf(IosSurface("home", root)),
            rom("samsung")
        )

        val hide = module.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=airplane") }
        assertNotNull("a hide row must be emitted: $module", hide)
        assertTrue("a drawn airplane is stock: $hide", hide!!.contains("state=stock"))
        assertTrue("with no applied hide there is no route: $hide", hide.contains("route=none"))
    }

    @Test
    fun `a recorded applied hide plus the blacklist is the both route`() {        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "wifi")
        val (activity, pair) = attachedHome()
        val (root, wifi) = pair
        wifi.alpha = 0f
        val fact = HideSlotFact("home", "slot:wifi", "gone", true, 0, "none", 1000L)

        val module = IosDiagBlock.moduleLines(
            activity,
            ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true),
            listOf(IosSurface("home", root)),
            rom("samsung"),
            hideFacts = listOf(fact)
        )

        val hide = module.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=wifi") }
        assertNotNull("a hide row must be emitted: $module", hide)
        assertTrue("recorded applied + blacklist is both: $hide", hide!!.contains("route=both"))
    }

    @Test
    fun `surface registry lines name both owners and follow the current generation`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val root = home()
        val shade = FrameLayout(context)
        val hook = SurfaceSnapshot(StatusSurface.HOME, 2, live = true, root = root, hasElement = false)
        val host = SurfaceSnapshot(
            StatusSurface.SHADE_HEADER, 4, live = true, root = shade, hasElement = true
        )

        val first = IosDiagBlock.moduleLines(
            context, settings, surfaces(root), rom("samsung"),
            hookSurfaces = listOf(hook), hostSurfaces = listOf(host)
        )
        val hookLine = first.firstOrNull { it.contains("owner=hook surface=home") }
        val hostLine = first.firstOrNull { it.contains("owner=host surface=shade") }
        assertNotNull("a hook registry line must be emitted: $first", hookLine)
        assertNotNull("a host registry line must be emitted: $first", hostLine)
        assertTrue("hook line: $hookLine", hookLine!!.contains("generation=2"))
        assertTrue("hook line: $hookLine", hookLine.contains("live=yes element=no"))
        assertTrue("host line: $hostLine", hostLine!!.contains("generation=4"))
        assertTrue("host line: $hostLine", hostLine.contains("element=yes"))

        // A later generation updates the same line in place: the dump is a snapshot, one per owner/surface.
        val laterHook = SurfaceSnapshot(
            StatusSurface.HOME, 9, live = false, root = root, hasElement = false
        )
        val second = IosDiagBlock.moduleLines(
            context, settings, surfaces(root), rom("samsung"),
            hookSurfaces = listOf(laterHook), hostSurfaces = listOf(host)
        )
        val registryLines = second.filter { it.startsWith("ios surface registry:") }
        assertEquals("one line per owner/surface: $registryLines", 2, registryLines.size)
        assertTrue("the current generation is reported: $registryLines",
            registryLines.any { it.contains("owner=hook surface=home generation=9 live=no") })
        assertFalse("the stale first generation must not survive: $registryLines",
            registryLines.any { it.contains("owner=hook surface=home generation=2") })
    }

    @Test
    fun `a hidden stock slot is never a blank`() {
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
        assertTrue("the v3 route owns no blanks: $verdict", verdict!!.contains("blanks=none"))
        assertFalse("a hidden stock slot must not become a blank: $verdict", verdict.contains("blanks=wifi"))
    }

    @Test
    fun `a second dump reports the new tint after the bar colour changes`() {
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
        assertNotNull("the second dump must report a tint: $second", secondTint)
        assertTrue(
            "the second dump must report the current colour, not the first observation: $secondTint",
            secondTint!!.contains("color=WHITE")
        )
        assertFalse(
            "the stale first observation must not survive: $secondTint",
            secondTint.contains("color=BLACK")
        )
    }

    @Test
    fun `a placeholder none is replaced by the first real seed or callback`() {
        BarTint.reset()
        BarTint.setClockForTest { 1000L }
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val root = FrameLayout(context)
        val owner = View(context)
        root.addView(owner)

        val first = IosDiagBlock.moduleLines(
            context,
            settings,
            listOf(IosSurface("home", root)),
            rom("samsung")
        )
        val firstTint = first.firstOrNull { it.startsWith("ios tint:") && it.contains("surface=home") }
        assertNotNull("a placeholder tint line must be emitted: $first", firstTint)
        assertTrue("with no callback the line is the none placeholder: $firstTint",
            firstTint!!.contains("color=none"))

        val observation = BarTint.observationOf(
            arrayOf(emptyList<Any>(), 0.9f, DuoMapping.BLACK),
            "onDarkChanged"
        )
        assertTrue(BarTint.update(DuoMapping.BLACK, owner, 1000L, observation))

        val second = IosDiagBlock.moduleLines(
            context,
            settings,
            listOf(IosSurface("home", root)),
            rom("samsung")
        )
        val secondTint = second.firstOrNull { it.startsWith("ios tint:") && it.contains("surface=home") }
        assertNotNull("the second dump must still carry the tint line: $second", secondTint)
        assertTrue("the first real callback replaces the placeholder: $secondTint",
            secondTint!!.contains("color=BLACK"))
        assertTrue("the real source is reported: $secondTint", secondTint.contains("source=onDarkChanged"))
        assertFalse("the placeholder must not survive a real fact: $secondTint",
            secondTint.contains("color=none"))
    }

    @Test
    fun `a second dump updates the hide state`() {
        val (activity, pair) = attachedHome()
        val (root, wifi) = pair
        val settings = ModuleSettings.DEFAULT.copy(iosMode = false, hideOtherIcons = true)

        wifi.alpha = 1f
        val first = IosDiagBlock.moduleLines(
            activity, settings, listOf(IosSurface("home", root)), rom("samsung")
        )
        val firstHide = first.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=wifi") }
        assertNotNull("a hide row must be emitted: $first", firstHide)
        // A drawn slot with a requested hide is the `stock` state with the vendor re-show reason.
        assertTrue("a drawn requested slot is stock: $firstHide", firstHide!!.contains("state=stock"))
        assertTrue("the drawn slot names the vendor re-show: $firstHide",
            firstHide.contains("reason=vendor_reshown"))

        // Hiding the stock view makes the live proof HIDDEN, so the same line must update.
        wifi.alpha = 0f
        val second = IosDiagBlock.moduleLines(
            activity, settings, listOf(IosSurface("home", root)), rom("samsung")
        )
        val secondHide = second.firstOrNull { it.startsWith("ios hide:") && it.contains("slot=wifi") }
        assertNotNull("the hide row must survive: $second", secondHide)
        assertTrue("the second dump reports the current hide state: $secondHide",
            secondHide!!.contains("state=proven"))
        assertFalse("the stale drawn state must not survive: $secondHide",
            secondHide.contains("state=stock"))
    }

    @Test
    fun `a second dump updates the slot inventory vis after hiding`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        activity.setContentView(root)
        val wifi = FakeWifiView(activity)
        root.addView(wifi, FrameLayout.LayoutParams(20, 20))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(40, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 100, 40)
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val surface = listOf(IosSurface("home", root))

        val first = IosDiagBlock.readersLines(activity, settings, surface, rom("samsung"))
        val firstWifi = first.firstOrNull {
            it.startsWith("ios slot inventory:") && it.contains("slot=wifi")
        }
        assertNotNull("a wifi inventory line must be emitted: $first", firstWifi)
        assertTrue("a visible slot is vis=0: $firstWifi", firstWifi!!.contains("vis=0"))

        wifi.visibility = View.GONE
        val second = IosDiagBlock.readersLines(activity, settings, surface, rom("samsung"))
        val secondWifi = second.firstOrNull {
            it.startsWith("ios slot inventory:") && it.contains("slot=wifi")
        }
        assertNotNull("the inventory line must survive: $second", secondWifi)
        assertTrue("the second dump reports the current visibility: $secondWifi",
            secondWifi!!.contains("vis=8"))
        assertFalse("the stale visibility must not survive: $secondWifi", secondWifi.contains("vis=0"))
    }

    @Test
    fun `a second dump updates the surface roots and registry after adoption`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        activity.setContentView(container)
        val home = FrameLayout(activity)
        home.addView(FakeWifiView(activity), FrameLayout.LayoutParams(20, 20))
        container.addView(home, FrameLayout.LayoutParams(50, 40))
        val keyguard = FrameLayout(activity)
        keyguard.addView(FakeWifiView(activity), FrameLayout.LayoutParams(20, 20))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 200, 80)

        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val before = IosDiagBlock.moduleLines(
            activity,
            settings,
            listOf(IosSurface("home", home)),
            rom("samsung"),
            hookSurfaces = listOf(
                SurfaceSnapshot(StatusSurface.QS, 1, live = false, root = null, hasElement = false)
            )
        )
        assertTrue(
            "keyguard must be missing before adoption: $before",
            before.any { it == "ios surface roots: home=attached keyguard=missing shade=missing " +
                "header=missing qs=missing" }
        )
        assertTrue(
            "the QS registry is not live before adoption: $before",
            before.any {
                it.startsWith("ios surface registry:") && it.contains("surface=qs") &&
                    it.contains("generation=1 live=no")
            }
        )
        assertFalse(
            "no keyguard root line before adoption: $before",
            before.any { it.startsWith("ios surface root:") && it.contains("surface=keyguard") }
        )

        // Adopt the keyguard root and a live QS registry at generation 2.
        container.addView(keyguard, FrameLayout.LayoutParams(50, 40))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 200, 80)

        val after = IosDiagBlock.moduleLines(
            activity,
            settings,
            listOf(IosSurface("home", home), IosSurface("keyguard", keyguard)),
            rom("samsung"),
            hookSurfaces = listOf(
                SurfaceSnapshot(StatusSurface.QS, 2, live = true, root = keyguard, hasElement = true)
            )
        )
        assertTrue(
            "the roots summary must report the adopted keyguard: $after",
            after.any { it == "ios surface roots: home=attached keyguard=attached shade=missing " +
                "header=missing qs=missing" }
        )
        assertTrue(
            "the keyguard root line must appear after adoption: $after",
            after.any {
                it.startsWith("ios surface root:") && it.contains("surface=keyguard") &&
                    it.contains("state=attached")
            }
        )
        assertTrue(
            "the registry must follow the current generation: $after",
            after.any {
                it.startsWith("ios surface registry:") && it.contains("surface=qs") &&
                    it.contains("generation=2 live=yes")
            }
        )
        assertFalse(
            "the stale registry generation must not survive: $after",
            after.any {
                it.startsWith("ios surface registry:") && it.contains("surface=qs") &&
                    it.contains("generation=1")
            }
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
