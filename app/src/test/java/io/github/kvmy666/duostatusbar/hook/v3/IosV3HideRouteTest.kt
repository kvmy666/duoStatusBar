package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The v3 per-surface hide route (`.pm/out-r28/attach-points.md` §4 hide matrix, §7 cross-hide,
 * §10 `hideRoute`; `.pm/R28-report.md` Q3/Q9 and "What the v3 engine must implement").
 *
 * The class names below are the measured SHAPE tokens only: classic `BatteryMeterView` (u1202
 * diagnostics-dump.txt:120), Compose `ComposeView`, ColorOS `SignalClusterView`, the icon container
 * `StatusIconContainer`, and `ModernStatusBarWifiView`/`ModernStatusBarMobileView`. No test claims a
 * device behaviour beyond the route rules in AGENTS.md C6/C7/C9/M17.
 */
/** Lets a synthetic id answer with a production entry name under Robolectric. */
@Suppress("DEPRECATION")
private class HideRouteNamedResources(base: Resources, private val names: Map<Int, String>) :
    Resources(base.assets, base.displayMetrics, base.configuration) {
    override fun getResourceEntryName(id: Int): String = names[id] ?: super.getResourceEntryName(id)
}

/** A view context whose [Resources] answer the names above, so `view.resources` sees them. */
private class HideRouteFixedResourcesContext(base: Context, private val fixed: Resources) :
    ContextWrapper(base) {
    override fun getResources(): Resources = fixed
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3HideRouteTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class BatteryMeterView(context: Context) : View(context)
    private class StatBatteryMeterView(context: Context) : View(context)
    private class ComposeView(context: Context) : FrameLayout(context)
    private class SignalClusterView(context: Context) : FrameLayout(context)
    private class StatusIconContainer(context: Context) : FrameLayout(context)
    private class ModernStatusBarWifiView(context: Context) : FrameLayout(context)
    private class ModernStatusBarMobileView(context: Context) : View(context)
    private class SingleBindableStatusBarComposeIconView(context: Context) : View(context)
    private class AirplaneModeView(context: Context) : View(context)
    private class MobileTypeView(context: Context) : ImageView(context)

    private fun <T : View> laid(view: T, width: Int = 8, height: Int = 8): T {
        view.layout(0, 0, width, height)
        return view
    }

    private fun root(): LinearLayout = LinearLayout(context)

    private fun batteryNode(
        view: View,
        kind: IosV3BatteryKind = IosV3BatteryKind.CLASSIC,
        row: android.view.ViewGroup = root()
    ) = IosV3BatteryNode(view, kind, row, "battery", "test", true)

    private fun route(
        surface: IosV3Surface = IosV3Surface.HOME,
        root: View = root(),
        piece: String,
        battery: IosV3BatteryNode? = null,
        blacklistProven: Boolean = false
    ) = IosV3HideRouter.route(surface, root, piece, battery, blacklistProven)

    @Test
    fun `classic battery leaf is hidden with GONE and restored`() {
        // R28 Q6/attach-points §4: classic BatteryMeterView is the hide unit; u1202:120 measures it.
        val battery = laid(BatteryMeterView(context))
        val decision = route(piece = "battery", battery = batteryNode(battery, IosV3BatteryKind.CLASSIC))
        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertTrue(decision.proven)
        assertEquals(listOf<View>(battery), decision.nodes)

        val hider = IosV3ViewHider()
        val outcome = hider.hide(decision)
        assertEquals(View.GONE, battery.visibility)
        assertEquals(listOf<View>(battery), outcome.hidden)
        assertTrue(outcome.failures.isEmpty())
        assertEquals(1, hider.hiddenCount())

        hider.restoreAll()
        assertEquals(View.VISIBLE, battery.visibility)
        assertEquals(0, hider.hiddenCount())
    }

    @Test
    fun `compose battery is hidden as one unit`() {
        // R28 Q6/Q7: AOSP/Pixel/Samsung 9 anonymous Compose battery is one hide unit, never its children.
        val battery = laid(ComposeView(context))
        val decision = route(piece = "battery", battery = batteryNode(battery, IosV3BatteryKind.COMPOSE))
        assertEquals(IosV3HideRouteKind.COMPOSE, decision.kind)
        assertEquals(listOf<View>(battery), decision.nodes)

        val hider = IosV3ViewHider()
        hider.hide(decision)
        assertEquals(View.GONE, battery.visibility)
    }

    @Test
    fun `wifi and mobile leaves inside a shared cluster are hidden but the cluster is not`() {
        // attach-points §4 ColorOS legacy / §7: hide PhoneState.mMobileGroup and wifi_combo, never the cluster.
        val cluster = laid(SignalClusterView(context), 40, 20)
        val wifi = laid(ModernStatusBarWifiView(context))
        val mobile = laid(ModernStatusBarMobileView(context))
        cluster.addView(wifi)
        cluster.addView(mobile)
        val root = root().apply { addView(cluster) }

        val wifiDecision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.VIEW, wifiDecision.kind)
        assertEquals(listOf<View>(wifi), wifiDecision.nodes)
        val hider = IosV3ViewHider()
        hider.hide(wifiDecision)
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.VISIBLE, cluster.visibility)

        val mobileDecision = route(root = root, piece = "mobile")
        assertEquals(listOf<View>(mobile), mobileDecision.nodes)
        hider.hide(mobileDecision)
        assertEquals(View.GONE, mobile.visibility)
        assertEquals(View.VISIBLE, cluster.visibility)
    }

    @Test
    fun `a shared cluster is never the hide node`() {
        // AGENTS C9 and attach-points §7: hiding the container would take airplane with it.
        val cluster = laid(SignalClusterView(context), 40, 20)
        assertTrue(IosV3HideRouter.isSharedCluster(cluster))
        val root = root().apply { addView(cluster) }
        val decision = route(root = root, piece = "wifi")
        assertFalse(decision.nodes.contains(cluster))
        assertTrue(IosV3HideRouter.isIconContainer(StatusIconContainer(context)))
    }

    @Test
    fun `airplane always stays stock`() {
        // R28 Q9 / attach-points §4,§7: iOS keeps the system airplane; the router must never add it.
        val airplane = laid(AirplaneModeView(context))
        val root = root().apply { addView(airplane) }
        val decision = route(root = root, piece = "airplane", blacklistProven = true)
        assertEquals(IosV3HideRouteKind.NONE, decision.kind)
        assertEquals("ios_airplane_stock", decision.reason)
        assertTrue(decision.nodes.isEmpty())

        IosV3ViewHider().hide(decision)
        assertEquals(View.VISIBLE, airplane.visibility)
    }

    @Test
    fun `GONE INVISIBLE and 0x0 stubs are never hidden`() {
        // AGENTS C6; u1202:120 classic battery is 0x0 vis=8 on a Compose surface. A GONE/INVISIBLE/0x0
        // node is a dead stub, not the visible leaf.
        val gone = ModernStatusBarWifiView(context).apply { visibility = View.GONE }
        val invisible = ModernStatusBarWifiView(context).apply { visibility = View.INVISIBLE }
        val zero = ModernStatusBarWifiView(context).apply { visibility = View.VISIBLE }
        for (stub in listOf(gone, invisible, zero)) {
            val root = root().apply { addView(stub) }
            val decision = route(root = root, piece = "wifi")
            assertEquals(IosV3HideRouteKind.NONE, decision.kind)
            assertEquals("no_visible_node", decision.reason)
            assertTrue(decision.nodes.isEmpty())
            // An absent piece is not a failure: nothing is drawn, so the slot is proven absent.
            assertTrue(decision.proven)
        }
    }

    @Test
    fun `an absent data label on a wifi root is not a failure`() {
        // AOSP 17 renders no separate `data` leaf; the strict proof must not fail every attach on it.
        val wifi = laid(ModernStatusBarWifiView(context))
        val root = root().apply { addView(wifi) }
        val decision = route(root = root, piece = "data")
        assertEquals(IosV3HideRouteKind.NONE, decision.kind)
        assertEquals("no_visible_node", decision.reason)
        assertTrue("absence is not a hide failure", decision.proven)
        assertTrue(decision.nodes.isEmpty())

        val outcome = IosV3ViewHider().hide(decision)
        assertTrue("an absent piece must not add a failure: ${outcome.failures}", outcome.failures.isEmpty())
    }

    @Test
    fun `a genuine none refusal still fails`() {
        // Only `no_visible_node` means absent; any other NONE reason is a real refusal and must fail.
        val forced = IosV3HideDecision(
            surface = IosV3Surface.HOME,
            piece = "wifi",
            kind = IosV3HideRouteKind.NONE,
            nodes = emptyList(),
            reason = "capability_refused",
            proven = false
        )
        val outcome = IosV3ViewHider().hide(forced)
        assertTrue(
            "a genuine refusal must stay a failure: ${outcome.failures}",
            outcome.failures.contains("wifi:capability_refused")
        )
    }

    @Test
    fun `a horizontally unmeasured stub is never returned or hidden`() {
        // Regression: `width > 0 || height > 0` let a 0x10 stub pass. A visible leaf needs both axes.
        val stub = laid(ModernStatusBarWifiView(context), 0, 10)
        val root = root().apply { addView(stub) }
        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.NONE, decision.kind)
        assertTrue(decision.nodes.isEmpty())

        val forced = IosV3HideDecision(
            surface = IosV3Surface.HOME,
            piece = "wifi",
            kind = IosV3HideRouteKind.VIEW,
            nodes = listOf(stub),
            reason = "test",
            proven = true
        )
        val outcome = IosV3ViewHider().hide(forced)
        assertTrue(outcome.hidden.isEmpty())
        assertTrue("a 0x10 view is a zero stub: ${outcome.failures}", outcome.failures.any { it.contains("zero_stub") })
        assertEquals(View.VISIBLE, stub.visibility)
    }

    @Test
    fun `a generic wrapper with a wifi id and a visible child is not a leaf`() {
        // Regression: a FrameLayout id/tag=wifi that only wraps its child must not be hidden as the leaf.
        val wrapper = FrameLayout(context).apply { tag = "wifi" }
        val child = laid(View(context))
        wrapper.addView(child)
        laid(wrapper, 20, 20)
        val root = root().apply { addView(wrapper) }

        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.NONE, decision.kind)
        assertTrue(decision.nodes.isEmpty())
    }

    @Test
    fun `a leaf under a GONE parent is not returned`() {
        // Regression: ancestor visibility was ignored, so a leaf under a hidden parent was still hidden.
        val parent = FrameLayout(context).apply { visibility = View.GONE }
        val wifi = laid(ModernStatusBarWifiView(context))
        parent.addView(wifi)
        val root = root().apply { addView(parent) }

        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.NONE, decision.kind)
        assertTrue(decision.nodes.isEmpty())
    }

    @Test
    fun `a measured modern wifi view with children is still the leaf`() {
        // A real ModernStatusBarWifiView is a ViewGroup; its class name marks it as the leaf.
        val wifi = laid(ModernStatusBarWifiView(context), 20, 20)
        wifi.addView(laid(View(context), 4, 4))
        val root = root().apply { addView(wifi) }

        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertEquals(listOf<View>(wifi), decision.nodes)
    }

    @Test
    fun `a 0x10 node is refused by the hider`() {
        // Regression: the refusal used `&&`, so a view measured on one axis only was hidden.
        val stub = laid(ModernStatusBarWifiView(context), 0, 10)
        val forced = IosV3HideDecision(
            surface = IosV3Surface.HOME,
            piece = "wifi",
            kind = IosV3HideRouteKind.VIEW,
            nodes = listOf(stub),
            reason = "test",
            proven = true
        )
        val outcome = IosV3ViewHider().hide(forced)
        assertTrue(outcome.hidden.isEmpty())
        assertTrue("a 0x10 view is a zero stub: ${outcome.failures}", outcome.failures.any { it.contains("zero_stub") })
        assertEquals(View.VISIBLE, stub.visibility)
    }

    @Test
    fun `a container is refused as a battery leaf and by the hider`() {
        // AGENTS C7 and attach-points §4: a *Container is not the battery leaf; GONE on it would take icons.
        val container = laid(StatusIconContainer(context), 20, 20)
        val decision = route(piece = "battery", battery = batteryNode(container, IosV3BatteryKind.CLASSIC))
        assertEquals(IosV3HideRouteKind.NONE, decision.kind)
        assertEquals("no_visible_node", decision.reason)

        val forced = IosV3HideDecision(
            surface = IosV3Surface.HOME,
            piece = "battery",
            kind = IosV3HideRouteKind.VIEW,
            nodes = listOf(container),
            reason = "test",
            proven = true
        )
        val outcome = IosV3ViewHider().hide(forced)
        assertTrue(outcome.hidden.isEmpty())
        assertTrue(outcome.failures.isNotEmpty())
        assertEquals(View.VISIBLE, container.visibility)
    }

    @Test
    fun `multiple visible mobile leaves are all hidden`() {
        // attach-points §4: mobile hides every subId; a per-subId view is one leaf each.
        val first = laid(ModernStatusBarMobileView(context))
        val second = laid(ModernStatusBarMobileView(context))
        val root = root().apply {
            addView(first)
            addView(second)
        }
        val decision = route(root = root, piece = "mobile")
        assertEquals(2, decision.nodes.size)
        IosV3ViewHider().hide(decision)
        assertEquals(View.GONE, first.visibility)
        assertEquals(View.GONE, second.visibility)
    }

    @Test
    fun `a visible stacked mobile compose icon hides as one compose unit`() {
        // R28 Q6/attach-points §8: SingleBindableStatusBarComposeIconView is the dual-SIM stack, one unit.
        val stack = laid(SingleBindableStatusBarComposeIconView(context))
        val root = root().apply { addView(stack) }
        val decision = route(root = root, piece = "mobile")
        assertEquals(IosV3HideRouteKind.COMPOSE, decision.kind)
        assertEquals(listOf<View>(stack), decision.nodes)
    }

    @Test
    fun `data label leaf is hidden on its own`() {
        // attach-points §4: the data label is a leaf view separate from the mobile cluster.
        val label = laid(MobileTypeView(context)).apply { tag = "mobile_type" }
        val root = root().apply { addView(label) }
        val decision = route(root = root, piece = "data")
        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertEquals(listOf<View>(label), decision.nodes)
        IosV3ViewHider().hide(decision)
        assertEquals(View.GONE, label.visibility)
    }

    @Test
    fun `reassert only re-hides a node the vendor re-showed`() {
        // attach-points §10 SurfaceLifecycle: re-append/re-hide only on vendor reshow; no polling here.
        val wifi = laid(ModernStatusBarWifiView(context))
        val root = root().apply { addView(wifi) }
        val hider = IosV3ViewHider()
        hider.hide(route(root = root, piece = "wifi"))
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(0, hider.reassertIfNeeded())

        wifi.visibility = View.VISIBLE
        assertEquals(1, hider.reassertIfNeeded())
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(1, hider.reasserts())
        assertEquals(0, hider.reassertIfNeeded())
    }

    @Test
    fun `blacklist is only a complement when proven and never replaces a visible node`() {
        // attach-points §4 PM rule: blacklist only when proven on every surface; a visible node wins.
        val empty = root()
        assertEquals("no_visible_node", route(root = empty, piece = "wifi").reason)
        val complement = route(root = empty, piece = "wifi", blacklistProven = true)
        assertEquals(IosV3HideRouteKind.BLACKLIST, complement.kind)
        assertEquals("blacklist_complement", complement.reason)
        assertTrue(complement.proven)
        assertTrue(complement.nodes.isEmpty())

        val wifi = laid(ModernStatusBarWifiView(context))
        val withNode = root().apply { addView(wifi) }
        val visibleWins = route(root = withNode, piece = "wifi", blacklistProven = true)
        assertEquals(IosV3HideRouteKind.VIEW, visibleWins.kind)
        assertSame(wifi, visibleWins.nodes.single())
    }

    @Test
    fun `an id only battery is attach found and hide routed`() {
        // Regression: the attach finder accepted `FrameLayout id=battery` but the router's narrower
        // name test rejected it, leaving the stock battery visible.
        val id = 0x7f0f00b1
        val resources = HideRouteNamedResources(context.resources, mapOf(id to "battery"))
        val fixed = HideRouteFixedResourcesContext(context, resources)
        val row = LinearLayout(fixed)
        val battery = FrameLayout(fixed).apply { setId(id) }
        row.addView(battery)
        laid(row, 200, 58)
        laid(battery)

        val found = IosV3BatteryFinder.find(IosV3Surface.HOME, row) as IosV3FindResult.Found
        assertEquals(IosV3BatteryKind.CLASSIC, found.node.kind)
        assertEquals(battery, found.node.view)

        val decision = route(
            root = row,
            piece = "battery",
            battery = batteryNode(battery, IosV3BatteryKind.CLASSIC, row)
        )
        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertEquals(listOf<View>(battery), decision.nodes)

        val outcome = IosV3ViewHider().hide(decision)
        assertEquals(View.GONE, battery.visibility)
        assertTrue("the id-only battery must hide cleanly: ${outcome.failures}", outcome.failures.isEmpty())
    }

    @Test
    fun `a vendor already hidden node is not a failure and is not re-hidden`() {
        // The vendor set it GONE before us: that is the desired state, not a `not_visible` failure.
        val wifi = laid(ModernStatusBarWifiView(context)).apply { visibility = View.GONE }
        val forced = IosV3HideDecision(
            surface = IosV3Surface.HOME,
            piece = "wifi",
            kind = IosV3HideRouteKind.VIEW,
            nodes = listOf(wifi),
            reason = "test",
            proven = true
        )
        val hider = IosV3ViewHider()
        val outcome = hider.hide(forced)

        assertTrue("already hidden must not fail: ${outcome.failures}", outcome.failures.isEmpty())
        assertTrue("already hidden must not be re-hidden: ${outcome.hidden}", outcome.hidden.isEmpty())
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(0, hider.hiddenCount())
    }

    @Test
    fun `structural hide is allowed only for a node with battery evidence`() {
        // A hidden battery stub beside the visible sibling validates the structural node.
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val stub = BatteryMeterView(context).apply { visibility = View.GONE }
        val trailing = View(context)
        row.addView(icons)
        row.addView(stub)
        row.addView(trailing)
        laid(row, 200, 60)
        laid(icons, 40, 40)
        laid(trailing)

        val decision = route(
            piece = "battery",
            battery = batteryNode(trailing, IosV3BatteryKind.STRUCTURAL, row)
        )
        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertEquals(listOf<View>(trailing), decision.nodes)
        IosV3ViewHider().hide(decision)
        assertEquals(View.GONE, trailing.visibility)

        // The same position held by a clock text has no battery evidence and is never hidden.
        val clockRow = LinearLayout(context)
        val clockIcons = StatusIconContainer(context)
        val clock = TextView(context)
        clockRow.addView(clockIcons)
        clockRow.addView(clock)
        laid(clockRow, 200, 60)
        laid(clock, 80, 20)
        val clockDecision = route(
            piece = "battery",
            battery = batteryNode(clock, IosV3BatteryKind.STRUCTURAL, clockRow)
        )
        assertEquals(IosV3HideRouteKind.NONE, clockDecision.kind)
        assertEquals("no_visible_node", clockDecision.reason)
        assertEquals(View.VISIBLE, clock.visibility)
    }
}
