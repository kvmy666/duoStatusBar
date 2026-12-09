package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R43-C: [IosSlotInventory.ScanCursor] must produce exactly the same [IosScan] as the direct scan
 * when driven in arbitrary slices, and a zero-budget slice must not complete.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosInventoryCursorTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    class FakeWifiView(context: Context) : View(context) {
        fun getSlot(): String = "wifi"
    }

    class FakeBatteryView(context: Context) : View(context) {
        fun getSlot(): String = "battery"
    }

    class FakeSignalView(context: Context) : View(context)

    class FakeMobileCompositeView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "mobile"
    }

    class Fake_mobile_type_View(context: Context) : ImageView(context)

    class FakeSingleBindableStatusBarComposeIconView(context: Context) : View(context) {
        fun getSlot(): String = "wifi"
    }

    class DuoFakeBatteryView(context: Context) : View(context) {
        fun getSlot(): String = "battery"
    }

    /** A clock that advances one nanosecond on every read, so a deadline is a node budget. */
    private class FakeClock {
        var nanos = 0L
        fun now(): Long = nanos.also { nanos += 1L }
    }

    @After
    fun tearDown() {
        IosDiagState.resetForTest()
    }

    /** The measured shapes plus enough leaves to truncate, a data row, Compose and an ignored view. */
    private fun tree(): FrameLayout {
        val root = FrameLayout(context)
        root.addView(FakeWifiView(context))
        val mobile = FakeMobileCompositeView(context)
        mobile.addView(Fake_mobile_type_View(context))
        root.addView(mobile)
        root.addView(FakeBatteryView(context))
        root.addView(DuoFakeBatteryView(context))
        root.addView(FakeSingleBindableStatusBarComposeIconView(context))
        repeat(20) { root.addView(FakeSignalView(context)) }
        return root
    }

    @Test
    fun `a cursor driven in two arbitrary slices equals the direct scan`() {
        val root = tree()
        val direct = IosSlotInventory.scan("home", root)
        assertTrue("the fixture must truncate: total=${direct.total}", direct.truncated)

        val clock = FakeClock()
        val cursor = IosSlotInventory.ScanCursor("home", root, clock::now)
        assertFalse("the first slice must not complete the walk", cursor.advance(5L))

        val rest = cursor.advance(Long.MAX_VALUE)
        assertTrue("the remaining budget must complete the walk", rest)

        assertEquals(direct, cursor.finish())
    }

    @Test
    fun `a zero budget slice does not complete`() {
        val clock = FakeClock()
        val cursor = IosSlotInventory.ScanCursor("home", tree(), clock::now)
        assertFalse("a zero budget must not complete", cursor.advance(clock.now()))
    }

    @Test
    fun `a direct scan keeps its truncation data row compose and ignore facts`() {
        val direct = IosSlotInventory.scan("home", tree())
        assertEquals(16, direct.slots.size)
        assertTrue(direct.total > 16)
        assertTrue(direct.truncated)
        assertTrue("a mobile composite adds a data row", direct.slots.any { it.fact.role == "data" })
        assertTrue("a compose host yields a compose fact", direct.compose.isNotEmpty())
        assertFalse(
            "a Duo-owned view is never listed",
            direct.slots.any { it.view is DuoFakeBatteryView }
        )
    }
}
