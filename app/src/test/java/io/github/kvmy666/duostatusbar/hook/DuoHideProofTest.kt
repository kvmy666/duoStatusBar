package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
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
 * R37 B2: the `duo hide proof` line names the leaked stock leaf without ever carrying its text, tag
 * or content description. Exactly one bounded line is produced for a visible requested-slot leaf; a
 * hidden leaf produces none.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoHideProofTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class SlotLeaf(context: Context, private val slot: String) : View(context) {
        @Suppress("unused")
        fun getSlot(): String = slot
    }

    @Test
    fun `a remaining visible mobile leaf emits one bounded proof line`() {
        val root = FrameLayout(context)
        val container = FrameLayout(context)
        val leaf = SlotLeaf(context, "mobile")
        leaf.contentDescription = "SECRET CELL OPERATOR"
        leaf.tag = "SECRET-TAG"
        root.addView(container)
        root.addView(leaf, FrameLayout.LayoutParams(30, 20))
        leaf.layout(0, 0, 30, 20)
        leaf.visibility = View.VISIBLE

        val line = DuoHideProof.probeNow(
            surface = "home",
            slots = listOf("wifi", "mobile"),
            widthBefore = 100,
            widthAfter = 60,
            container = container,
            root = root,
            globalVisibleOf = { true },
            isShownOf = { true }
        )

        assertNotNull("a visible mobile leaf must produce a hide proof line", line)
        val proof = line!!
        assertTrue(proof, proof.startsWith("duo hide proof: surface=home slots=wifi,mobile"))
        assertTrue(proof, proof.contains("widthBefore=100 widthAfter=60"))
        assertTrue(proof, proof.contains("leaves=SlotLeaf#"))
        assertTrue(proof, proof.contains("gv=true"))
        assertTrue(proof, proof.contains("shown=true"))
        assertTrue(proof, proof.contains("state=leak"))
        assertTrue("the line is bounded: ${proof.length}", proof.length <= DuoHideProof.MAX_LINE)
        assertFalse("no view text: $proof", proof.contains("SECRET"))
        assertFalse("no content description: $proof", proof.contains("CELL OPERATOR"))
        assertFalse("no tag: $proof", proof.contains("SECRET-TAG"))
    }

    @Test
    fun `a hidden leaf emits no proof line`() {
        val root = FrameLayout(context)
        val container = FrameLayout(context)
        val leaf = SlotLeaf(context, "mobile")
        root.addView(container)
        root.addView(leaf, FrameLayout.LayoutParams(30, 20))
        leaf.layout(0, 0, 30, 20)
        leaf.visibility = View.GONE

        val line = DuoHideProof.probeNow(
            surface = "home",
            slots = listOf("mobile"),
            widthBefore = 100,
            widthAfter = 60,
            container = container,
            root = root,
            globalVisibleOf = { true },
            isShownOf = { true }
        )

        assertNull("a hidden leaf is not a leak", line)
    }

    @Test
    fun `the formatter caps a long leaf list at the line bound`() {
        val leaves = (1..6).map {
            DuoHideProof.LeafFact("View#0x$it", 10, 20, 0, true, true, 1f)
        }
        val line = DuoHideProof.line(
            surface = "shade",
            slots = listOf("wifi"),
            widthBefore = 10,
            widthAfter = 5,
            containerToken = "FrameLayout#container",
            containerWidth = 5,
            containerHeight = 20,
            containerVisibility = 0,
            leaves = leaves,
            state = "trunc"
        )
        assertTrue(line, line.length <= 240)
        assertTrue("never more than four leaves: $line", Regex("gv=").findAll(line).count() <= 4)
        assertTrue(line, line.contains("state=trunc"))
    }
}
