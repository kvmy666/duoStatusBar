package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * L11: [DuoIconHost.hasBox] is the readiness gate for hiding the stock icons. A view with a size but
 * an INVISIBLE/GONE ancestor is not shown, and hiding the stock icons then would leave a blank strip,
 * so readiness must require [View.isShown] on top of the size and attachment checks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostBoxTest {

    private val activity: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun content(): FrameLayout {
        val root = FrameLayout(activity)
        activity.setContentView(root)
        root.layout(0, 0, 200, 100)
        return root
    }

    private fun child(parent: FrameLayout, size: Int = 50): View =
        View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(size, size)
            parent.addView(this)
            layout(0, 0, size, size)
        }

    private class DuoOrphanView(context: Context) : View(context)

    private class DuoOwnedView(context: Context) : View(context)

    @Test
    fun `removeOrphanDuoViews removes unowned Duo children only`() {
        val parent = content()
        val orphan = DuoOrphanView(activity)
        val owned = DuoOwnedView(activity)
        val normal = View(activity)
        parent.addView(orphan)
        parent.addView(owned)
        parent.addView(normal)

        val removed = DuoIconHost.removeOrphanDuoViews(parent, listOf(owned))

        assertEquals(1, removed)
        assertNull("the orphan Duo view is removed", orphan.parent)
        assertSame("an owned Duo view is kept", parent, owned.parent)
        assertSame("a normal child is kept", parent, normal.parent)
    }

    @Test
    fun `a shown laid out child has a box`() {
        val parent = content()
        val child = child(parent)

        assertTrue(DuoIconHost.hasBox(child))
        assertTrue(DuoIconHost.hasDrawableBox(child))
    }

    @Test
    fun `an invisible ancestor removes the box`() {
        val parent = content()
        val child = child(parent)

        parent.visibility = View.INVISIBLE

        assertFalse(DuoIconHost.hasBox(child))
        assertFalse(DuoIconHost.hasDrawableBox(child))
    }

    @Test
    fun `a detached child has no box`() {
        val parent = content()
        val child = child(parent)

        parent.removeView(child)

        assertFalse(DuoIconHost.hasBox(child))
        assertFalse(DuoIconHost.hasDrawableBox(child))
    }

    @Test
    fun `a zero sized child has no box`() {
        val parent = content()
        val child = View(activity)
        parent.addView(child)
        child.layout(0, 0, 0, 0)

        assertFalse(DuoIconHost.hasBox(child))
        assertFalse(DuoIconHost.hasDrawableBox(child))
    }

    @Test
    fun `alpha decides whether there is ink`() {
        val parent = content()
        val child = child(parent)
        child.alpha = 0f

        assertTrue(DuoIconHost.hasBox(child))
        assertFalse(DuoIconHost.hasDrawableBox(child))

        child.alpha = 1f
        assertTrue(DuoIconHost.hasDrawableBox(child))
    }

    /**
     * The fallback decision is wider than [DuoIconHost.hasBox], which stays strict: a not-shown but
     * attached bar is pending, never a bind failure. The rule is renderer-independent (R22 BUG-3):
     * Canvas used to be held to the strict rule and lost its box while the bar was not shown.
     * Evidence: the 2026-11-27 reports, where Rive bound before the main bar was shown, and the R21
     * Canvas 0x0 / anti-thrash restore.
     */
    @Test
    fun `a not-shown attached element defers the box judgement for every renderer`() {
        assertTrue(
            DuoIconHost.attachBoxAcceptable(
                parentOk = true, hasBox = false, shown = false, attached = true, deferHidden = true
            )
        )
        assertTrue(
            DuoIconHost.attachBoxAcceptable(
                parentOk = true, hasBox = true, shown = false, attached = true, deferHidden = true
            )
        )
        assertTrue(
            DuoIconHost.attachBoxAcceptable(
                parentOk = true, hasBox = true, shown = true, attached = true, deferHidden = true
            )
        )
        assertFalse(
            "shown 0x0 still falls back",
            DuoIconHost.attachBoxAcceptable(
                parentOk = true, hasBox = false, shown = true, attached = true, deferHidden = true
            )
        )
        assertFalse(
            "a wrong parent is never accepted",
            DuoIconHost.attachBoxAcceptable(
                parentOk = false, hasBox = true, shown = false, attached = true, deferHidden = true
            )
        )
        assertFalse(
            "a detached element is not deferred",
            DuoIconHost.attachBoxAcceptable(
                parentOk = true, hasBox = false, shown = false, attached = false, deferHidden = true
            )
        )
        assertTrue(
            "Canvas defers exactly like Rive when attached and not shown (R22 BUG-3)",
            DuoIconHost.attachBoxAcceptable(
                parentOk = true, hasBox = false, shown = false, attached = true, deferHidden = false
            )
        )
        assertFalse(
            "a shown 0x0 Canvas still fails",
            DuoIconHost.attachBoxAcceptable(
                parentOk = true, hasBox = false, shown = true, attached = true, deferHidden = false
            )
        )
    }

    @Test
    fun `the unready guard removes only a never-bound element with no box`() {
        assertFalse(
            "a ready element is never removed",
            DuoIconHost.shouldRemoveUnready(isReady = true, attached = false, width = 0, height = 0)
        )
        assertTrue(
            "never bound and detached",
            DuoIconHost.shouldRemoveUnready(isReady = false, attached = false, width = 50, height = 50)
        )
        assertTrue(
            "never bound and attached with no box",
            DuoIconHost.shouldRemoveUnready(isReady = false, attached = true, width = 0, height = 0)
        )
        assertFalse(
            "a boxed element is left to the bound callbacks",
            DuoIconHost.shouldRemoveUnready(isReady = false, attached = true, width = 50, height = 50)
        )
        assertFalse(
            "a ready element with no box is left alone",
            DuoIconHost.shouldRemoveUnready(isReady = true, attached = true, width = 0, height = 0)
        )
        assertFalse(
            "one positive dimension still counts as a box",
            DuoIconHost.shouldRemoveUnready(isReady = false, attached = true, width = 50, height = 0)
        )
    }

    @Test
    fun `liveSlotSurface accepts a same-window match and rejects a cross-window one`() {
        // Review scenario: a stock container was re-pointed to the new target while the element stayed
        // attached in the older rotation window. Adopting that slot would hide the target's stock icons
        // with a view that draws in the dead window.
        assertTrue(
            "container-only in the same window",
            liveSlotSurface(
                containerMatch = true, stockMatch = false, elementAttached = true, sameWindow = true
            )
        )
        assertTrue(
            "stock-only in the same window (overlay case)",
            liveSlotSurface(
                containerMatch = false, stockMatch = true, elementAttached = true, sameWindow = true
            )
        )
        assertFalse(
            "either match in the older rotation window",
            liveSlotSurface(
                containerMatch = true, stockMatch = true, elementAttached = true, sameWindow = false
            )
        )
        assertFalse(
            "detached element",
            liveSlotSurface(
                containerMatch = true, stockMatch = true, elementAttached = false, sameWindow = true
            )
        )
        assertFalse(
            "no container/stock match",
            liveSlotSurface(
                containerMatch = false, stockMatch = false, elementAttached = true, sameWindow = true
            )
        )
    }
}
