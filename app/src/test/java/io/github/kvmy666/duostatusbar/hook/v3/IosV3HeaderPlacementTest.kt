package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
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
import kotlin.math.abs

/** The OOS16 `OplusQSRootView` shape: a battery inside must never be taken as the shade battery. */
internal class OplusQSRootView(context: Context) : FrameLayout(context)

/** The OOS16 simple-QS shade copy (`simple_qs_footer`), the shade's own header on the phone. */
internal class OplusQSSimpleHeader(context: Context) : AttachedFrameLayout(context)

/** A fixture node that reports itself attached so the header/QS locators see a live window node. */
internal open class AttachedFrameLayout(context: Context) : FrameLayout(context) {
    override fun isAttachedToWindow(): Boolean = true
}

private const val QUICK_QS_FIXTURE_ID = 0x7f0a0b64
private const val KEYGUARD_HEADER_FIXTURE_ID = 0x7f0a06d1
private const val QS_FRAME_FIXTURE_ID = 0x7f0a0b2d

/**
 * A row whose `onLayout` ignores child margins, like the vendor `EndSideContentLayout` that only lays
 * out its own children. X cannot move the block through a margin here, so the placement must fall back
 * to a row translation and move the linked siblings with it (R30 fix 5).
 */
internal class MarginIgnoringEndSideContentLayout(context: Context) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var width = 0
        var height = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val params = child.layoutParams
            val childWidth = params?.width?.takeIf { it > 0 } ?: 20
            val childHeight = params?.height?.takeIf { it > 0 } ?: 20
            child.measure(
                MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY)
            )
            width += child.measuredWidth
            height = maxOf(height, child.measuredHeight)
        }
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var x = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            child.layout(x, 0, x + child.measuredWidth, child.measuredHeight)
            x += child.measuredWidth
        }
    }
}

/**
 * A start-aligned row that honours child margins and can simulate a system-induced horizontal shift
 * (a new row or a relayout that moves the whole header). Used by the R30 fix 3 baseline test.
 */
internal class ShiftingMarginRow(context: Context) : ViewGroup(context) {

    var originX: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var width = 0
        var height = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val lp = child.layoutParams as? MarginLayoutParams
            val childWidth = lp?.width?.takeIf { it > 0 } ?: 20
            val childHeight = lp?.height?.takeIf { it > 0 } ?: 20
            child.measure(
                MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY)
            )
            width += (lp?.leftMargin ?: 0) + child.measuredWidth + (lp?.rightMargin ?: 0)
            height = maxOf(height, child.measuredHeight + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0))
        }
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var cursor = originX
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val lp = child.layoutParams as? MarginLayoutParams
            val start = lp?.leftMargin ?: 0
            val childX = cursor + start
            child.layout(childX, 0, childX + child.measuredWidth, child.measuredHeight)
            cursor = childX + child.measuredWidth + (lp?.rightMargin ?: 0)
        }
    }
}

