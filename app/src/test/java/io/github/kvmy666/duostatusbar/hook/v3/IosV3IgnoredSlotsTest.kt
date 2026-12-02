package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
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
 * R30 fix 1: hide inside the system icon container through its own ignore list.
 *
 * Evidence: oos16 `StatusIconContainer.onMeasure` L278 filters
 * `!mIgnoredSlots.contains(statusIconDisplayable.getSlot())` and `updateStates` L415-416 forces the
 * ignored slot to `visibleState=2`, so a GONE child still reserves width. The phone dump shows the home
 * `statusIcons` at 190 px vs the keyguard 108 px
 * (`/home/abdulkarim/duoStatusBar/.pm/evidence/phone-v3b/sysui-dump.txt:37322/36056/37340`).
 *
 * Fakes below use only the measured shapes: a simple class name ending `StatusIconContainer`, the
 * public `mIgnoredSlots` field and `addIgnoredSlot`/`removeIgnoredSlot` (oos15/16, Pixel A15/A16, One UI
 * 7/8.5), and the AOSP 17 field-only `Set` shape. No vendor/model/SDK literal is claimed here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3IgnoredSlotsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** oos16-shaped container: mutable list plus per-slot add/remove that re-lays out its children. */
    private class IgnoringStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        var layoutRequests: Int = 0

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
            applyWidth()
        }

        fun removeIgnoredSlot(slot: String) {
            if (mIgnoredSlots.remove(slot)) applyWidth()
        }

        override fun requestLayout() {
            super.requestLayout()
            layoutRequests++
        }

        /** The measured proof: the ignored slots shrink the container from 190 px to 108 px. */
        private fun applyWidth() {
            val width = if (mIgnoredSlots.contains("wifi") && mIgnoredSlots.contains("mobile")) {
                108
            } else {
                190
            }
            layout(0, 0, width, 63)
        }
    }

    /** AOSP 17-shaped container: the `Set mIgnoredSlots` field only, no add method. */
    private class FieldOnlyStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableSet<String> = mutableSetOf("alarm_clock")

        var layoutRequested: Boolean = false

        override fun requestLayout() {
            super.requestLayout()
            layoutRequested = true
        }
    }

    private class IgnoredWifiView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "wifi"
    }

    private class IgnoredMobileView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    private fun laid(view: View, width: Int = 8, height: Int = 8): View {
        view.layout(0, 0, width, height)
        return view
    }

    @Test
    fun `ignore list hides wifi and mobile and shrinks 190 to 108`() {
        val container = IgnoringStatusIconContainer(context)
        val wifi = laid(IgnoredWifiView(context))
        val mobileOne = laid(IgnoredMobileView(context))
        val mobileTwo = laid(IgnoredMobileView(context))
        container.addView(wifi)
        container.addView(mobileOne)
        container.addView(mobileTwo)
        container.layout(0, 0, 190, 63)

        val slots = IosV3IgnoredSlots()
        val result = slots.apply(container, listOf("wifi", "mobile", "airplane"))

        assertTrue("the ignore list must accept the two iOS slots", result.applied)
        assertEquals(setOf("wifi", "mobile"), result.addedSlots.toSet())
        assertTrue(container.mIgnoredSlots.contains("wifi"))
        assertTrue(container.mIgnoredSlots.contains("mobile"))
        assertFalse("airplane is always the system's own icon", container.mIgnoredSlots.contains("airplane"))
        assertTrue("pre-existing slots stay", container.mIgnoredSlots.contains("alarm_clock"))
        assertEquals("the ignored slots shrink the measured container", 108, container.width)
        assertTrue("the container is asked to lay out again", container.layoutRequests > 0)

        slots.release(container)

        assertEquals(listOf("alarm_clock"), container.mIgnoredSlots)
        assertEquals("release restores the stock width", 190, container.width)
    }

    @Test
    fun `a second apply tracks only what it added so release leaves vendor slots alone`() {
        val container = IgnoringStatusIconContainer(context)
        container.mIgnoredSlots.add("wifi")
        container.layout(0, 0, 190, 63)

        val slots = IosV3IgnoredSlots()
        val result = slots.apply(container, listOf("wifi", "mobile"))

        assertTrue(result.applied)
        assertEquals("wifi was already ignored, only mobile is ours", listOf("mobile"), result.addedSlots)
        slots.release(container)

        assertTrue("the pre-existing wifi slot is never removed", container.mIgnoredSlots.contains("wifi"))
        assertFalse(container.mIgnoredSlots.contains("mobile"))
    }

    @Test
    fun `the AOSP17 field only shape mutates the Set and releases only its own slots`() {
        val container = FieldOnlyStatusIconContainer(context)
        container.layout(0, 0, 190, 63)

        val slots = IosV3IgnoredSlots()
        val result = slots.apply(container, listOf("wifi", "mobile"))

        assertTrue("AOSP 17 has no add method, the public field must be mutated", result.applied)
        assertEquals(setOf("wifi", "mobile"), container.mIgnoredSlots - "alarm_clock")
        assertTrue("a field mutation still asks for a layout", container.layoutRequested)

        container.layoutRequested = false
        slots.release(container)
        assertEquals(setOf("alarm_clock"), container.mIgnoredSlots)
        assertTrue("release asks for a layout", container.layoutRequested)
    }

    @Test
    fun `airplane alone is refused and never added`() {
        val container = IgnoringStatusIconContainer(context)
        val slots = IosV3IgnoredSlots()

        val result = slots.apply(container, listOf("airplane"))

        assertFalse(result.applied)
        assertEquals("airplane_refused", result.reason)
        assertFalse(container.mIgnoredSlots.contains("airplane"))
    }

    @Test
    fun `a container without the field or methods reports the view fallback`() {
        val container = LinearLayout(context)
        val slots = IosV3IgnoredSlots()

        val result = slots.apply(container, listOf("wifi"))

        assertFalse(result.applied)
        assertEquals("container_without_ignored_slots", result.reason)
        assertEquals("view", result.route)
    }

    @Test
    fun `the slot reader prefers getSlot and falls back to the slot fields`() {
        assertSame("wifi", IosV3IgnoredSlots.readSlot(laid(IgnoredWifiView(context))))
        assertSame("mobile", IosV3IgnoredSlots.readSlot(laid(IgnoredMobileView(context))))

        val fieldOnly = FieldSlotView(context).apply { mSlot = "wifi" }
        assertEquals("wifi", IosV3IgnoredSlots.readSlot(fieldOnly))

        val plain = laid(View(context))
        assertEquals(null, IosV3IgnoredSlots.readSlot(plain))
    }

    private class FieldSlotView(context: Context) : View(context) {
        @JvmField
        var mSlot: String? = null
    }

    /** HyperOS2-shaped: `setIgnoredSlots(List)` only, so the current slots cannot be read. */
    private class SetterOnlyStatusIconContainer(context: Context) : FrameLayout(context) {
        var setterCalls: Int = 0

        fun setIgnoredSlots(slots: List<String>) {
            setterCalls++
        }
    }

    /** Method-only container with no readable field: an add would silently drop the vendor's slots. */
    private class AddMethodOnlyStatusIconContainer(context: Context) : FrameLayout(context) {
        val added: MutableList<String> = mutableListOf()
        var addCalls: Int = 0

        fun addIgnoredSlot(slot: String) {
            addCalls++
            added += slot
        }
    }

    /** Adds the first slot, then throws on the next one, so a partial add must be rolled back. */
    private class FailingAddStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")
        var removeCalls: Int = 0

        fun addIgnoredSlot(slot: String) {
            if (slot == "mobile") throw IllegalStateException("add boom")
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            removeCalls++
            mIgnoredSlots.remove(slot)
        }
    }

    @Test
    fun `a setter only container with no readable field is never mutated`() {
        // R30 review fix 2: building the union from only wifi/mobile would drop the vendor's own slots.
        val container = SetterOnlyStatusIconContainer(context)
        val slots = IosV3IgnoredSlots()

        val result = slots.apply(container, listOf("wifi"))

        assertFalse("an unreadable list must not be overwritten", result.applied)
        assertEquals("unknown_existing", result.reason)
        assertEquals("view", result.route)
        assertEquals("the setter must never run", 0, container.setterCalls)
    }

    @Test
    fun `a method only container with no readable field is never mutated`() {
        val container = AddMethodOnlyStatusIconContainer(context)
        val slots = IosV3IgnoredSlots()

        val result = slots.apply(container, listOf("wifi", "mobile"))

        assertFalse("an unreadable list must not be added to", result.applied)
        assertEquals("unknown_existing", result.reason)
        assertEquals("view", result.route)
        assertEquals("no add method may run", 0, container.addCalls)
        assertTrue(container.added.isEmpty())
    }

    @Test
    fun `a partial add failure rolls back the slots it already added`() {
        val container = FailingAddStatusIconContainer(context)
        val slots = IosV3IgnoredSlots()

        val result = slots.apply(container, listOf("wifi", "mobile"))

        assertFalse(result.applied)
        assertEquals("mutation_failed", result.reason)
        assertTrue("a rolled back slot is not tracked as ours", result.addedSlots.isEmpty())
        assertEquals("the already-added slot is removed", 1, container.removeCalls)
        assertFalse("wifi is not left behind", container.mIgnoredSlots.contains("wifi"))
        assertTrue("a pre-existing slot is never removed", container.mIgnoredSlots.contains("alarm_clock"))

        slots.release(container)
        assertTrue("nothing is tracked, so release is a no-op", container.mIgnoredSlots.contains("alarm_clock"))
    }
}
