package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R31d fix 1: the birth classifier and its burst coalescing, without Xposed.
 *
 * The production `View.onAttachedToWindow` hook cannot run in-process here; these tests cover the
 * classification table (measured ids, battery classes, the id substring) and the one-callback-per-burst
 * rule the hook delegates to.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3BirthWatcherTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var births = 0

    @Before
    fun setUp() {
        IosV3BirthWatcher.resetForTest()
        births = 0
    }

    @After
    fun tearDown() {
        IosV3BirthWatcher.resetForTest()
    }

    /** Binds a callback; the hook itself fails under Robolectric and only the callback path is used. */
    private fun install() {
        IosV3BirthWatcher.install(context.classLoader) { births++ }
    }

    /** A view whose id answers [name] through the fixture resources, like the production entry name. */
    private fun viewWithName(id: Int, name: String): View {
        val fixed = FixedResourcesContext(
            context,
            NamedResources(context.resources, mapOf(id to name))
        )
        return View(fixed).apply { this.id = id }
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a measured battery id is a birth`() {
        install()
        val battery = viewWithName(0x7f0a0e01, "batteryRemainingIcon")

        assertTrue(IosV3BirthWatcher.handleForTest(battery))
        idle()

        assertEquals(1, births)
    }

    @Test
    fun `a quick qs id is a birth`() {
        install()
        val quick = viewWithName(0x7f0a0e02, "quick_qs_status_icons")

        assertTrue(IosV3BirthWatcher.handleForTest(quick))
        idle()

        assertEquals(1, births)
    }

    @Test
    fun `a battery implementation class is a birth`() {
        install()
        val battery = BatteryMeterView(context)

        assertTrue(IosV3BirthWatcher.handleForTest(battery))
        idle()

        assertEquals(1, births)
    }

    @Test
    fun `an unrelated id is not a birth`() {
        install()
        val unrelated = viewWithName(0x7f0a0e03, "wifi")

        assertFalse(IosV3BirthWatcher.handleForTest(unrelated))
        idle()

        assertEquals(0, births)
    }

    @Test
    fun `two attaches in one burst coalesce to one callback`() {
        install()
        val battery = viewWithName(0x7f0a0e04, "battery")
        val quick = viewWithName(0x7f0a0e05, "quick_qs_status_icons")

        assertTrue(IosV3BirthWatcher.handleForTest(battery))
        assertTrue("the second attach folds into the queued burst", IosV3BirthWatcher.handleForTest(quick))
        idle()

        assertEquals(1, births)
    }

    @Test
    fun `reset clears the seen views and the pending burst`() {
        install()
        val battery = viewWithName(0x7f0a0e06, "battery")
        assertTrue(IosV3BirthWatcher.handleForTest(battery))
        idle()
        assertEquals(1, births)

        IosV3BirthWatcher.resetForTest()
        births = 0
        install()

        assertTrue("the same view is a birth again after reset", IosV3BirthWatcher.handleForTest(battery))
        idle()
        assertEquals(1, births)
    }

    // R31f: the birth signal is surface-agnostic; the row's role is learned from panel behaviour.

    @Test
    fun `a simple qs shade battery still triggers a birth`() {
        val fixed = FixedResourcesContext(
            context,
            NamedResources(
                context.resources,
                mapOf(SIMPLE_ID to "simple_qs_footer", QS_ID to "quick_qs_status_icons")
            )
        )
        val window = FrameLayout(fixed)
        val simple = OplusQSSimpleHeader(fixed).apply { id = SIMPLE_ID }
        val quick = AttachedFrameLayout(fixed).apply { id = QS_ID }
        val battery = BatteryMeterView(fixed)
        quick.addView(battery)
        simple.addView(quick)
        window.addView(simple)

        var births = 0
        IosV3BirthWatcher.install(context.classLoader) { births++ }
        assertTrue(IosV3BirthWatcher.handleForTest(battery))
        idle()
        assertEquals(1, births)
    }

    @Test
    fun `an unrelated view is not a birth`() {
        install()
        val unrelated = viewWithName(0x7f0a0e12, "wifi")

        assertFalse(IosV3BirthWatcher.handleForTest(unrelated))
        idle()
        assertEquals(0, births)
    }

    private companion object {
        const val SIMPLE_ID = 0x7f0a0e10
        const val QS_ID = 0x7f0a0e11
    }
}
