package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Blocker 2: the shade header is built before the panel opens, and its icon area is 0x0/GONE until the
 * panel expands (`B/03-shade/logcat-DuoSB.txt:146-157`: `shade_header_system_icons 136x63 vis=0`,
 * `split_shade_status_bar vis=4`). The trigger must wait for a real box instead of attaching once in a
 * `post`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShadeHeaderTriggerTest {

    private val activity: Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun attachedRoot(): FrameLayout {
        val root = FrameLayout(activity)
        activity.setContentView(root)
        root.layout(0, 0, 400, 200)
        return root
    }

    private fun header(root: View?, visibility: Int = View.VISIBLE): View =
        View(activity).apply {
            this.visibility = visibility
            if (root is FrameLayout) root.addView(this)
            layout(0, 0, if (visibility == View.VISIBLE) 120 else 0, if (visibility == View.VISIBLE) 60 else 0)
        }

    @Test
    fun `a hidden 0x0 header fires once when it becomes shown and laid out`() {
        val root = attachedRoot()
        val view = header(root, View.INVISIBLE)
        var calls = 0
        val trigger = ShadeHeaderTrigger(view) { calls++ }
        trigger.arm()
        assertEquals(0, calls)

        view.visibility = View.VISIBLE
        view.layout(0, 0, 120, 60)
        assertEquals("the first real layout must attach", 1, calls)

        // The listeners are gone and the one-shot latch holds: further dispatch/layout does nothing.
        view.viewTreeObserver.dispatchOnPreDraw()
        view.layout(0, 0, 120, 60)
        view.visibility = View.INVISIBLE
        view.visibility = View.VISIBLE
        view.layout(0, 0, 120, 60)
        assertEquals("attach must not run twice", 1, calls)
    }

    @Test
    fun `a detached header never fires`() {
        val view = View(activity)
        view.layout(0, 0, 120, 60)
        var calls = 0
        val trigger = ShadeHeaderTrigger(view) { calls++ }
        trigger.arm()

        view.viewTreeObserver.dispatchOnPreDraw()
        view.layout(0, 0, 120, 60)
        assertEquals("an unattached view has no usable box", 0, calls)
    }

    @Test
    fun `an already-ready header fires on the first pre-draw`() {
        val root = attachedRoot()
        val view = header(root)
        var calls = 0
        val trigger = ShadeHeaderTrigger(view) { calls++ }
        trigger.arm()

        view.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(1, calls)
    }

    /**
     * Source-level: the panel-expansion callback is the trigger that failed to exist on the first open
     * (`A/shade-diagnosis/logcat-shade-attached.txt:68,501,518-523`: no attach until 20:37:56).
     */
    @Test
    fun `panel expansion re-arms the shade attach`() {
        val hook = sourceCode("DuoHook.kt")
        assertTrue(
            "the covered branch must still attach the extra bars for a live legacy host",
            hook.contains("shadeRoot?.let { root ->") &&
                hook.contains("attachExtraBars(root)")
        )
        assertTrue(
            "the covered branch must reset the bounded retry (A logcat-shade-attached.txt:501-523)",
            hook.contains("legacyHost.rearmShadeAttach(header, root)")
        )
        assertTrue(
            "P2d: the Duo branch itself is one O(1) panel flag callback",
            hook.contains("duoRuntime?.onPanelOpen(covered)")
        )
        assertTrue(
            "the captured header must use the readiness trigger",
            hook.contains("armShadeHeaderTrigger(view)")
        )
        assertEquals(
            "both header capture paths must be wired to the trigger",
            2,
            hook.split("armShadeHeaderTrigger(view)").size - 1
        )
        assertTrue(
            "rearmShadeAttach must reset the retry before scheduling it",
            sourceCode("DuoIconHost.kt").contains(
                "fun rearmShadeAttach(header: View, window: View?) {\n" +
                    "        clearShadeRetry()\n" +
                    "        scheduleShadeRetry(header, window)"
            )
        )
    }

    /** Reads a hook source file with line comments stripped, so a comment cannot pass the check. */
    private fun sourceCode(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$name not found from ${File(".").absolutePath}")
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }
}
