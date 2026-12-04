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

    /** A getter that throws once must not escape [IosV3IgnoredSlots.readSlot]. */
    private class ThrowingSlotView(context: Context) : View(context) {
        @Suppress("unused")
        fun getSlot(): String = throw IllegalStateException("slot boom")
    }

    // A2/A1 proof: every reflection lookup is cached per Class, positive and negative, so after one
    // warm read a hot row walk makes no further `declaredFields`/`declaredMethods` reads and never
    // creates a NoSuch*Exception.
    @Test
    fun `readSlot reflection is cached per class after the first call`() {
        IosV3IgnoredSlots.resetReflectionCacheForTest()

        val getSlot = IgnoredWifiView(context)
        assertEquals("wifi", IosV3IgnoredSlots.readSlot(getSlot))
        val afterGetSlot = IosV3IgnoredSlots.reflectionScanCountForTest()
        assertTrue("the first read must resolve the class shape", afterGetSlot > 0)
        repeat(50) { assertEquals("wifi", IosV3IgnoredSlots.readSlot(getSlot)) }
        assertEquals(
            "a warm getSlot view must not scan again",
            afterGetSlot,
            IosV3IgnoredSlots.reflectionScanCountForTest()
        )

        val mSlot = FieldSlotView(context).apply { this.mSlot = "mobile" }
        assertEquals("mobile", IosV3IgnoredSlots.readSlot(mSlot))
        val afterMSlot = IosV3IgnoredSlots.reflectionScanCountForTest()
        assertTrue("the first field read must resolve the class shape", afterMSlot > afterGetSlot)
        repeat(50) { assertEquals("mobile", IosV3IgnoredSlots.readSlot(mSlot)) }
        assertEquals(
            "a warm mSlot view must not scan again",
            afterMSlot,
            IosV3IgnoredSlots.reflectionScanCountForTest()
        )

        val plain = View(context)
        assertEquals(null, IosV3IgnoredSlots.readSlot(plain))
        val afterPlain = IosV3IgnoredSlots.reflectionScanCountForTest()
        repeat(50) { assertEquals(null, IosV3IgnoredSlots.readSlot(plain)) }
        assertEquals(
            "a cached negative must not scan again",
            afterPlain,
            IosV3IgnoredSlots.reflectionScanCountForTest()
        )

        val throwing = ThrowingSlotView(context)
        assertEquals(null, IosV3IgnoredSlots.readSlot(throwing))
        val afterThrowing = IosV3IgnoredSlots.reflectionScanCountForTest()
        repeat(50) { assertEquals(null, IosV3IgnoredSlots.readSlot(throwing)) }
        assertEquals(
            "an exception on invoke must not force a rescan",
            afterThrowing,
            IosV3IgnoredSlots.reflectionScanCountForTest()
        )
    }

    // `supports()` used to run seven uncached scans per call from every row-walk step.
    @Test
    fun `supports reflection is cached per container class`() {
        IosV3IgnoredSlots.resetReflectionCacheForTest()

        val container = IgnoringStatusIconContainer(context)
        assertTrue(IosV3IgnoredSlots.supports(container))
        val warm = IosV3IgnoredSlots.reflectionScanCountForTest()
        assertTrue("the first probe must resolve the class shape", warm > 0)
        repeat(50) { assertTrue(IosV3IgnoredSlots.supports(container)) }
        assertEquals(
            "a warm supported container must not scan again",
            warm,
            IosV3IgnoredSlots.reflectionScanCountForTest()
        )

        val plain = LinearLayout(context)
        assertFalse(IosV3IgnoredSlots.supports(plain))
        val afterPlain = IosV3IgnoredSlots.reflectionScanCountForTest()
        repeat(50) { assertFalse(IosV3IgnoredSlots.supports(plain)) }
        assertEquals(
            "a cached unsupported container must not scan again",
            afterPlain,
            IosV3IgnoredSlots.reflectionScanCountForTest()
        )
    }

    // R31i: the row container must be found while the row is INVISIBLE/alpha 0 and its leaves are
    // GONE/0x0, because the host is created before the header is shown.
    @Test
    fun `findRowContainer sees a hidden row and its unmeasured leaves`() {
        val row = LinearLayout(context).apply {
            visibility = View.INVISIBLE
            alpha = 0f
        }
        val container = IgnoringStatusIconContainer(context)
        val wifi = IgnoredWifiView(context).apply { visibility = View.GONE }
        val mobile = IgnoredMobileView(context).apply { visibility = View.GONE }
        container.addView(wifi)
        container.addView(mobile)
        row.addView(container)
        container.layout(0, 0, 0, 0)

        assertSame("a hidden row still owns its ignore-list container", container, IosV3IgnoredSlots.findRowContainer(row))
    }

    @Test
    fun `findRowContainer prefers the container holding both slots`() {
        val row = LinearLayout(context)
        val wifiOnly = IgnoringStatusIconContainer(context)
        val both = IgnoringStatusIconContainer(context)
        wifiOnly.addView(IgnoredWifiView(context))
        both.addView(IgnoredWifiView(context))
        both.addView(IgnoredMobileView(context))
        row.addView(wifiOnly)
        row.addView(both)

        assertSame("the later container with both leaves wins", both, IosV3IgnoredSlots.findRowContainer(row))
    }

    @Test
    fun `findRowContainer returns the nearest supported container when no single one holds both`() {
        val row = LinearLayout(context)
        val outer = IgnoringStatusIconContainer(context)
        val nested = IgnoringStatusIconContainer(context)
        outer.addView(IgnoredWifiView(context))
        nested.addView(IgnoredMobileView(context))
        outer.addView(nested)
        row.addView(outer)

        assertSame("breadth-first finds the outer container first", outer, IosV3IgnoredSlots.findRowContainer(row))
    }

    @Test
    fun `findRowContainer returns null without a supported container`() {
        val row = LinearLayout(context)
        row.addView(LinearLayout(context).apply {
            addView(IgnoredWifiView(context))
            addView(IgnoredMobileView(context))
        })

        assertEquals(null, IosV3IgnoredSlots.findRowContainer(row))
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

    /** Plural add adds the first slot, then throws: a partial plural mutation must be tracked. */
    private class FailingPluralStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")
        var removeCalls: Int = 0

        fun addIgnoredSlots(slots: List<String>) {
            for ((index, slot) in slots.withIndex()) {
                if (index == 1) throw IllegalStateException("plural boom")
                if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
            }
        }

        fun removeIgnoredSlot(slot: String) {
            removeCalls++
            mIgnoredSlots.remove(slot)
        }
    }

    /** A mutable list whose addAll commits one element and then throws. */
    private class ExplodingAddCollection(
        private val backing: MutableList<String>
    ) : AbstractMutableList<String>() {
        override val size: Int get() = backing.size
        override fun get(index: Int): String = backing[index]
        override fun add(index: Int, element: String) {
            backing.add(index, element)
        }

        override fun removeAt(index: Int): String = backing.removeAt(index)
        override fun set(index: Int, element: String): String = backing.set(index, element)

        override fun addAll(elements: Collection<String>): Boolean {
            backing.add(elements.first())
            throw IllegalStateException("field boom")
        }
    }

    /** Field-only container whose field addAll partially mutates and then throws. */
    private class FailingFieldStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = ExplodingAddCollection(mutableListOf("alarm_clock"))
    }

    @Test
    fun `a plural add failure tracks the attempted slots so release removes them`() {
        // B2: addIgnoredSlots(List) may commit part of the list before throwing; those attempted slots
        // must reach `addedSlots` so release() retries them, never silently staying in the vendor list.
        val container = FailingPluralStatusIconContainer(context)
        val slots = IosV3IgnoredSlots()

        val result = slots.apply(container, listOf("wifi", "mobile"))

        assertFalse(result.applied)
        assertEquals("mutation_failed", result.reason)
        assertEquals("add_slots", result.route)
        assertEquals(
            "every attempted slot is tracked for release",
            setOf("wifi", "mobile"),
            result.addedSlots.toSet()
        )
        assertTrue("the committed slot stays until release", container.mIgnoredSlots.contains("wifi"))

        slots.release(container)

        assertEquals(
            "release removes what the failed plural add left",
            listOf("alarm_clock"),
            container.mIgnoredSlots
        )
        assertTrue("a pre-existing slot is never removed", container.mIgnoredSlots.contains("alarm_clock"))
    }

    @Test
    fun `a field add failure tracks the attempted slots so release removes them`() {
        // B2: the public-field path may also partially insert before addAll throws.
        val container = FailingFieldStatusIconContainer(context)
        val slots = IosV3IgnoredSlots()

        val result = slots.apply(container, listOf("wifi", "mobile"))

        assertFalse(result.applied)
        assertEquals("mutation_failed", result.reason)
        assertEquals("field", result.route)
        assertEquals(
            "every attempted slot is tracked for release",
            setOf("wifi", "mobile"),
            result.addedSlots.toSet()
        )
        assertTrue("the committed slot stays until release", container.mIgnoredSlots.contains("wifi"))

        slots.release(container)

        assertEquals(
            "release removes what the failed field addAll left",
            listOf("alarm_clock"),
            container.mIgnoredSlots
        )
    }
}
