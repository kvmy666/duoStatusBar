package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R-HIDE (design §11): the Duo-side container ignore list accepts every user `slot:` key, refuses
 * airplane, tracks exactly what it added and restores it. `IosV3IgnoredSlots` is untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIgnoredSlotsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** The measured oos16 shape: mutable list plus per-slot add/remove. */
    private class IgnoringStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        var layoutRequests: Int = 0

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }

        override fun requestLayout() {
            super.requestLayout()
            layoutRequests++
        }
    }

    /** The AOSP 17 field-only shape: a `Set mIgnoredSlots` field and no add/remove method. */
    private class FieldOnlyStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableSet<String> = mutableSetOf("alarm_clock")
    }

    private class SlotView(context: Context, private val slot: String) : FrameLayout(context) {
        fun getSlot(): String = slot
    }

    @Before
    fun setUp() {
        DuoIgnoredSlots.resetReflectionCacheForTest()
    }

    @Test
    fun `arbitrary user slots are added and only those are restored`() {
        val container = IgnoringStatusIconContainer(context)
        container.addView(SlotView(context, "wifi"))
        container.addView(SlotView(context, "mobile"))
        container.addView(SlotView(context, "bluetooth"))
        container.addView(SlotView(context, "volte"))

        val ignored = DuoIgnoredSlots()
        val result = ignored.apply(container, listOf("wifi", "mobile", "bluetooth", "volte"))

        assertTrue(result.applied)
        assertEquals("add_slot", result.route)
        assertEquals(setOf("wifi", "mobile", "bluetooth", "volte"), result.addedSlots.toSet())
        assertTrue(container.mIgnoredSlots.containsAll(listOf("wifi", "mobile", "bluetooth", "volte")))
        assertTrue("pre-existing vendor slots stay", container.mIgnoredSlots.contains("alarm_clock"))

        ignored.release(container)
        assertEquals(listOf("alarm_clock"), container.mIgnoredSlots)
    }

    @Test
    fun `airplane is refused and never claimed`() {
        val container = IgnoringStatusIconContainer(context)
        val ignored = DuoIgnoredSlots()

        val onlyPlane = ignored.apply(container, listOf("airplane"))
        assertFalse(onlyPlane.applied)
        assertEquals("airplane_refused", onlyPlane.reason)
        assertTrue(onlyPlane.addedSlots.isEmpty())
        assertFalse(container.mIgnoredSlots.contains("airplane"))

        val mixed = ignored.apply(container, listOf("wifi", "airplane"))
        assertTrue(mixed.applied)
        assertEquals(listOf("wifi"), mixed.addedSlots)
        assertFalse(container.mIgnoredSlots.contains("airplane"))

        ignored.release(container)
        assertEquals(listOf("alarm_clock"), container.mIgnoredSlots)
    }

    @Test
    fun `the field-only container shape is supported`() {
        val container = FieldOnlyStatusIconContainer(context)
        val ignored = DuoIgnoredSlots()

        val result = ignored.apply(container, listOf("bluetooth", "volume"))
        assertTrue(result.applied)
        assertEquals("field", result.route)
        assertTrue(container.mIgnoredSlots.containsAll(listOf("bluetooth", "volume")))

        ignored.release(container)
        assertEquals(setOf("alarm_clock"), container.mIgnoredSlots)
    }

    @Test
    fun `the weak identity map never leaks one container into another`() {
        val first = IgnoringStatusIconContainer(context)
        val second = IgnoringStatusIconContainer(context)
        val ignored = DuoIgnoredSlots()

        ignored.apply(first, listOf("bluetooth"))
        assertTrue(first.mIgnoredSlots.contains("bluetooth"))
        assertFalse("a sibling container is untouched", second.mIgnoredSlots.contains("bluetooth"))

        ignored.release(second)
        assertTrue("releasing a container we never touched is a no-op", first.mIgnoredSlots.contains("bluetooth"))

        ignored.release(first)
        assertEquals(listOf("alarm_clock"), first.mIgnoredSlots)
    }

    @Test
    fun `reflection is cached per class so a second apply does no new scan`() {
        val container = IgnoringStatusIconContainer(context)
        val ignored = DuoIgnoredSlots()

        ignored.apply(container, listOf("bluetooth"))
        val afterFirst = DuoIgnoredSlots.reflectionScanCountForTest()
        ignored.release(container)

        ignored.apply(container, listOf("volte"))
        val afterSecond = DuoIgnoredSlots.reflectionScanCountForTest()
        assertEquals("the second apply is a map hit", afterFirst, afterSecond)
    }

    @Test
    fun `only slot keys parse and an occurrence suffix is dropped`() {
        val parsed = DuoHideSlots.parse("slot:mobile#2, slot:volte, id:battery, class:Clock")
        assertEquals(listOf("mobile", "volte"), parsed.slots)
        assertTrue("id:/class: keys are reported unsupported", parsed.unsupported)

        val clean = DuoHideSlots.parse("slot:bluetooth;slot:volume")
        assertEquals(listOf("bluetooth", "volume"), clean.slots)
        assertFalse(clean.unsupported)
    }

    @Test
    fun `scan reads every supported slot except airplane`() {
        val container = IgnoringStatusIconContainer(context)
        container.addView(SlotView(context, "bluetooth"))
        container.addView(SlotView(context, "airplane"))
        container.addView(SlotView(context, "volume"))

        val slots = DuoHideSlots.scan(container)
        assertTrue(slots.contains("bluetooth"))
        assertTrue(slots.contains("volume"))
        assertFalse("airplane is never scanned as a hide target", slots.contains("airplane"))
    }

    @Test
    fun `a plain view group reports no ignore-list API`() {
        val plain = FrameLayout(context)
        assertFalse(DuoIgnoredSlots.supports(plain))
        assertFalse(DuoIgnoredSlots().apply(plain, listOf("wifi")).applied)
    }
}
