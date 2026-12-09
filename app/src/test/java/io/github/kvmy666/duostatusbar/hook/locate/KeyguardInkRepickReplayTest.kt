package io.github.kvmy666.duostatusbar.hook.locate

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R43-B item 6: the Duo keyguard `ink_zero` candidate must be re-picked once the stock view is laid out.
 *
 * Field shape `/home/abdulkarim/duoStatusBar/.pm/evidence/u1210b/r/
 * 20261209-161352-7795063390995900254/diagnostics-dump.txt:1008`:
 * `stage=duo_host_keyguard state=pending candidate=ComposeView#0xda66692 size=0x0 ... reason=ink_zero`.
 * The keyguard tree in that dump (`view tree (keyguard status bar):`, rows `:134-135`) has
 * `FrameLayout#system_icons_container 89x94` -> `LinearLayout#system_icons 89x69`, and the candidate is
 * the anonymous `ComposeView 0x0` (`:174-175`). u1210c then shows the same keyguard surface going
 * pending -> found for the same pid 21435 seconds later
 * (`.../u1210c/r/20261210-000914-7119175037669701358/diagnostics.txt:1666` pending, `:1708` found with
 * the repicked node, e.g. 59x66). This test proves that re-pick is the locator's existing behaviour; it
 * needs no production change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeyguardInkRepickReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `a pending keyguard compose is re-picked once measured`() {
        repeat(100) { run ->
            val ids = IdRegistry()
            val context = context(ids)

            // Measured keyguard row shape, generic class names only.
            val root = TestFrame(context)
            root.id = ids.id("system_icons_container")
            val row = TestFrame(context)
            row.id = ids.id("system_icons")
            val iconStrip = StandStatusIconContainer(context)
            iconStrip.id = ids.id("statusIcons")
            val compose = StandComposeView(context) // anonymous Compose host, like 0xda66692
            row.addView(iconStrip)
            row.addView(compose)
            root.addView(row)

            place(root, 0, 0, 89, 94)
            place(row, 0, 12, 89, 69)
            place(iconStrip, 0, 0, 89, 69)
            place(compose, 0, 0, 0, 0)

            // First pass: the stock Compose battery has not laid out yet -> ink_zero, still chosen.
            val pending = HostLocator.locate(HostSurface.KEYGUARD, root)
            assertNotNull("run $run: the pending row must be locatable", pending)
            pending!!
            assertSame("run $run: pending row", row, pending.row)
            assertSame("run $run: pending node", compose, pending.node.view)
            assertEquals("run $run: pending ink width", 0, pending.ink.widthPx)
            assertEquals("run $run: pending ink height", 0, pending.ink.heightPx)

            // The view is measured later (59x66, like u1210c); locate must re-pick the same row/node.
            place(compose, 0, 0, 59, 66)
            val repicked = HostLocator.locate(HostSurface.KEYGUARD, root)
            assertNotNull("run $run: the measured row must be locatable", repicked)
            repicked!!
            assertSame("run $run: the re-pick keeps the same row", pending.row, repicked.row)
            assertSame("run $run: the re-pick keeps the same node", pending.node.view, repicked.node.view)
            assertTrue("run $run: ink width must become non-zero", repicked.ink.widthPx > 0)
            assertTrue("run $run: ink height must become non-zero", repicked.ink.heightPx > 0)
            assertEquals("run $run: measured ink width", 59, repicked.ink.widthPx)
            assertEquals("run $run: measured ink height", 66, repicked.ink.heightPx)
        }
    }

    private fun context(ids: IdRegistry): Context {
        val fixed = TestResources(appContext.resources, ids.idToName())
        return TestContext(appContext, fixed)
    }

    private fun place(view: View, left: Int, top: Int, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(left, top, left + width, top + height)
    }

    private class IdRegistry {
        private val ids = LinkedHashMap<String, Int>()
        private var next = 0x7f4b0001

        fun id(name: String): Int = ids.getOrPut(name) { next++ }

        fun idToName(): Map<Int, String> = ids.entries.associate { it.value to it.key }
    }

    @Suppress("DEPRECATION")
    private class TestResources(base: Resources, private val names: Map<Int, String>) :
        Resources(base.assets, base.displayMetrics, base.configuration) {
        override fun getResourceEntryName(id: Int): String = names[id] ?: super.getResourceEntryName(id)
    }

    private class TestContext(base: Context, private val fixed: Resources) : ContextWrapper(base) {
        override fun getResources(): Resources = fixed
    }

    private class TestFrame(context: Context) : FrameLayout(context)

    private class StandStatusIconContainer(context: Context) : FrameLayout(context)

    private class StandComposeView(context: Context) : FrameLayout(context)
}
