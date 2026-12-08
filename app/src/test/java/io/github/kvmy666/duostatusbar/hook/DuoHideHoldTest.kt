package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R41-C U8: the Duo hold keeps a hidden stock leaf hidden after the vendor flips it back. One listener
 * per owned leaf feeds a single coalesced re-apply per container, and a vendor that fights past the
 * bound stops the re-apply and hands the row back whole.
 *
 * The container/slot doubles mirror [DuoRuntimeHideTest]'s `FakeStatusIconContainer`/`SlotView`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoHideHoldTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class FakeStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }
    }

    private class SlotView(context: Context, private val slot: String) : FrameLayout(context) {
        fun getSlot(): String = slot
    }

    @Before
    fun setUp() {
        DuoHideHold.releaseAll()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
    }

    @After
    fun tearDown() {
        DuoHideHold.releaseAll()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
    }

    /** Attaches [container] so `View.post` routes to the main handler, then flushes the birth layout. */
    private fun attach(container: View): FrameLayout {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()
        return container as FrameLayout
    }

    /** One vendor flip: the leaf leaves the hidden state, then lays out again at a real size. */
    private fun flip(leaf: View) {
        leaf.visibility = View.GONE
        leaf.layout(0, 0, 0, 0)
        leaf.visibility = View.VISIBLE
        leaf.layout(0, 0, 8, 8)
    }

    private fun tree(): Pair<FakeStatusIconContainer, SlotView> {
        val container = FakeStatusIconContainer(context)
        val wifi = SlotView(context, "wifi")
        container.addView(wifi, FrameLayout.LayoutParams(8, 8))
        attach(container)
        // A real hidden baseline: the listener is added after this, so it is not a flip.
        wifi.layout(0, 0, 8, 8)
        wifi.visibility = View.GONE
        wifi.layout(0, 0, 0, 0)
        return container to wifi
    }

    @Test
    fun `three vendor flips reapply three times`() {
        val (container, leaf) = tree()
        var reapplies = 0
        var now = 0L
        DuoHideHold.install(
            surface = "home",
            container = container,
            slots = listOf("wifi"),
            reapply = { reapplies++ },
            onVendorFight = {},
            nowMs = { now }
        )
        assertEquals("one listener for the one owned leaf", 1, DuoHideHold.listenerCountForTest())

        repeat(3) {
            flip(leaf)
            now += 50
            shadowOf(Looper.getMainLooper()).idle()
        }

        assertEquals("three flips -> three re-applies", 3, reapplies)
        assertEquals(3, DuoHideHold.reassertsFor(container))
        assertFalse(DuoHideHold.vendorFightFor(container))
        assertEquals("listeners stay registered without a fight", 1, DuoHideHold.listenerCountForTest())
    }

    @Test
    fun `the owner three-flip cycle over seconds reapplies three times and never fights`() {
        val (container, leaf) = tree()
        var reapplies = 0
        var now = 0L
        DuoHideHold.install(
            surface = "home",
            container = container,
            slots = listOf("wifi"),
            reapply = { reapplies++ },
            onVendorFight = {},
            nowMs = { now }
        )
        assertEquals(1, DuoHideHold.listenerCountForTest())

        // CPH2747 raw evidence: three iOS QS reassert cycles 6.583 s / 15.873 s apart.
        for (at in listOf(0L, 6583L, 15873L)) {
            now = at
            flip(leaf)
            shadowOf(Looper.getMainLooper()).idle()
        }

        assertEquals("three vendor flips -> three re-applies", 3, reapplies)
        assertTrue("the listener set survives the owner cycle", DuoHideHold.listenerCountForTest() > 0)
        assertFalse("the owner cycle is not a fight", DuoHideHold.vendorFightFor(container))
        assertEquals(1, DuoHideHold.reassertsFor(container))
    }

    @Test
    fun `a multi-leaf relayout is one reapply and one reassert event`() {
        // Adversarial review: the posted burst must take one guard decision per container, not one per
        // re-shown leaf. Both leaves re-shown before the post runs is a single vendor event.
        val container = FakeStatusIconContainer(context)
        val wifi = SlotView(context, "wifi")
        val mobile = SlotView(context, "mobile")
        container.addView(wifi, FrameLayout.LayoutParams(8, 8))
        container.addView(mobile, FrameLayout.LayoutParams(8, 8))
        attach(container)
        for (leaf in listOf(wifi, mobile)) {
            leaf.layout(0, 0, 8, 8)
            leaf.visibility = View.GONE
            leaf.layout(0, 0, 0, 0)
        }

        var reapplies = 0
        var now = 0L
        DuoHideHold.install(
            surface = "home",
            container = container,
            slots = listOf("wifi", "mobile"),
            reapply = { reapplies++ },
            onVendorFight = {},
            nowMs = { now }
        )
        assertEquals("one listener per owned leaf", 2, DuoHideHold.listenerCountForTest())

        wifi.visibility = View.VISIBLE
        wifi.layout(0, 0, 8, 8)
        mobile.visibility = View.VISIBLE
        mobile.layout(0, 0, 8, 8)
        now += 50
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the burst re-applies once for both leaves", 1, reapplies)
        assertEquals("the burst spends one reassert event", 1, DuoHideHold.reassertsFor(container))
        assertFalse(DuoHideHold.vendorFightFor(container))
        assertEquals("listeners stay registered without a fight", 2, DuoHideHold.listenerCountForTest())
    }

    @Test
    fun `twenty flips in one second stop at three and report the fight once`() {
        val (container, leaf) = tree()
        var reapplies = 0
        var released = 0
        var now = 0L
        DuoHideHold.install(
            surface = "home",
            container = container,
            slots = listOf("wifi"),
            reapply = { reapplies++ },
            onVendorFight = { released++ },
            nowMs = { now }
        )

        repeat(20) {
            flip(leaf)
            now += 10
            shadowOf(Looper.getMainLooper()).idle()
        }

        assertEquals("exactly three re-applies before the fight", 3, reapplies)
        assertEquals("the vendor fight is reported once", 1, released)
        assertEquals("no listener survives the fight", 0, DuoHideHold.listenerCountForTest())
        assertTrue("the container is marked fighting", DuoHideHold.vendorFightFor(container))
        assertEquals("the reported count is capped at three", 3, DuoHideHold.reassertsFor(container))
    }

    @Test
    fun `re-install releases the previous listener set`() {
        val (container, _) = tree()
        DuoHideHold.install("home", container, listOf("wifi"), reapply = {}, onVendorFight = {})
        assertEquals(1, DuoHideHold.listenerCountForTest())

        DuoHideHold.install("home", container, listOf("wifi"), reapply = {}, onVendorFight = {})
        assertEquals("an idempotent re-install leaves exactly one listener", 1, DuoHideHold.listenerCountForTest())

        DuoHideHold.release(container)
        assertEquals(0, DuoHideHold.listenerCountForTest())
    }

    @Test
    fun `release removes every listener for the container`() {
        val (container, _) = tree()
        DuoHideHold.install("home", container, listOf("wifi"), reapply = {}, onVendorFight = {})
        assertEquals(1, DuoHideHold.listenerCountForTest())

        DuoHideHold.release(container)

        assertEquals(0, DuoHideHold.listenerCountForTest())
        assertFalse(DuoHideHold.vendorFightFor(container))
        assertEquals(0, DuoHideHold.reassertsFor(container))
    }
}