/**
 * R30 fix 4/5: the shade/QS headers are separate roots identified by structure, the adopted battery is
 * reused after we hide it, and X is proven with the on-screen delta (margin first, row translation as the
 * fallback). Evidence: OOS16 shade header `OplusQSSimpleHeader` has its own `batteryRemainingIcon`
 * (sysui-dump.txt:28633/28747), the QS block lives in `quick_qs_status_icons` (:36172/:36292) and
 * AOSP17 has one `split_shade_status_bar` header with an anonymous Compose battery
 * (last_dump.txt:142-148,211-263,272-330). Density is 420 dpi = 2.625 so 16 dp = 42 px exactly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "420dpi")
class IosV3HeaderPlacementTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val density: Float get() = context.resources.displayMetrics.density

    /** The fixture id answers with the production entry name so the id rule is exercised. */
    private val keyguardContext: Context by lazy {
        FixedResourcesContext(
            context,
            NamedResources(
                context.resources,
                mapOf(KEYGUARD_HEADER_FIXTURE_ID to "keyguard_header")
            )
        )
    }

    /** The QS fixture id answers with the production entry name for the QS-container test. */
    private val quickQsContext: Context by lazy {
        FixedResourcesContext(
            context,
            NamedResources(
                context.resources,
                mapOf(QUICK_QS_FIXTURE_ID to "quick_qs_status_icons")
            )
        )
    }

    /** R31e: the measured shade frame id answers `qs_frame` so the hidden-shade path is exercised. */
    private val shadeFrameContext: Context by lazy {
        FixedResourcesContext(
            context,
            NamedResources(
                context.resources,
                mapOf(QS_FRAME_FIXTURE_ID to "qs_frame")
            )
        )
    }

    @Test
    fun `density is 2_625 for the 42 px X assertions`() {
        assertEquals(2.625f, density, 0f)
    }

    private fun rowWith(battery: View): LinearLayout {
        val row = LinearLayout(context)
        row.addView(battery)
        row.addView(View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) })
        return row
    }

    private class HeaderPath(val root: View, val quick: ViewGroup)

    /**
     * The QS path from `phone-r31b/open1-dump.txt:10448-10456`:
     * `panel_view_pager > OplusQSRootView > qs_container_area_layout > qs_status_bar_container_layout`
     * with a `quick_qs_status_icons` row inside.
     */
    private fun qsPath(window: ViewGroup, alpha: Float, rootVisibility: Int): HeaderPath {
        val root = OplusQSRootView(context).apply { visibility = rootVisibility }
        val area = AttachedFrameLayout(context)
        val status = AttachedFrameLayout(context)
        val header = AttachedFrameLayout(context)
        val quick = AttachedFrameLayout(quickQsContext).apply {
            id = QUICK_QS_FIXTURE_ID
            this.alpha = alpha
        }
        quick.addView(BatteryMeterView(quickQsContext))
        header.addView(quick)
        status.addView(header)
        area.addView(status)
        root.addView(area)
        window.addView(root)
        layout(quick, 294, 56)
        return HeaderPath(root, quick)
    }

    /**
     * The simple-QS shade copy from `phone-r31b/open1-dump.txt:11327-11345`:
     * `OplusQSSimpleHeader#simple_qs_footer > simple_qs_container > header_container >
     * OplusQuickStatusBarHeader#header > quick_qs_status_icons`, with its own battery.
     */
    private fun simplePath(window: ViewGroup, visible: Boolean, quickAlpha: Float): HeaderPath {
        val simple = OplusQSSimpleHeader(context).apply {
            visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
        val container = AttachedFrameLayout(context)
        val headerContainer = AttachedFrameLayout(context)
        val header = AttachedFrameLayout(context)
        val quick = AttachedFrameLayout(quickQsContext).apply {
            id = QUICK_QS_FIXTURE_ID
            this.alpha = quickAlpha
        }
        quick.addView(BatteryMeterView(quickQsContext))
        header.addView(quick)
        headerContainer.addView(header)
        container.addView(headerContainer)
        simple.addView(container)
        window.addView(simple)
        layout(quick, 294, 101)
        return HeaderPath(simple, quick)
    }

    // OOS16: the shade header has its own batteryRemainingIcon; the QS battery is a different subtree
    // and must not be picked as the shade anchor.
    @Test
    fun `shade uses its own header even when the window contains a qs battery`() {
        val window = FrameLayout(context)
        val shadeHeader = FrameLayout(context)
        val shadeBattery = BatteryMeterView(context)
        val shadeRow = rowWith(shadeBattery)
        shadeHeader.addView(shadeRow)
        val qsRoot = OplusQSRootView(context)
        val qsBattery = BatteryMeterView(context)
        qsRoot.addView(rowWith(qsBattery))
        window.addView(shadeHeader)
        window.addView(qsRoot)

        val found = IosV3HeaderLocator.shadeRoot(shadeHeader, window)

        assertSame(shadeHeader, found)
    }

    // Structural path: no captured header, but one subtree holds the battery outside the QS root.
    @Test
    fun `shade finds the header subtree structurally and never the qs container`() {
        val window = FrameLayout(context)
        val sharedAncestor = FrameLayout(context)
        val shadeHeader = FrameLayout(context)
        val shadeBattery = BatteryMeterView(context)
        shadeHeader.addView(rowWith(shadeBattery))
        val qsRoot = OplusQSRootView(context)
        qsRoot.addView(rowWith(BatteryMeterView(context)))
        sharedAncestor.addView(shadeHeader)
        sharedAncestor.addView(qsRoot)
        window.addView(sharedAncestor)

        val found = IosV3HeaderLocator.shadeRoot(null, window)

        assertSame(shadeHeader, found)
    }

    // AOSP17: the anonymous Compose battery sits in the header's icon row and has no id.
    @Test
    fun `anonymous compose battery makes a header structural`() {
        val window = FrameLayout(context)
        val header = FrameLayout(context)
        val row = LinearLayout(context)
        row.addView(StatusIconContainer(context))
        row.addView(ComposeView(context))
        header.addView(row)
        window.addView(header)

        assertTrue(IosV3HeaderLocator.hasBatteryShape(header))
        assertSame(header, IosV3HeaderLocator.shadeRoot(null, window))
    }

    @Test
    fun `no shade battery refuses instead of stealing the qs node`() {
        val window = FrameLayout(context)
        val qsRoot = OplusQSRootView(context)
        qsRoot.addView(rowWith(BatteryMeterView(context)))
        window.addView(qsRoot)

        assertNull(IosV3HeaderLocator.shadeRoot(null, window))
    }

    // R31c fix 3 (corrected, phone-r31b/open2-dump.txt:13392): with no captured header the window's QS
    // row is not the shade row. The QS root is never a shade fallback; only a same-instance row is
    // shared, so the shade surface stays stock rather than stealing the QS node.
    @Test
    fun `a null preferred with only a qs row does not steal the qs root`() {
        val window = FrameLayout(context)
        val qsRoot = OplusQSRootView(context)
        val quick = AttachedFrameLayout(quickQsContext).apply { id = QUICK_QS_FIXTURE_ID }
        quick.addView(BatteryMeterView(quickQsContext))
        qsRoot.addView(quick)
        window.addView(qsRoot)
        layout(quick, 95, 56)

        val qs = IosV3QuickQsLocator.find(window, QUICK_QS_FIXTURE_ID)
        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = null,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertNotNull("the QS surface still resolves its own row", qs)
        assertNull("the shade surface is stock, not the QS row", shade)
    }

    // R31c fix 3: a distinct shade battery outside QS still wins; the fallback never returns the QS
    // header when the window has its own shade battery.
    @Test
    fun `a distinct shade battery outside qs is not shared with qs`() {
        val window = FrameLayout(context)
        val shadeHeader = FrameLayout(context)
        shadeHeader.addView(rowWith(BatteryMeterView(context)))
        val qsRoot = OplusQSRootView(context)
        val quick = AttachedFrameLayout(quickQsContext).apply { id = QUICK_QS_FIXTURE_ID }
        quick.addView(BatteryMeterView(quickQsContext))
        qsRoot.addView(quick)
        window.addView(shadeHeader)
        window.addView(qsRoot)
        layout(quick, 95, 56)

        val qs = IosV3QuickQsLocator.find(window, QUICK_QS_FIXTURE_ID)
        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = null,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertSame("the distinct shade header wins", shadeHeader, shade)
        assertFalse(
            "the shade root is not the QS header",
            IosV3QuickQsLocator.identity(shade) == IosV3QuickQsLocator.identity(qs)
        )
    }

    // R31c item 3: shade open on OOS16 has two live rows. The QS path is INVISIBLE/alpha 0
    // (open1-dump.txt:10448-10456) while the simple-QS copy is shown (open1-dump.txt:11327-11345).
    // The shade surface must take the shown simple copy, and the runtime identity comparison must see
    // two different instances (sharedShadeQs=false).
    @Test
    fun `shade open picks the shown simple copy instead of the qs row`() {
        val window = FrameLayout(context)
        val qs = qsPath(window, alpha = 0f, rootVisibility = View.INVISIBLE)
        val shadePath = simplePath(window, visible = true, quickAlpha = 1f)

        val qsRoot = IosV3QuickQsLocator.find(window, QUICK_QS_FIXTURE_ID)
        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = null,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertSame("the QS surface keeps the QS row", qs.quick, qsRoot)
        assertSame("the shade surface takes the shown simple copy", shadePath.quick, shade)
        assertFalse(
            "two distinct rows are not shared",
            IosV3QuickQsLocator.identity(qsRoot) == IosV3QuickQsLocator.identity(shade)
        )
    }

    // R31c item 3 / R31e fix 1: QS open. The simple header is INVISIBLE and its quick QS alpha 0.0
    // (open2-dump.txt:10486,10504) and the QS surface is shown, so the window-wide shade search stays
    // stock. A *captured* simple-QS header, however, is the shade row even while hidden: the row is
    // attached at birth and never waits for isShown (R31e root cause 1).
    @Test
    fun `qs open leaves the shade stock but a captured hidden simple header is still the shade row`() {
        val window = FrameLayout(context)
        val qs = qsPath(window, alpha = 1f, rootVisibility = View.VISIBLE)
        val simple = simplePath(window, visible = false, quickAlpha = 0f)

        val qsRoot = IosV3QuickQsLocator.find(window, QUICK_QS_FIXTURE_ID)
        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = qs.quick.parent as ViewGroup,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )
        val capturedHidden = IosV3HeaderLocator.shadeRoot(
            preferred = simple.root,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertSame("QS keeps its own row", qs.quick, qsRoot)
        assertNull("the hidden simple copy is not a window-wide shade row while QS is shown", shade)
        assertSame(
            "a captured hidden simple header still owns its shade row",
            simple.quick,
            capturedHidden
        )
    }

    // R31e fix 1: the collapsed birth. The simple-QS header is INVISIBLE and its row alpha 0, and QS
    // is not the shown surface, so the window-wide search takes the hidden copy under the measured
    // shade frame `qs_frame` (phone-r31d/dump.txt:11432-11433). This is the row that was refused by
    // the old `isShown(own)` requirement.
    @Test
    fun `a collapsed hidden simple copy under qs_frame is the shade row`() {
        val window = FrameLayout(context)
        val qs = qsPath(window, alpha = 0f, rootVisibility = View.INVISIBLE)
        val simple = simplePath(window, visible = false, quickAlpha = 0f)
        window.removeView(simple.root)
        val frame = AttachedFrameLayout(shadeFrameContext).apply { id = QS_FRAME_FIXTURE_ID }
        frame.addView(simple.root)
        window.addView(frame)
        layout(simple.quick, 294, 101)

        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = qs.quick.parent as ViewGroup,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertSame("the hidden simple copy under qs_frame is the shade row", simple.quick, shade)
        assertFalse(
            "the collapsed shade row is not the QS row",
            IosV3QuickQsLocator.identity(shade) == IosV3QuickQsLocator.identity(qs.quick)
        )
    }

    // R31e fix 1 evidence boundary: the older phone-v3c tree has the simple header directly under
    // `notification_panel`, outside `qs_frame`. That copy is not the live collapsed shade row; the
    // window-wide hidden search must not attach it (v3c stays QS-only).
    @Test
    fun `a hidden simple copy outside qs_frame is not the window wide shade row`() {
        val window = FrameLayout(context)
        val qs = qsPath(window, alpha = 0f, rootVisibility = View.INVISIBLE)
        simplePath(window, visible = false, quickAlpha = 0f)

        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = qs.quick.parent as ViewGroup,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertNull("a copy outside the measured shade frame is not attached", shade)
    }

    // R31c item 3: the captured header is the simple-QS shade copy. It keeps its own quick QS row
    // even when the QS root exists (open1-dump.txt:11327,11345 vs :10448-10456).
    @Test
    fun `a captured simple header keeps its own quick qs row`() {
        val window = FrameLayout(context)
        val qs = qsPath(window, alpha = 0f, rootVisibility = View.INVISIBLE)
        val simple = simplePath(window, visible = true, quickAlpha = 1f)

        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = simple.root,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertSame("the captured simple header owns the shade row", simple.quick, shade)
        assertFalse(
            "the shade row is not the QS row",
            IosV3QuickQsLocator.identity(shade) == IosV3QuickQsLocator.identity(qs.quick)
        )
    }

    // A captured "header" that is really the whole shade window must not be used when a distinct child
    // header exists inside it (fix 4: never the whole window when a header subtree exists).
    @Test
    fun `whole window is not accepted as the header when a child header exists`() {
        val window = FrameLayout(context)
        val shadeHeader = FrameLayout(context)
        shadeHeader.addView(rowWith(BatteryMeterView(context)))
        val qsRoot = OplusQSRootView(context)
        qsRoot.addView(rowWith(BatteryMeterView(context)))
        window.addView(shadeHeader)
        window.addView(qsRoot)

        val found = IosV3HeaderLocator.shadeRoot(window, window)

        assertSame(shadeHeader, found)
    }

    // R31 fix 2: the stored keyguard strip (system_icons) is not the row; the row is the highest
    // ancestor below the window that does not contain a QS container — keyguard_header on the phone.
    @Test
    fun `keyguard header is the keyguard row above the strip`() {
        val window = FrameLayout(context)
        val keyguard = AttachedFrameLayout(keyguardContext).apply { id = KEYGUARD_HEADER_FIXTURE_ID }
        val content = FrameLayout(context)
        val iconArea = LinearLayout(context)
        val container = FrameLayout(context)
        val icons = LinearLayout(context)
        val battery = BatteryMeterView(context)
        icons.addView(battery)
        container.addView(icons)
        iconArea.addView(container)
        content.addView(iconArea)
        keyguard.addView(content)
        window.addView(keyguard)

        val found = IosV3HeaderLocator.keyguardHeader(icons, window)

        assertSame(keyguard, found)
    }

    // R31 fix 1: no window means the row cannot be determined; the strip must never be returned.
    @Test
    fun `keyguard header is null without a window`() {
        val strip = LinearLayout(context)
        strip.addView(BatteryMeterView(context))

        assertNull(IosV3HeaderLocator.keyguardHeader(strip, null))
    }

    // R31 fix 1: a window that does not contain the strip cannot decide the row; never the strip.
    @Test
    fun `keyguard header is null when the window is not an ancestor`() {
        val strip = LinearLayout(context)
        strip.addView(BatteryMeterView(context))
        val otherWindow = FrameLayout(context)
        otherWindow.addView(LinearLayout(context))

        assertNull(IosV3HeaderLocator.keyguardHeader(strip, otherWindow))
    }

    // R31 fix 1: a real ancestor window with no keyguard-header token is undeterminable, not the strip.
    @Test
    fun `an ancestor window without a header token refuses instead of returning the strip`() {
        val window = FrameLayout(context)
        val middle = FrameLayout(context)
        val strip = LinearLayout(context)
        strip.addView(BatteryMeterView(context))
        middle.addView(strip)
        window.addView(middle)

        assertNull(IosV3HeaderLocator.keyguardHeader(strip, window))
    }

    // R31c fix 3: the shared rule is a real same-instance row. The captured instance that the QS
    // locator also returns is the one shared header, so the runtime's identity comparison is true.
    @Test
    fun `a captured qs instance is the shared shade row`() {
        val window = FrameLayout(context)
        val header = FrameLayout(context)
        val quick = AttachedFrameLayout(quickQsContext).apply { id = QUICK_QS_FIXTURE_ID }
        quick.addView(BatteryMeterView(quickQsContext))
        header.addView(quick)
        window.addView(header)
        layout(quick, 95, 56)

        val qs = IosV3QuickQsLocator.find(window, QUICK_QS_FIXTURE_ID)
        val found = IosV3HeaderLocator.shadeRoot(
            preferred = qs,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertSame("the captured QS instance is the shared row", quick, found)
        assertEquals(
            "shade and QS then compare as one header",
            IosV3QuickQsLocator.identity(qs),
            IosV3QuickQsLocator.identity(found)
        )
    }

    // R31c fix 3: a header that merely contains the QS row is not the same instance; it is not a
    // proven shared row and, with no shown simple copy or distinct shade battery, the shade is stock.
    @Test
    fun `a captured header above quick qs is not the shared instance`() {
        val window = FrameLayout(context)
        val header = FrameLayout(context)
        val quick = AttachedFrameLayout(quickQsContext).apply { id = QUICK_QS_FIXTURE_ID }
        quick.addView(BatteryMeterView(quickQsContext))
        header.addView(quick)
        window.addView(header)
        layout(quick, 95, 56)

        val found = IosV3HeaderLocator.shadeRoot(
            preferred = header,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertNull("containing the QS row is not a shared instance", found)
    }

    // R31c fix 3 (corrected): a captured header with no battery and no simple copy does not make the
    // QS row the shade row. Shade stays stock; only a same-instance row is shared.
    @Test
    fun `a captured header with no battery does not fall back to the qs row`() {
        val window = FrameLayout(context)
        val header = FrameLayout(context)
        header.addView(View(context))
        window.addView(header)
        val qsRoot = OplusQSRootView(context)
        val quick = AttachedFrameLayout(quickQsContext).apply { id = QUICK_QS_FIXTURE_ID }
        quick.addView(BatteryMeterView(quickQsContext))
        qsRoot.addView(quick)
        window.addView(qsRoot)
        layout(quick, 95, 56)

        val shade = IosV3HeaderLocator.shadeRoot(
            preferred = header,
            window = window,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertNull("the QS row is never the shade fallback", shade)
    }

    // R31c fix 3 (corrected): the captured keyguard row is excluded and the QS row is not a fallback,
    // so the shade surface stays stock instead of attaching to the keyguard or the QS node.
    @Test
    fun `a captured keyguard header does not become the shade row`() {
        val window = FrameLayout(context)
        val keyguard = AttachedFrameLayout(context).apply { id = KEYGUARD_HEADER_FIXTURE_ID }
        val keyguardIcons = LinearLayout(context)
        keyguardIcons.addView(BatteryMeterView(context))
        keyguard.addView(keyguardIcons)
        window.addView(keyguard)
        val qsRoot = OplusQSRootView(context)
        val quick = AttachedFrameLayout(quickQsContext).apply { id = QUICK_QS_FIXTURE_ID }
        quick.addView(BatteryMeterView(quickQsContext))
        qsRoot.addView(quick)
        window.addView(qsRoot)
        layout(quick, 95, 56)

        val found = IosV3HeaderLocator.shadeRoot(
            preferred = keyguard,
            window = window,
            excludeKeyguard = keyguard,
            quickQsId = QUICK_QS_FIXTURE_ID
        )

        assertNull("the keyguard and QS rows are never the shade row", found)
    }

    // Fix 4.2: an attached but GONE/0x0 anchor still describes the node we adopted.
    @Test
    fun `nodeFor reads a hidden battery by shape only`() {
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        row.addView(battery)
        battery.visibility = View.GONE
        battery.layout(0, 0, 0, 0)

        val node = IosV3BatteryFinder.nodeFor(battery, IosV3Surface.SHADE)

        assertNotNull(node)
        assertEquals(IosV3BatteryKind.CLASSIC, node!!.kind)
        assertSame(battery, node.view)
        assertSame(row, node.row)
        assertFalse("a cached node is not claimed laid out", node.laidOut)
    }

    // Fix 4.3: the QS ConstraintLayout block copies the battery's constraints, not PARENT.
    @Test
    fun `constraint block copies the battery constraints`() {
        val parent = ConstraintLayout(context)
        val battery = BatteryMeterView(context)
        battery.layoutParams = ConstraintLayout.ConstraintLayoutParams(20, 20).apply {
            topToTop = 0x7f0a0001
            bottomToBottom = 0x7f0a0001
            endToEnd = 0x7f0a0002
        }
        parent.addView(battery)
        val block = View(context)

        val result = IosV3Inserter.insert(parent, battery, block)

        assertTrue(result.inserted)
        assertTrue(result.constrained)
        val lp = block.layoutParams as ConstraintLayout.ConstraintLayoutParams
        val batteryLp = battery.layoutParams as ConstraintLayout.ConstraintLayoutParams
        assertEquals(batteryLp.topToTop, lp.topToTop)
        assertEquals(batteryLp.bottomToBottom, lp.bottomToBottom)
        assertEquals(batteryLp.endToEnd, lp.endToEnd)
        assertTrue(
            "at least one copied anchor is not PARENT",
            lp.topToTop != 0 || lp.bottomToBottom != 0 || lp.endToEnd != 0
        )
    }

    // R30 review fix 6: the copied constraints must not carry the battery box size over the size the
    // engine measured for the block.
    @Test
    fun `constraint insert keeps the block size not the battery box`() {
        val parent = ConstraintLayout(context)
        val battery = BatteryMeterView(context)
        battery.layoutParams = ConstraintLayout.ConstraintLayoutParams(20, 20).apply {
            topToTop = 0x7f0a0001
            bottomToBottom = 0x7f0a0001
            endToEnd = 0x7f0a0002
        }
        parent.addView(battery)
        val block = View(context).apply {
            layoutParams = ViewGroup.MarginLayoutParams(88, 44)
        }

        val result = IosV3Inserter.insert(parent, battery, block)

        assertTrue(result.inserted)
        val lp = block.layoutParams
        assertEquals("the block keeps its measured width", 88, lp.width)
        assertEquals("the block keeps its measured height", 44, lp.height)
    }

    // Fix 5: the vendor EndSideContentLayout ignores the margin; the block and its linked siblings must
    // still move by 16 dp = 42 px through the row translation, and every change is logged.
    @Test
    fun `ignored end margin falls back to moving the row and its siblings by 42 px`() {
        L.clearRecentForTest()
        val row = MarginIgnoringEndSideContentLayout(context)
        val before = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) }
        val block = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) }
        val after = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) }
        row.addView(before)
        row.addView(block)
        row.addView(after)
        layout(row, 300, 30)
        val block0 = block.onScreenX()
        val sibling0 = after.onScreenX()
        val applier = IosV3PlacementApplier("home")

        applier.apply(block, row, IosV3Placement(16f, 0f), endAligned = true, barHeightPx = 30)
        layout(row, 300, 30)

        assertEquals(42f, (block.onScreenX() - block0).toFloat(), 1f)
        assertEquals(42f, (after.onScreenX() - sibling0).toFloat(), 1f)
        val log = L.recentText()
        assertTrue(log, log.contains("v3 placement: surface=home"))
        assertTrue(log, log.contains("requested=16.0"))
        assertTrue(log, log.contains("route=row_translation"))
        assertTrue(log, log.contains("measured=42"))

        applier.restore()
        assertEquals("the row translation is restored exactly", 0f, row.translationX, 0f)
    }

    // Fix 5: a row that honours margins moves the block and the siblings by 42 px and says so.
    @Test
    fun `margin route proves a 42 px delta on a linear row`() {
        L.clearRecentForTest()
        val row = LinearLayout(context).apply { gravity = Gravity.START }
        val block = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) }
        val sibling = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) }
        row.addView(block)
        row.addView(sibling)
        layout(row, 300, 30)
        val block0 = block.onScreenX()
        val sibling0 = sibling.onScreenX()
        val applier = IosV3PlacementApplier("home")

        applier.apply(block, row, IosV3Placement(16f, 0f), endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)

        assertEquals(42f, (block.onScreenX() - block0).toFloat(), 1f)
        assertEquals(42f, (sibling.onScreenX() - sibling0).toFloat(), 1f)
        val log = L.recentText()
        assertTrue(log, log.contains("route=margin"))
        assertTrue(log, log.contains("requested=16.0"))
        assertTrue(log, log.contains("measured=42"))
    }

    // R30 fix 3: X=0 asks for no movement. A fresh block/row can be shifted by the system (-86 px here);
    // the post-layout position becomes the baseline, never a `margin_delta` failure. A later +16 dp
    // (42 px at 2.625) still proves the real move.
    @Test
    fun `zero x accepts a system shift as the baseline and the next 16dp proves 42 px`() {
        L.clearRecentForTest()
        val row = ShiftingMarginRow(context)
        val block = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) }
        row.addView(block)
        layout(row, 300, 30)
        val applier = IosV3PlacementApplier("keyguard")

        applier.apply(block, row, IosV3Placement.NONE, endAligned = false, barHeightPx = 30)
        row.originX = -86
        layout(row, 300, 30)

        assertTrue(
            "a zero request must be accepted at the shifted position: ${L.recentText()}",
            applier.isProven(block, IosV3Placement.NONE)
        )
        val first = L.recentText()
        assertTrue(first, first.contains("requested=0.0"))
        assertTrue(first, first.contains("measured=0 route=margin reason=baseline"))
        assertFalse("zero X must never be a placement failure: $first", first.contains("route=failed"))

        val before = block.onScreenX()
        applier.apply(block, row, IosV3Placement(16f, 0f), endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)

        assertEquals(
            "the nonzero request still proves its 42 px",
            42.0,
            (block.onScreenX() - before).toDouble(),
            1.0
        )
        assertTrue(applier.isProven(block, IosV3Placement(16f, 0f)))
        val second = L.recentText()
        assertTrue(second, second.contains("route=margin"))
        assertTrue(second, second.contains("measured=42"))
        assertFalse(second, second.contains("route=failed"))
    }

    // Fix 5.2: every applied change is logged, not only the first one.
    @Test
    fun `two applies write two placement lines`() {
        L.clearRecentForTest()
        val row = LinearLayout(context).apply { gravity = Gravity.START }
        val block = View(context).apply { layoutParams = ViewGroup.MarginLayoutParams(20, 20) }
        row.addView(block)
        layout(row, 300, 30)
        val applier = IosV3PlacementApplier("home")

        applier.apply(block, row, IosV3Placement(16f, 0f), endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)
        applier.apply(block, row, IosV3Placement(8f, 0f), endAligned = false, barHeightPx = 30)
        layout(row, 300, 30)

        val lines = Regex("v3 placement: surface=home").findAll(L.recentText()).count()
        assertEquals(2, lines)
    }

    private fun View.onScreenX(): Int {
        if (isAttachedToWindow) {
            val location = IntArray(2)
            getLocationOnScreen(location)
            return location[0]
        }
        // Robolectric fixtures are not attached to a window; use the same laid-out + translated x the
        // production applier falls back to.
        var x = 0f
        var node: View? = this
        while (node != null) {
            x += node.left + node.translationX
            node = node.parent as? View
        }
        return x.toInt()
    }

    private fun layout(row: ViewGroup, width: Int, height: Int) {
        row.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, width, height)
    }

    @Suppress("unused")
    private fun absoluteDelta(a: Int, b: Int): Int = abs(a - b)
}
