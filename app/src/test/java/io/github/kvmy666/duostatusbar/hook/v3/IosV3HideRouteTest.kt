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
import io.github.kvmy666.duostatusbar.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    private class BlockableLinearLayout(context: Context) : LinearLayout(context)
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
    fun `classic battery leaf is held at zero and restored`() {
        // R31b fix 2: the held subtree is pinned to 0x0 by the measure gate and is INVISIBLE (never
        // GONE); the node's layout params are never rewritten. Writing 0 is MATCH_CONSTRAINT in a
        // ConstraintLayout, which is exactly the phone-r31 hold failure.
        val battery = laid(BatteryMeterView(context)).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        val decision = route(piece = "battery", battery = batteryNode(battery, IosV3BatteryKind.CLASSIC))
        assertEquals(IosV3HideRouteKind.HOLD, decision.kind)
        assertTrue(decision.proven)
        assertEquals(listOf<View>(battery), decision.nodes)

        val hider = IosV3ViewHider()
        val outcome = hider.hide(decision)
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the hold must not rewrite width", 64, battery.layoutParams.width)
        assertEquals("the hold must not rewrite height", 53, battery.layoutParams.height)
        assertEquals(listOf<View>(battery), outcome.hidden)
        assertTrue(outcome.failures.isEmpty())

        hider.restoreAll()
        assertEquals(View.VISIBLE, battery.visibility)
        assertEquals(64, battery.layoutParams.width)
        assertEquals(53, battery.layoutParams.height)
    }

    // R31 review fix 1: one engine's hider must not clear the process-global draw gate and release the
    // suppression of another surface's held battery.
    @Test
    fun `restoring one hider keeps another surface battery draw gated`() {
        IosV3DrawGate.clear()
        val holdA = IosV3BatteryHold()
        val holdB = IosV3BatteryHold()
        val hiderA = IosV3ViewHider(batteryHold = holdA)
        val hiderB = IosV3ViewHider(batteryHold = holdB)
        val batteryA = laid(ComposeView(context)).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        val childA = laid(ImageView(context)).apply {
            layoutParams = LinearLayout.LayoutParams(20, 20)
        }
        batteryA.addView(childA)
        val batteryB = laid(ComposeView(context)).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
        val childB = laid(ImageView(context)).apply {
            layoutParams = LinearLayout.LayoutParams(20, 20)
        }
        batteryB.addView(childB)

        holdA.hold(batteryA)
        holdB.hold(batteryB)
        assertTrue(IosV3DrawGate.shouldSkip(batteryA))
        assertTrue(IosV3DrawGate.shouldSkip(childA))
        assertTrue(IosV3DrawGate.shouldSkip(batteryB))
        assertTrue(IosV3DrawGate.shouldSkip(childB))

        hiderA.restoreAll()

        assertFalse("engine A's released node is no longer gated", IosV3DrawGate.shouldSkip(batteryA))
        assertFalse("engine A's released child is no longer gated", IosV3DrawGate.shouldSkip(childA))
        assertTrue("engine B's held battery stays gated", IosV3DrawGate.shouldSkip(batteryB))
        assertTrue("engine B's held child stays gated", IosV3DrawGate.shouldSkip(childB))
        assertTrue("engine B's battery stays held", holdB.heldCount() == 1)

        hiderB.restoreAll()
        assertFalse(IosV3DrawGate.shouldSkip(batteryB))
        IosV3DrawGate.clear()
    }

    @Test
    fun `compose battery is held as one unit`() {
        // R28 Q6/Q7 + R30 fix 2: the Compose battery host is one unit and is held at 0x0.
        val battery = laid(ComposeView(context)).apply {
            layoutParams = LinearLayout.LayoutParams(80, 34)
        }
        val decision = route(piece = "battery", battery = batteryNode(battery, IosV3BatteryKind.COMPOSE))
        assertEquals(IosV3HideRouteKind.HOLD, decision.kind)
        assertEquals(listOf<View>(battery), decision.nodes)

        val hider = IosV3ViewHider()
        hider.hide(decision)
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the Compose host keeps its params", 80, battery.layoutParams.width)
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
            // R31i: a hidden row has no visible node, so this is pending, never proof of absence.
            assertFalse(decision.proven)
            val outcome = IosV3ViewHider().hide(decision)
            assertTrue("a pending no_visible_node is not a failure: ${outcome.failures}", outcome.failures.isEmpty())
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
        assertFalse("R31i: an unseen node is pending, not proof", decision.proven)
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
    fun `row hide current check scans the row only once`() {
        // R34 A3: rowHideIsCurrent used to walk up to 512 nodes and reflect a slot per node on every
        // layout pass. The first pass scans; the steady state reads only the cached leaves.
        val container = IgnoringStatusIconContainer(context)
        val wifi = IgnoredSlotWifiView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = IgnoredSlotMobileView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val row = root().apply { addView(container) }

        val hider = IosV3ViewHider()
        val proof = hider.hideRowSlots(IosV3Surface.HOME, row)
        assertTrue("the row slots apply: ${proof.reason}", proof.applied)
        assertTrue(hider.rowHideIsCurrent(IosV3Surface.HOME, row))

        hider.resetRowScanCountersForTest()
        val warmReflectionScans = IosV3IgnoredSlots.reflectionScanCountForTest()
        repeat(50) { assertTrue(hider.rowHideIsCurrent(IosV3Surface.HOME, row)) }

        assertEquals("an unchanged row is never rescanned", 0, hider.rowHideScanCountForTest())
        assertEquals(
            "the steady check does no per-node reflection",
            0,
            hider.rowHideReflectionCountForTest()
        )
        assertEquals(
            "no new class reflection scan either",
            warmReflectionScans,
            IosV3IgnoredSlots.reflectionScanCountForTest()
        )
    }

    @Test
    fun `a vendor re-show of a cached row leaf is detected and re-hidden`() {
        val container = IgnoringStatusIconContainer(context)
        val wifi = IgnoredSlotWifiView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = IgnoredSlotMobileView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val row = root().apply { addView(container) }

        val hider = IosV3ViewHider()
        assertTrue(hider.hideRowSlots(IosV3Surface.HOME, row).applied)
        assertTrue(hider.rowHideIsCurrent(IosV3Surface.HOME, row))

        // The vendor re-shows the same cached leaf without a child-count change.
        wifi.visibility = View.VISIBLE
        assertFalse("the cached leaf check sees the re-show", hider.rowHideIsCurrent(IosV3Surface.HOME, row))

        assertTrue("the existing hide path re-applies", hider.hideRowSlots(IosV3Surface.HOME, row).applied)
        assertEquals(View.GONE, wifi.visibility)
        assertTrue(hider.rowHideIsCurrent(IosV3Surface.HOME, row))
    }

    @Test
    fun `a nested row leaf birth invalidates the cached row scan`() {
        // R34 A3 fix 2: a leaf added under an unchanged grandchild is not visible to the cached scan;
        // the birth generation must force exactly one rescan and the new leaf must be hidden.
        val container = IgnoringStatusIconContainer(context)
        val deep = FrameLayout(context)
        container.addView(deep)
        val wifi = IgnoredSlotWifiView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = IgnoredSlotMobileView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val row = root().apply { addView(container) }

        val hider = IosV3ViewHider()
        assertTrue(hider.hideRowSlots(IosV3Surface.HOME, row).applied)
        assertTrue(hider.rowHideIsCurrent(IosV3Surface.HOME, row))

        // Add a fresh wifi leaf one level below the container: row.childCount and container.childCount
        // are unchanged, so only the birth generation can see it.
        val late = IgnoredSlotWifiView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        deep.addView(late)
        late.layout(0, 0, 63, 63)
        IosV3Status.noteRowBirth()
        hider.resetRowScanCountersForTest()

        assertFalse("the new leaf must not be reported current", hider.rowHideIsCurrent(IosV3Surface.HOME, row))
        assertEquals("the birth forces exactly one rescan", 1, hider.rowHideScanCountForTest())

        assertTrue(hider.hideRowSlots(IosV3Surface.HOME, row).applied)
        assertEquals("the new leaf is hidden too", View.GONE, late.visibility)
    }

    @Test
    fun `a vendor cleared ignore list makes a cached row no longer current`() {
        // R34 A3 fix 2: rowHideIsCurrent must re-read the live list every call; a cached scan.ignored
        // kept reporting current after the vendor cleared the slots.
        val container = IgnoringStatusIconContainer(context)
        val wifi = IgnoredSlotWifiView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = IgnoredSlotMobileView(context).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val row = root().apply { addView(container) }

        val hider = IosV3ViewHider()
        assertTrue(hider.hideRowSlots(IosV3Surface.HOME, row).applied)
        assertTrue(hider.rowHideIsCurrent(IosV3Surface.HOME, row))

        container.mIgnoredSlots.clear()
        container.mIgnoredSlots.add("alarm_clock")
        assertFalse(
            "a cleared ignore list must fail the current check on the same tree",
            hider.rowHideIsCurrent(IosV3Surface.HOME, row)
        )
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
        assertEquals(IosV3HideRouteKind.HOLD, decision.kind)
        assertEquals(listOf<View>(battery), decision.nodes)

        battery.layoutParams = LinearLayout.LayoutParams(64, 53)
        val outcome = IosV3ViewHider().hide(decision)
        assertEquals(View.INVISIBLE, battery.visibility)
        assertEquals("the hold must not rewrite width", 64, battery.layoutParams.width)
        assertTrue("the id-only battery must hold cleanly: ${outcome.failures}", outcome.failures.isEmpty())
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
        val trailing = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(64, 53)
        }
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
        assertEquals(IosV3HideRouteKind.HOLD, decision.kind)
        assertEquals(listOf<View>(trailing), decision.nodes)
        IosV3ViewHider().hide(decision)
        assertEquals(View.INVISIBLE, trailing.visibility)
        assertEquals("the structural hold must not rewrite width", 64, trailing.layoutParams.width)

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

    /** oos15/16-shaped icon container: field plus per-slot add/remove; the measured 190 -> 108 shrink. */
    private class IgnoringStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")
        var addCalls: Int = 0

        fun addIgnoredSlot(slot: String) {
            addCalls++
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
            applyMeasuredWidth()
        }

        fun removeIgnoredSlot(slot: String) {
            if (mIgnoredSlots.remove(slot)) applyMeasuredWidth()
        }

        private fun applyMeasuredWidth() {
            val width = if (mIgnoredSlots.contains("wifi") && mIgnoredSlots.contains("mobile")) 108 else 190
            layout(0, 0, width, 63)
        }
    }

    /**
     * Lists `wifi` already but only `mobile` makes it shrink, so a shrink can prove only the slot this
     * pass actually added (`mobile`), never the pre-existing `wifi`.
     */
    private class PartiallyPreIgnoredStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock", "wifi")
        var addCalls: Int = 0

        fun addIgnoredSlot(slot: String) {
            addCalls++
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
            applyMeasuredWidth()
        }

        fun removeIgnoredSlot(slot: String) {
            if (mIgnoredSlots.remove(slot)) applyMeasuredWidth()
        }

        private fun applyMeasuredWidth() {
            val width = if (mIgnoredSlots.contains("mobile")) 108 else 190
            layout(0, 0, width, 63)
        }
    }

    /** A container that already lists the slot but never shrank for it: never proof by itself. */
    private class PreIgnoredStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock", "wifi")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }
    }

    /** AOSP17-shaped container: public `Set mIgnoredSlots`, no add method. */
    private class FieldOnlyStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableSet<String> = mutableSetOf("alarm_clock")
    }

    private class IgnoredSlotWifiView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "wifi"
    }

    private class IgnoredSlotMobileView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    @Test
    fun `ignore list hides wifi and mobile and shrinks 190 to 108`() {
        // R30 fix 1: the router must use the nearest ancestor that owns `mIgnoredSlots`, add only
        // wifi/mobile, keep a pre-existing slot, and restore exactly the slots it added.
        val container = IgnoringStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobileOne = laid(IgnoredSlotMobileView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobileTwo = laid(IgnoredSlotMobileView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobileOne)
        container.addView(mobileTwo)
        val measureWidth = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val measureHeight = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        container.measure(measureWidth, measureHeight)
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }

        val wifiDecision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, wifiDecision.kind)
        assertSame(container, wifiDecision.container)
        assertEquals(listOf("wifi"), wifiDecision.slots)
        assertTrue(wifiDecision.proven)

        val mobileDecision = route(root = root, piece = "mobile")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, mobileDecision.kind)
        assertSame(container, mobileDecision.container)
        assertEquals(listOf("mobile"), mobileDecision.slots)

        val hider = IosV3ViewHider()
        hider.hide(wifiDecision)
        hider.hide(mobileDecision)

        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertFalse("airplane is never added", container.mIgnoredSlots.contains("airplane"))
        assertTrue("a pre-existing slot stays", container.mIgnoredSlots.contains("alarm_clock"))
        assertEquals("the ignored slots shrink the container", 108, container.width)
        // The leaves are also GONE as the immediate safety net and are restored on teardown.
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobileOne.visibility)
        assertEquals(View.GONE, mobileTwo.visibility)

        hider.restoreAll()

        assertEquals(listOf("alarm_clock"), container.mIgnoredSlots)
        assertEquals("release restores the stock width", 190, container.width)
        assertEquals(View.VISIBLE, wifi.visibility)
        assertEquals(View.VISIBLE, mobileOne.visibility)
        assertEquals(View.VISIBLE, mobileTwo.visibility)
    }

    @Test
    fun `tracked gone wifi and mobile get the ignore slots and a 190 to 108 shrink`() {
        // R30 fix 1: the first pass may route VIEW and leave the leaf GONE; a later pass cannot see it
        // with the visible-only router. ensureIgnoredSlots must put the tracked GONE leaves on the
        // container's own ignore list, prove the shrink, keep the vendor slot and never add airplane.
        val container = IgnoringStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = laid(IgnoredSlotMobileView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val airplane = laid(AirplaneModeView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(24, 24)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.addView(airplane)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }

        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(postProof = { _, runnable -> pending += { runnable.run() } })
        // Simulate the first pass that routed the leaves as VIEW before the ignore list was usable.
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "wifi", IosV3HideRouteKind.VIEW,
                listOf(wifi), "visible_leaf", true
            )
        )
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "mobile", IosV3HideRouteKind.VIEW,
                listOf(mobile), "visible_leaf", true
            )
        )
        assertEquals(View.GONE, wifi.visibility)
        assertEquals(View.GONE, mobile.visibility)

        L.clearRecentForTest()
        val ensured = hider.ensureIgnoredSlots(IosV3Surface.HOME, root)
        while (pending.isNotEmpty()) pending.removeFirst()()

        assertEquals(mapOf("wifi" to "ignored_slots", "mobile" to "ignored_slots"), ensured.routes)
        assertTrue("a supported container must not fail: ${ensured.failures}", ensured.failures.isEmpty())
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertFalse("airplane is never added", container.mIgnoredSlots.contains("airplane"))
        assertTrue("a pre-existing vendor slot stays", container.mIgnoredSlots.contains("alarm_clock"))
        assertEquals("the tracked GONE leaves release their width", 108, container.width)

        val log = L.recentText()
        assertTrue(
            "a shrink is proof: $log",
            log.contains("route=ignored_slots state=proven reason=ignored_slots")
        )
        assertTrue("the widths are logged: $log", log.contains("widthBefore=190 widthAfter=108"))
        assertFalse("the GONE leaves do not need a second hide", log.contains("state=failed"))

        hider.restoreAll()

        assertEquals("release restores only our slots", listOf("alarm_clock"), container.mIgnoredSlots)
        assertEquals("release restores the stock width", 190, container.width)
        assertEquals(View.VISIBLE, wifi.visibility)
        assertEquals(View.VISIBLE, mobile.visibility)
    }

    // R30 addendum 2: after a slot is proven with a measured shrink, a second ensure pass must skip the
    // reflection apply and the postProof entirely. Before the cache, every settle re-applied the list and
    // posted another probe.
    @Test
    fun `a proven slot skips the second ensure pass`() {
        val container = IgnoringStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = laid(IgnoredSlotMobileView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }

        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(postProof = { _, runnable -> pending += { runnable.run() } })
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "wifi", IosV3HideRouteKind.VIEW,
                listOf(wifi), "visible_leaf", true
            )
        )
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "mobile", IosV3HideRouteKind.VIEW,
                listOf(mobile), "visible_leaf", true
            )
        )

        val first = hider.ensureIgnoredSlots(IosV3Surface.HOME, root)
        while (pending.isNotEmpty()) pending.removeFirst()()
        assertEquals(mapOf("wifi" to "ignored_slots", "mobile" to "ignored_slots"), first.routes)
        assertTrue("the first pass proves the shrink", container.width == 108)

        val addsAfterFirst = container.addCalls
        val second = hider.ensureIgnoredSlots(IosV3Surface.HOME, root)

        assertEquals(mapOf("wifi" to "ignored_slots", "mobile" to "ignored_slots"), second.routes)
        assertEquals("a proven slot must not be re-applied", addsAfterFirst, container.addCalls)
        assertTrue("a proven slot must not post another proof", pending.isEmpty())
    }

    // R30 review fix 3: the proven-slot cache is valid only while the same container still lists the
    // slot. A vendor reset can clear the list without replacing the view, so the cache alone must not
    // skip the apply.
    @Test
    fun `a vendor reset of the same container re-adds a proven slot`() {
        val container = IgnoringStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = laid(IgnoredSlotMobileView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }

        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(postProof = { _, runnable -> pending += { runnable.run() } })
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "wifi", IosV3HideRouteKind.VIEW,
                listOf(wifi), "visible_leaf", true
            )
        )
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "mobile", IosV3HideRouteKind.VIEW,
                listOf(mobile), "visible_leaf", true
            )
        )

        hider.ensureIgnoredSlots(IosV3Surface.HOME, root)
        while (pending.isNotEmpty()) pending.removeFirst()()
        assertEquals("the first pass proves the shrink", 108, container.width)
        val addsAfterFirst = container.addCalls

        // The vendor clears the same container's list and returns it to the stock width.
        container.mIgnoredSlots.clear()
        container.mIgnoredSlots.add("alarm_clock")
        container.layout(0, 0, 190, 63)

        val second = hider.ensureIgnoredSlots(IosV3Surface.HOME, root)
        while (pending.isNotEmpty()) pending.removeFirst()()

        assertEquals(
            "a cleared list must be re-applied, not skipped by the proof cache",
            addsAfterFirst + 2,
            container.addCalls
        )
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
        assertEquals(mapOf("wifi" to "ignored_slots", "mobile" to "ignored_slots"), second.routes)
        assertEquals("the re-added slots shrink the container again", 108, container.width)
    }

    // R30 review fix 3: a container-wide shrink does not prove a slot this call did not add. Only the
    // slots in result.addedSlots are cached as proven.
    @Test
    fun `a shrink marks only the slot this pass added as proven`() {
        val container = PartiallyPreIgnoredStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        val mobile = laid(IgnoredSlotMobileView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.addView(mobile)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }

        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(postProof = { _, runnable -> pending += { runnable.run() } })
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "wifi", IosV3HideRouteKind.VIEW,
                listOf(wifi), "visible_leaf", true
            )
        )
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "mobile", IosV3HideRouteKind.VIEW,
                listOf(mobile), "visible_leaf", true
            )
        )

        hider.ensureIgnoredSlots(IosV3Surface.HOME, root)
        while (pending.isNotEmpty()) pending.removeFirst()()
        assertEquals("only the added mobile slot shrinks it", 108, container.width)

        // `wifi` was already listed, so the shrink must not have cached it as proven. A direct hide of
        // that pre-existing slot therefore stays unmeasured, never `proven`.
        L.clearRecentForTest()
        val wifiDecision = IosV3HideDecision(
            IosV3Surface.HOME, "wifi", IosV3HideRouteKind.IGNORED_SLOTS,
            listOf(wifi), "ignored_slots", true, container, listOf("wifi")
        )
        hider.hide(wifiDecision)
        while (pending.isNotEmpty()) pending.removeFirst()()

        val log = L.recentText()
        assertFalse("an unadded slot must not be cached as proven: $log", log.contains("state=proven"))
        assertTrue(
            "the pre-existing slot stays unmeasured: $log",
            log.contains("already_ignored_unproven")
        )
    }

    // R30 addendum 2: a slot that is already in the vendor list but was never measured to shrink is not
    // proof. It stays unmeasured/pending, never `proven` and never a failure.
    @Test
    fun `an already ignored slot without a measured shrink stays unmeasured`() {
        val container = PreIgnoredStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }

        val failures = mutableListOf<String>()
        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(
            onProofFailure = { failures += it },
            postProof = { _, runnable -> pending += { runnable.run() } }
        )
        hider.hide(
            IosV3HideDecision(
                IosV3Surface.HOME, "wifi", IosV3HideRouteKind.VIEW,
                listOf(wifi), "visible_leaf", true
            )
        )

        L.clearRecentForTest()
        val ensured = hider.ensureIgnoredSlots(IosV3Surface.HOME, root)
        while (pending.isNotEmpty()) pending.removeFirst()()

        assertTrue("an unproven pre-existing slot is not a failure: $failures", failures.isEmpty())
        assertEquals(mapOf("wifi" to "ignored_slots"), ensured.routes)
        assertTrue("the vendor slot is never removed", container.mIgnoredSlots.contains("wifi"))
        val log = L.recentText()
        assertFalse("an unmeasured slot must not claim proven: $log", log.contains("state=proven"))
        assertTrue("the pending state is named: $log", log.contains("state=unmeasured"))
    }

    // R30 addendum 2: the direct ignored-slot route may use the proven cache too. A second hide of the
    // same, already proven slot is proven without requiring a fresh shrink.
    @Test
    fun `a second direct ignored slot hide reuses the proven cache`() {
        val container = ShrinkingStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }
        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, decision.kind)

        val failures = mutableListOf<String>()
        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(
            onProofFailure = { failures += it },
            postProof = { _, runnable -> pending += { runnable.run() } }
        )
        hider.hide(decision)
        while (pending.isNotEmpty()) pending.removeFirst()()
        assertTrue("the first hide proves the shrink: $failures", failures.isEmpty())

        L.clearRecentForTest()
        val second = hider.hide(decision)
        while (pending.isNotEmpty()) pending.removeFirst()()

        assertTrue("the cached proven slot must not fail without a second shrink: $failures", failures.isEmpty())
        assertTrue("the second direct hide reports no failure: ${second.failures}", second.failures.isEmpty())
    }

    @Test
    fun `the AOSP17 field only container is routed through its Set`() {
        val container = FieldOnlyStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        val measureWidth = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val measureHeight = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        container.measure(measureWidth, measureHeight)
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }

        val decision = route(root = root, piece = "wifi")

        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, decision.kind)
        assertSame(container, decision.container)
        IosV3ViewHider().hide(decision)
        assertTrue(container.mIgnoredSlots.contains("wifi"))
        assertTrue(container.mIgnoredSlots.contains("alarm_clock"))
    }

    @Test
    fun `a container without the ignore list keeps the view route`() {
        // vivo BlockableLinearLayout / a plain LinearLayout: no mIgnoredSlots, so the view route and its
        // GONE/restore behaviour stay exactly as before.
        val container = LinearLayout(context)
        val wifi = laid(ModernStatusBarWifiView(context))
        container.addView(wifi)
        val root = root().apply { addView(container) }

        val decision = route(root = root, piece = "wifi")

        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertEquals(listOf<View>(wifi), decision.nodes)
        assertNull(decision.container)
        val hider = IosV3ViewHider()
        hider.hide(decision)
        assertEquals(View.GONE, wifi.visibility)
        hider.restoreAll()
        assertEquals(View.VISIBLE, wifi.visibility)
    }

    @Test
    fun `a bare BlockableLinearLayout keeps the view route`() {
        // vivo OriginOS 6: the AOSP FQCN extends BlockableLinearLayout and owns the list; a bare
        // BlockableLinearLayout does not, so the ignored-slot route must fall back to view.
        val container = BlockableLinearLayout(context)
        val wifi = laid(IgnoredSlotWifiView(context))
        container.addView(wifi)
        val root = root().apply { addView(container) }

        val decision = route(root = root, piece = "wifi")

        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertNull(decision.container)
    }

    @Test
    fun `a view fallback logs narrowed and never claims proven`() {
        // R30 fix 1: the narrow note runs before the view route actually hides, so it must not report
        // a proven route the replay parser would count.
        val container = LinearLayout(context)
        val wifi = laid(IgnoredSlotWifiView(context))
        container.addView(wifi)
        val root = root().apply { addView(container) }

        L.clearRecentForTest()
        val decision = route(surface = IosV3Surface.KEYGUARD, root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)

        val log = L.recentText()
        assertTrue("the narrowing note must be logged: $log", log.contains("v3 hide:"))
        assertTrue("the fallback must not claim proven: $log", log.contains("state=narrowed"))
        assertFalse("the fallback must not claim proven: $log", log.contains("state=proven"))
        assertTrue(
            "the narrowing reason must be named: $log",
            log.contains("reason=container_without_ignored_slots")
        )
    }

    @Test
    fun `a node with no readable slot keeps the view route`() {
        // The slot source is getSlot()/mSlot/slot, never a tag; without it the ignore list cannot be
        // proven, so the router must stay on the safe view route.
        val container = IgnoringStatusIconContainer(context)
        val wifi = laid(ModernStatusBarWifiView(context))
        container.addView(wifi)
        val root = root().apply { addView(container) }

        val decision = route(root = root, piece = "wifi")

        assertEquals(IosV3HideRouteKind.VIEW, decision.kind)
        assertNull(decision.container)
    }

    /** Accepts the slot but re-lays out at the same width: the ignore list is not proof by itself. */
    private class StubbornStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
            layout(0, 0, 190, 63)
        }

        fun removeIgnoredSlot(slot: String) {
            if (mIgnoredSlots.remove(slot)) layout(0, 0, 190, 63)
        }
    }

    /** Accepts the slot and shrinks its measured width: this is the only accepted proof. */
    private class ShrinkingStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
            layout(0, 0, 108, 63)
        }

        fun removeIgnoredSlot(slot: String) {
            if (mIgnoredSlots.remove(slot)) layout(0, 0, 190, 63)
        }
    }

    /** A re-inflated container that has not been measured yet: width stays 0 until a real layout. */
    private class UnmeasuredStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }
    }

    @Test
    fun `an unchanged container width fails the slot proof even when the slot is listed`() {
        // R30 review fix 1: the slot is in the ignore list we just wrote, so that alone must never be
        // called proof. Only a measured width shrink proves the stock strip released the space.
        val container = StubbornStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        val measureWidth = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val measureHeight = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        container.measure(measureWidth, measureHeight)
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }
        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, decision.kind)

        val failures = mutableListOf<String>()
        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(
            onProofFailure = { failures += it },
            postProof = { _, runnable -> pending += { runnable.run() } }
        )
        L.clearRecentForTest()
        hider.hide(decision)
        assertTrue("the proof runs after a layout pass", pending.isNotEmpty())
        while (pending.isNotEmpty()) pending.removeFirst()()

        val log = L.recentText()
        assertTrue(
            "an unchanged width must fail the proof: $log",
            log.contains("state=failed reason=width_unchanged")
        )
        assertFalse("a listed slot alone must not claim proven: $log", log.contains("state=proven"))
        assertEquals(listOf("wifi:width_unchanged"), failures)
    }

    @Test
    fun `a container whose width shrinks proves the slot hide`() {
        val container = ShrinkingStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        val measureWidth = View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY)
        val measureHeight = View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        container.measure(measureWidth, measureHeight)
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }
        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, decision.kind)

        val failures = mutableListOf<String>()
        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(
            onProofFailure = { failures += it },
            postProof = { _, runnable -> pending += { runnable.run() } }
        )
        L.clearRecentForTest()
        hider.hide(decision)
        while (pending.isNotEmpty()) pending.removeFirst()()

        val log = L.recentText()
        assertTrue("a measured shrink is proof: $log", log.contains("state=proven reason=ignored_slots"))
        assertTrue("the shrink is logged: $log", log.contains("widthBefore=190 widthAfter=108"))
        assertTrue("a proven hide reports no failure: $failures", failures.isEmpty())
    }

    @Test
    fun `an unmeasured container is not a failed hide and a later measured pass proves`() {
        // B1: a late piece/re-inflated container may be 0 px wide at attach. It cannot prove a shrink,
        // but that is not a failure: keep the slots/GONE and let the next measured pass prove it.
        val unmeasured = UnmeasuredStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        unmeasured.addView(wifi)
        val root = root().apply { addView(unmeasured) }
        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, decision.kind)

        val failures = mutableListOf<String>()
        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(
            onProofFailure = { failures += it },
            postProof = { _, runnable -> pending += { runnable.run() } }
        )
        L.clearRecentForTest()
        val outcome = hider.hide(decision)
        while (pending.isNotEmpty()) pending.removeFirst()()

        assertTrue("an unmeasured container is not a failure: $failures", failures.isEmpty())
        assertTrue(
            "an unmeasured container is not a failed outcome: ${outcome.failures}",
            outcome.failures.isEmpty()
        )
        val log = L.recentText()
        assertTrue(
            "the unmeasured state is named: $log",
            log.contains("route=ignored_slots state=unmeasured reason=container_unmeasured")
        )
        assertFalse("an unmeasured container never claims proven: $log", log.contains("state=proven"))
        assertTrue("the slots are kept for the next measured pass", unmeasured.mIgnoredSlots.contains("wifi"))
        assertEquals("the leaves stay GONE as the fallback", View.GONE, wifi.visibility)

        // A later measured pass with the real 190 -> 108 shrink is the proof.
        val measured = ShrinkingStatusIconContainer(context)
        val measuredWifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        measured.addView(measuredWifi)
        val measuredRoot = root().apply { addView(measured) }
        measured.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        measured.layout(0, 0, 190, 63)
        val measuredDecision = route(root = measuredRoot, piece = "wifi")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, measuredDecision.kind)

        L.clearRecentForTest()
        hider.hide(measuredDecision)
        while (pending.isNotEmpty()) pending.removeFirst()()

        val provenLog = L.recentText()
        assertTrue(
            "the later measured pass proves: $provenLog",
            provenLog.contains("state=proven reason=ignored_slots")
        )
        assertTrue("the later measured pass reports no failure: $failures", failures.isEmpty())
        assertEquals("the measured shrink is the proof", 108, measured.width)
    }

    @Test
    fun `a failed width proof releases the added slots and keeps the leaves gone`() {
        // B3: a measured non-shrink must not leave the ignore list half-applied. Release exactly the
        // slots this call added, keep the leaves GONE as the view fallback, and fail the proof.
        val container = StubbornStatusIconContainer(context)
        val wifi = laid(IgnoredSlotWifiView(context)).apply {
            layoutParams = FrameLayout.LayoutParams(63, 63)
        }
        container.addView(wifi)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(190, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(63, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 190, 63)
        val root = root().apply { addView(container) }
        val decision = route(root = root, piece = "wifi")
        assertEquals(IosV3HideRouteKind.IGNORED_SLOTS, decision.kind)

        val failures = mutableListOf<String>()
        val pending = ArrayDeque<() -> Unit>()
        val hider = IosV3ViewHider(
            onProofFailure = { failures += it },
            postProof = { _, runnable -> pending += { runnable.run() } }
        )
        L.clearRecentForTest()
        hider.hide(decision)
        while (pending.isNotEmpty()) pending.removeFirst()()

        val log = L.recentText()
        assertTrue("the failed proof stays failed: $log", log.contains("state=failed reason=width_unchanged"))
        assertEquals(listOf("wifi:width_unchanged"), failures)
        assertEquals(
            "the half-applied slot is released and the vendor slot stays",
            listOf("alarm_clock"),
            container.mIgnoredSlots
        )
        assertEquals("the leaves stay GONE as the view fallback", View.GONE, wifi.visibility)
    }

    // R41-C U8: a hidden stock leaf stays hidden, but the reassert is bounded. A vendor that keeps
    // flipping past the budget must get the stock row back whole, never a loop of re-hides.
    @Test
    fun `three vendor flips are reasserted within the bound`() {
        var now = 0L
        val wifi = laid(ModernStatusBarWifiView(context))
        val root = root().apply { addView(wifi) }
        val hider = IosV3ViewHider(nowMs = { now })
        hider.hide(route(root = root, piece = "wifi"))
        assertEquals(View.GONE, wifi.visibility)

        repeat(3) {
            wifi.visibility = View.VISIBLE
            now += 100
            assertEquals("each flip inside the window is re-hidden", 1, hider.reassertIfNeeded())
            assertEquals(View.GONE, wifi.visibility)
        }

        assertEquals("three flips -> three reasserts", 3, hider.reasserts())
        assertEquals("the hide is still held", 1, hider.hiddenCount())
    }

    @Test
    fun `a vendor fighting past three flips restores the stock row whole`() {
        var now = 0L
        val failures = mutableListOf<String>()
        val wifi = laid(ModernStatusBarWifiView(context))
        val root = root().apply { addView(wifi) }
        val hider = IosV3ViewHider(onProofFailure = { failures += it }, nowMs = { now })
        hider.hide(route(root = root, piece = "wifi"))
        assertEquals(View.GONE, wifi.visibility)

        repeat(3) {
            wifi.visibility = View.VISIBLE
            now += 100
            hider.reassertIfNeeded()
        }
        assertEquals(3, hider.reasserts())

        // The fourth flip inside the same 1 s window is a vendor fight.
        wifi.visibility = View.VISIBLE
        now += 100
        hider.reassertIfNeeded()

        assertTrue(
            "the fight is reported through the proof failure: $failures",
            failures.any { it.contains("vendor_fight") }
        )
        assertEquals("the stock row is restored whole", 0, hider.hiddenCount())
        assertEquals("the vendor leaf is visible again", View.VISIBLE, wifi.visibility)
    }

    @Test
    fun `a re-armed guard reports only the new hide cycle`() {
        var now = 0L
        val wifi = laid(ModernStatusBarWifiView(context))
        val root = root().apply { addView(wifi) }
        val hider = IosV3ViewHider(nowMs = { now })
        hider.hide(route(root = root, piece = "wifi"))

        repeat(3) {
            wifi.visibility = View.VISIBLE
            now += 100
            hider.reassertIfNeeded()
        }
        // The fourth flip inside the same window is a vendor fight: the stock row is restored whole.
        wifi.visibility = View.VISIBLE
        now += 100
        hider.reassertIfNeeded()
        assertEquals("the previous cycle reached the bound", 3, hider.reasserts())
        assertEquals("the fight restored the stock row", 0, hider.hiddenCount())

        // A fresh hide of the same leaf re-arms the guard; its first flip must report 1, not the old 3.
        hider.hide(route(root = root, piece = "wifi"))
        assertEquals(View.GONE, wifi.visibility)
        wifi.visibility = View.VISIBLE
        now += 100
        assertEquals(1, hider.reassertIfNeeded())
        assertEquals("the new cycle reports its own count", 1, hider.reasserts())
    }

    @Test
    fun `one multi-leaf relayout consumes one reassert event`() {
        // Adversarial review: a single layout pass can re-show 2-4 leaves. Each pass is ONE vendor
        // event, so it must spend exactly one budget slot even when several leaves are re-hidden.
        var now = 0L
        val wifi = laid(ModernStatusBarWifiView(context))
        val mobile = laid(ModernStatusBarMobileView(context))
        val root = root().apply {
            addView(wifi)
            addView(mobile)
        }
        val hider = IosV3ViewHider(nowMs = { now })
        hider.hide(route(root = root, piece = "wifi"))
        hider.hide(route(root = root, piece = "mobile"))
        assertEquals("both leaves are held", 2, hider.hiddenCount())

        repeat(3) { pass ->
            wifi.visibility = View.VISIBLE
            mobile.visibility = View.VISIBLE
            now += 100
            assertEquals(
                "the pair is re-hidden in one pass and returns the leaf count",
                2,
                hider.reassertIfNeeded()
            )
            assertEquals(View.GONE, wifi.visibility)
            assertEquals(View.GONE, mobile.visibility)
            assertEquals("the pass spends one budget slot", pass + 1, hider.reasserts())
        }
    }

    @Test
    fun `twenty vendor flips in one second stop at three and restore once`() {
        var now = 0L
        val failures = mutableListOf<String>()
        val wifi = laid(ModernStatusBarWifiView(context))
        val root = root().apply { addView(wifi) }
        val hider = IosV3ViewHider(onProofFailure = { failures += it }, nowMs = { now })
        hider.hide(route(root = root, piece = "wifi"))
        assertEquals(View.GONE, wifi.visibility)

        repeat(20) {
            wifi.visibility = View.VISIBLE
            now += 10
            hider.reassertIfNeeded()
        }

        assertEquals("the bound is three reasserts", 3, hider.reasserts())
        assertEquals("the stock row is restored whole", 0, hider.hiddenCount())
        assertEquals("the vendor leaf is visible again", View.VISIBLE, wifi.visibility)
        assertEquals(
            "the fight is reported exactly once: $failures",
            1,
            failures.count { it.contains("vendor_fight") }
        )
    }
}
