package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R33 shade-window row birth.
 *
 * The row hide is the proven v3 route: the row container's own ignored-slot list gets `wifi,mobile`
 * from birth, even while the row is INVISIBLE and the element has not drawn. A visible leave is also
 * GONE as the immediate safety net. The row/surface is remembered for the row's life, reasserted on a
 * vendor reset and released on teardown. Element creation is covered by the source pins below because
 * the live host needs a SystemUI window and a bound renderer to create one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostRowBirthTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Measured oos16 shape: a real ignore list plus per-slot add/remove. */
    private class IgnoringStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }
    }

    private class WifiLeaf(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "wifi"
    }

    private class MobileLeaf(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    private inner class Row {
        val root = FrameLayout(context)
        val container = IgnoringStatusIconContainer(context)
        val wifi = WifiLeaf(context)
        val mobile = MobileLeaf(context)

        init {
            wifi.layout(0, 0, 20, 20)
            mobile.layout(0, 0, 20, 20)
            container.addView(wifi, FrameLayout.LayoutParams(20, 20))
            container.addView(mobile, FrameLayout.LayoutParams(20, 20))
            root.addView(container, FrameLayout.LayoutParams(108, 63))
            root.measure(exactly(199), exactly(63))
            root.layout(0, 0, 199, 63)
            container.measure(exactly(108), exactly(63))
            container.layout(0, 0, 108, 63)
        }
    }

    @Before
    fun setUp() {
        DuoStockHold.clear()
        DuoStockHold.markInstalledForTest()
    }

    @After
    fun tearDown() {
        DuoStockHold.releaseAll()
        DuoStockHold.clear()
    }

    private fun exactly(size: Int): Int =
        View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun host(): DuoIconHost = DuoIconHost(context)

    @Test
    fun `the qs row stock wifi and mobile are ignored at birth while the row is invisible`() {
        val host = host()
        val row = Row()
        row.root.visibility = View.INVISIBLE

        host.hideShadeRowAtBirthForTest("qs header", row.root)

        val ignored = host.rowIgnoredSlotsForTest(row.root)
        assertTrue("wifi is ignored from birth", ignored?.contains("wifi") == true)
        assertTrue("mobile is ignored from birth", ignored?.contains("mobile") == true)
        assertTrue("a vendor slot is never removed", ignored?.contains("alarm_clock") == true)
        assertSame("the born row is remembered", row.root, host.birthRowForTest("qs header"))
        assertEquals(IosV3Surface.QS, host.birthRowSurfaceForTest("qs header"))

        // A hidden row has nothing visible to GONE yet; the ignore list alone is the birth hide.
        assertEquals(View.VISIBLE, row.wifi.visibility)

        // The row is shown: the same route re-hides the now-visible leaves, so no stock bars remain.
        row.root.visibility = View.VISIBLE
        host.hideShadeRowAtBirthForTest("qs header", row.root)
        assertEquals("the wifi bar is absent after show", View.GONE, row.wifi.visibility)
        assertEquals("the mobile bar is absent after show", View.GONE, row.mobile.visibility)

        host.teardown()
    }

    @Test
    fun `the shade row applies the same birth hide`() {
        val host = host()
        val row = Row()
        row.root.visibility = View.INVISIBLE

        host.hideShadeRowAtBirthForTest("shade header", row.root)

        val ignored = host.rowIgnoredSlotsForTest(row.root)
        assertTrue(ignored?.contains("wifi") == true)
        assertTrue(ignored?.contains("mobile") == true)
        assertSame(row.root, host.birthRowForTest("shade header"))
        assertEquals(IosV3Surface.SHADE, host.birthRowSurfaceForTest("shade header"))

        host.teardown()
    }

    @Test
    fun `teardown releases the row hide and restores the stock leaves`() {
        val host = host()
        val row = Row()
        host.hideShadeRowAtBirthForTest("qs header", row.root)
        row.root.visibility = View.VISIBLE
        host.hideShadeRowAtBirthForTest("qs header", row.root)
        assertEquals(View.GONE, row.wifi.visibility)
        assertEquals(View.GONE, row.mobile.visibility)

        host.teardown()

        assertEquals("release restores the stock wifi", View.VISIBLE, row.wifi.visibility)
        assertEquals("release restores the stock mobile", View.VISIBLE, row.mobile.visibility)
        assertFalse("the added slots are removed", row.container.mIgnoredSlots.contains("wifi"))
        assertFalse(row.container.mIgnoredSlots.contains("mobile"))
        assertTrue("a pre-existing vendor slot stays", row.container.mIgnoredSlots.contains("alarm_clock"))
        assertNull(host.birthRowForTest("qs header"))
    }

    @Test
    fun `a wide row is the shade header and a narrow row is the qs header`() {
        val host = host()
        val wide = FrameLayout(context).apply { layout(0, 0, 199, 63) }
        val narrow = FrameLayout(context).apply { layout(0, 0, 9, 63) }

        assertEquals("shade header", host.birthRowSlotName(wide))
        assertEquals("qs header", host.birthRowSlotName(narrow))

        host.teardown()
    }

    @Test
    fun `the qs row is never skipped and the birth pass uses row discovery`() {
        val code = hostSource()

        // Removal of the old narrow-QS skip: the branch must attach the QS row, not return empty.
        assertFalse(
            "the old narrow-cluster skip must be gone",
            code.contains("skipping narrow QS cluster")
        )
        val narrow = body(code, "if (cluster.width < cluster.height) {")
        assertTrue("the QS row gets its battery hold at birth", narrow.contains("holdSurfaceStock(\"qs header\""))
        assertTrue("the QS row gets its stock hide at birth", narrow.contains("applyRowHide(\"qs header\""))
        assertTrue("the QS row gets its persistent element", narrow.contains("attachShadeSlot("))

        // The birth pass is discovery-driven, not visibility-gated, and applies both the hold and hide.
        val birth = body(code, "internal fun ensureShadeRowsBirth(")
        assertTrue("rows come from the shade-window discovery", birth.contains("IosV3RowDiscovery.rows"))
        assertTrue("the birth pass applies the row hide", birth.contains("applyRowHide"))
        assertTrue("the birth pass creates the row element", birth.contains("attachShadeSlot"))
        assertTrue("the birth path uses the birth readiness, not VISIBLE/isShown", code.contains("birthClusterReady"))
        assertTrue(
            "the shadeClusterReady gate is bypassed for a birth row",
            code.contains("!(birth && birthClusterReady(cluster))")
        )
        assertFalse(
            "the birth pass never drops or re-hosts a live row element",
            birth.contains("dropSlot(") || birth.contains("replaceSlot(") || birth.contains("removeView(")
        )
        assertTrue(
            "a vendor reset is answered by reasserting the remembered rows",
            body(code, "private fun reassertShadeRows(").contains("hideRowSlots")
        )

        val hide = body(code, "private fun applyRowHide(")
        assertTrue("the row hide is the proven v3 route", hide.contains("hideRowSlots"))

        // The one-ring policy must consult the target readiness before hiding the outgoing main.
        val apply = body(code, "private fun applyPanelMode(")
        assertTrue(apply.contains("targetExtraReady("))
    }

    private fun hostSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    /** The body of [signature] up to the next member, so an assertion cannot match a sibling. */
    private fun body(code: String, signature: String): String {
        val start = code.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val rest = code.substring(start + signature.length)
        val end = listOf("\n    /**", "\n    private ", "\n    fun ", "\n    internal ", "\n    val ")
            .map { rest.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull() ?: rest.length
        return rest.substring(0, end)
    }
}
