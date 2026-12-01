package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §3.2/§3.3/§3.12: the bounded slot walk, the slot-source chain, the Compose host and the mobile_type
 * data row. A GONE 0x0 view must still be listed (evidence), and a Duo-owned view must not be listed at
 * all, because hiding it would hide the module's own element.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosSlotInventoryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    class FakeSlotIconView(context: Context) : View(context) {
        fun getSlot(): String = "wifi"
    }

    class FakeBatteryView(context: Context) : View(context) {
        fun getSlot(): String = "battery"
    }

    class FakeSignalView(context: Context) : View(context)

    class DuoFakeBatteryView(context: Context) : View(context) {
        fun getSlot(): String = "battery"
    }

    class FakeSingleBindableStatusBarComposeIconView(context: Context) : View(context) {
        fun getSlot(): String = "wifi"
    }

    class FakeMobileCompositeView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    class Fake_mobile_type_View(context: Context) : ImageView(context)

    class FakeAirplaneView(context: Context) : View(context) {
        fun getSlot(): String = "airplane"
    }

    /** A generic Compose host (no SingleBindable/StatusBarCompose token), so `whole` must stay no. */
    class FakeComposeViewHost(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "wifi"
    }

    /** A drawable named like our glyph, wrapped by the vendor's scaling wrapper on Samsung. */
    class IosWifiDrawable : Drawable() {
        override fun draw(canvas: Canvas) = Unit
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Drawable")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** `DrawableWrapper` is abstract in the SDK; this concrete stand-in models the vendor wrapper. */
    class TestDrawableWrapper(inner: Drawable) : DrawableWrapper(inner)

    @After
    fun tearDown() {
        IosDiagState.resetForTest()
    }

    @Test
    fun `a getSlot view becomes one wifi slot with source getSlot`() {
        val root = FrameLayout(context)
        root.addView(FakeSlotIconView(context))
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(1, scan.total)
        assertEquals(false, scan.truncated)
        assertEquals(1, scan.slots.size)
        val fact = scan.slots[0].fact
        assertEquals("home", fact.surface)
        assertEquals("wifi", fact.slot)
        assertEquals("wifi", fact.role)
        assertEquals("getSlot", fact.slotSrc)
        assertEquals(1, fact.occ)
    }

    @Test
    fun `slotOf falls back to the class when no API answers`() {
        val pair = IosSlotInventory.slotOf(FakeSignalView(context))
        assertNull(pair.first)
        assertEquals("class", pair.second)
    }

    @Test
    fun `a Compose host is compose and yields one compose fact`() {
        val root = FrameLayout(context)
        root.addView(FakeSingleBindableStatusBarComposeIconView(context))
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(1, scan.slots.size)
        val fact = scan.slots[0].fact
        assertEquals("other", fact.role)
        assertTrue(fact.compose)
        assertEquals(1, scan.compose.size)
        assertTrue(scan.compose[0].whole)
        assertEquals("other", fact.role)
    }

    @Test
    fun `twenty icons are shown sixteen with total and trunc flag`() {
        val root = FrameLayout(context)
        repeat(20) { root.addView(FakeSignalView(context)) }
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(16, scan.slots.size)
        assertEquals(20, scan.total)
        assertTrue(scan.truncated)
    }

    @Test
    fun `a GONE 0x0 view is still listed with vis 8 and box 0x0`() {
        val root = FrameLayout(context)
        val gone = FakeBatteryView(context)
        gone.visibility = View.GONE
        root.addView(gone)
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(1, scan.slots.size)
        val fact = scan.slots[0].fact
        assertEquals(8, fact.vis)
        assertEquals(0, fact.boxW)
        assertEquals(0, fact.boxH)
    }

    @Test
    fun `a Duo-owned view is ignored and absent`() {
        val root = FrameLayout(context)
        root.addView(DuoFakeBatteryView(context))
        root.addView(FakeSlotIconView(context))
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(1, scan.total)
        assertEquals("wifi", scan.slots[0].fact.slot)
    }

    @Test
    fun `a mobile composite adds one data row from its mobile_type leaf`() {
        val root = FrameLayout(context)
        val composite = FakeMobileCompositeView(context)
        composite.addView(Fake_mobile_type_View(context))
        root.addView(composite)
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(2, scan.total)
        assertEquals(listOf("mobile", "data"), scan.slots.map { it.fact.role })
        val data = scan.slots[1].fact
        assertEquals("mobile_type", data.slot)
        assertEquals("id", data.slotSrc)
        assertEquals(1, data.occ)
    }

    @Test
    fun `a generic ComposeView host is compose but not whole`() {
        val root = FrameLayout(context)
        root.addView(FakeComposeViewHost(context))
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(1, scan.slots.size)
        assertTrue(scan.slots[0].fact.compose)
        assertEquals(1, scan.compose.size)
        assertFalse("a generic ComposeView is not the whole status-bar cluster", scan.compose[0].whole)
    }

    @Test
    fun `a Compose host with a mobile_type child adds the data row`() {
        val root = FrameLayout(context)
        val host = FakeComposeViewHost(context)
        host.addView(Fake_mobile_type_View(context))
        root.addView(host)
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(2, scan.total)
        assertEquals(listOf("wifi", "data"), scan.slots.map { it.fact.role })
        assertEquals("mobile_type", scan.slots[1].fact.slot)
    }

    @Test
    fun `drawableName unwraps a scaling wrapper to our glyph`() {
        val image = ImageView(context)
        image.setImageDrawable(
            TestDrawableWrapper(
                TestDrawableWrapper(
                    TestDrawableWrapper(
                        TestDrawableWrapper(IosWifiDrawable())
                    )
                )
            )
        )
        assertEquals("IosWifiDrawable", IosSlotInventory.drawableName(image))
    }

    @Test
    fun `the airplane role is its own role`() {
        assertEquals(
            "airplane",
            IosSlotInventory.roleOf(io.github.kvmy666.duostatusbar.hook.StockIconKind.AIRPLANE)
        )
        val root = FrameLayout(context)
        root.addView(FakeAirplaneView(context))
        val scan = IosSlotInventory.scan("home", root)
        assertEquals(1, scan.total)
        assertEquals("airplane", scan.slots.single().fact.slot)
        assertEquals("airplane", scan.slots.single().fact.role)
    }

    @Test
    fun `a missing root is an empty scan`() {
        val scan = IosSlotInventory.scan("keyguard", null)
        assertEquals(0, scan.total)
        assertEquals(0, scan.slots.size)
        assertFalse(scan.truncated)
        assertTrue(scan.compose.isEmpty())
    }

    @Test
    fun `state store replaces a surface and resets`() {
        IosDiagState.put(IosSlotInventory.scan("home", FrameLayout(context)))
        IosDiagState.put(IosSlotInventory.scan("keyguard", FrameLayout(context)))
        IosDiagState.put(IosSlotInventory.scan("home", FrameLayout(context)))
        assertNotNull(IosDiagState.get("home"))
        assertNotNull(IosDiagState.get("keyguard"))
        assertEquals(listOf("home", "keyguard"), IosDiagState.all().map { it.surface })
        IosDiagState.resetForTest()
        assertNull(IosDiagState.get("home"))
        assertTrue(IosDiagState.all().isEmpty())
    }
}
