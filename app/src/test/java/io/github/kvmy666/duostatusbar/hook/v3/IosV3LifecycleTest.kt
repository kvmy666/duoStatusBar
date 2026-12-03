package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A row that can fail its `addView` after the first insert, to exercise a failed re-append. */
internal class FailingReappendRow(context: Context) : ViewGroup(context) {
    var failAdds: Boolean = false

    override fun addView(child: View?, index: Int, params: LayoutParams?) {
        if (failAdds) throw IllegalStateException("add boom")
        super.addView(child, index, params)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) getChildAt(i).layout(0, 0, measuredWidth, measuredHeight)
    }
}

/**
 * One block per surface keyed by row identity, plus the row watcher and the proof line
 * (`.pm/out-r28/attach-points.md` §2, §8, §10; `.pm/R28-report.md` "What the v3 engine must implement"
 * and "Risk register" 1/3). Evidence rows:
 * `.pm/evidence/u1202/duo-report-20261201-110250-1701323795022845091/diagnostics-dump.txt:92`
 * (`system_icons 105x53`), `:458` (visible `69x63`) and `:702` (visible `64x53`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3LifecycleTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun laidOut(view: View, width: Int, height: Int) {
        view.layout(0, 0, width, height)
    }

    private fun rowWithBattery(): Pair<LinearLayout, BatteryMeterView> {
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        row.addView(battery)
        row.addView(View(context)) // a trailing sibling so appending is a real reorder
        laidOut(row, 105, 53)
        laidOut(battery, 64, 53)
        return row to battery
    }

    private fun lifecycle(proofs: MutableList<IosV3ProofData> = mutableListOf()): IosV3SurfaceLifecycle =
        IosV3SurfaceLifecycle({ IosBlockView(context) }, { proofs += it })

    // attach-points §2 "One block per surface": create once, reuse while the row is the same.
    @Test
    fun `adopt creates one block and the same row reuses it`() {
        val (row, _) = rowWithBattery()
        val lifecycle = lifecycle()

        val first = lifecycle.adopt(IosV3Surface.HOME, row)
        val second = lifecycle.adopt(IosV3Surface.HOME, row)

        assertTrue(first is IosV3Adoption.Attached)
        assertTrue(second is IosV3Adoption.Same)
        assertSame(
            (first as IosV3Adoption.Attached).block,
            (second as IosV3Adoption.Same).block
        )
        assertEquals(1, lifecycle.createdCountForTest(IosV3Surface.HOME))
    }

    // R31 fix 7 / D1: an unchanged row is a cheap no-op; repeated verify must not re-append or reassert.
    @Test
    fun `repeated verify on an unchanged row creates once and never reasserts`() {
        val (row, battery) = rowWithBattery()
        val lifecycle = lifecycle()
        lifecycle.adopt(IosV3Surface.HOME, row)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!
        laidOut(block, 75, 85)

        repeat(20) { lifecycle.verify(IosV3Surface.HOME) }

        assertEquals(1, lifecycle.createdCountForTest(IosV3Surface.HOME))
        assertEquals(0, lifecycle.reassertCountForTest(IosV3Surface.HOME))
        assertEquals(row.indexOfChild(battery) + 1, row.indexOfChild(block))
    }

    // R31 review fix 4: our own battery hold makes the anchor INVISIBLE. That is not a row change, so
    // the unchanged fast path must still run during a pull: Same, no creation, no re-append, no reassert.
    @Test
    fun `repeated verify stays on the fast path while our hold keeps the battery invisible`() {
        val (row, battery) = rowWithBattery()
        val lifecycle = lifecycle()
        lifecycle.adopt(IosV3Surface.HOME, row)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!
        laidOut(block, 75, 85)
        // Exactly what IosV3BatteryHold does to the anchor.
        battery.visibility = View.INVISIBLE

        val results = ArrayList<IosV3Adoption>(20)
        repeat(20) { results += lifecycle.verify(IosV3Surface.HOME) }

        assertTrue(
            "every verify stays on the unchanged fast path (reuses the adopt proof): $results",
            results.all {
                it is IosV3Adoption.Same && it.proof.attachReason == "attached"
            }
        )
        assertEquals(1, lifecycle.createdCountForTest(IosV3Surface.HOME))
        assertEquals(0, lifecycle.reassertCountForTest(IosV3Surface.HOME))
        assertEquals(row.indexOfChild(battery) + 1, row.indexOfChild(block))
    }

    // attach-points §2 "Re-append (not recreate)": a reordered block is moved back, never rebuilt.
    @Test
    fun `reordered block is reappended and counted`() {
        val (row, battery) = rowWithBattery()
        val lifecycle = lifecycle()
        lifecycle.adopt(IosV3Surface.HOME, row)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!
        row.removeView(block)
        row.addView(block)

        val result = lifecycle.verify(IosV3Surface.HOME)

        assertTrue(result is IosV3Adoption.Same)
        assertEquals(row.indexOfChild(battery) + 1, row.indexOfChild(block))
        assertEquals(1, lifecycle.createdCountForTest(IosV3Surface.HOME))
        assertEquals(1, lifecycle.reassertCountForTest(IosV3Surface.HOME))
    }

    // attach-points §2: a different row replacing the old one creates exactly one new block.
    @Test
    fun `different row replaces the block`() {
        val (rowA, _) = rowWithBattery()
        val (rowB, _) = rowWithBattery()
        val lifecycle = lifecycle()

        lifecycle.adopt(IosV3Surface.HOME, rowA)
        val old = lifecycle.blockForTest(IosV3Surface.HOME)!!
        val result = lifecycle.adopt(IosV3Surface.HOME, rowB)

        assertTrue(result is IosV3Adoption.Attached)
        assertNull(old.parent)
        assertEquals(rowB, lifecycle.blockForTest(IosV3Surface.HOME)!!.parent)
        assertEquals(2, lifecycle.createdCountForTest(IosV3Surface.HOME))
    }

    // attach-points §2 / §12.1: once the layout check moves the block to an ancestor, later adopts and
    // verifies must keep it there (never drag it back into the foreign row) and must not reassert.
    @Test
    fun `ancestor placement survives a later adopt and verify`() {
        val root = FrameLayout(context)
        val ancestor = FrameLayout(context)
        val container = MiuiStatusBatteryContainer(context)
        val battery = BatteryMeterView(context)
        container.addView(battery)
        ancestor.addView(container)
        root.addView(ancestor)
        laidOut(root, 240, 80)
        laidOut(ancestor, 200, 80)
        laidOut(container, 200, 60)
        laidOut(battery, 64, 20)
        val lifecycle = lifecycle()

        assertTrue(lifecycle.adopt(IosV3Surface.HOME, root) is IosV3Adoption.Attached)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!
        container.layout(0, 0, 200, 60) // lays out child 0 only; the block stays 0x0

        assertTrue(lifecycle.verify(IosV3Surface.HOME) is IosV3Adoption.Same)
        assertSame(ancestor, block.parent)
        val afterLayout = lifecycle.reassertCountForTest(IosV3Surface.HOME)

        assertTrue(lifecycle.adopt(IosV3Surface.HOME, root) is IosV3Adoption.Same)
        assertSame(ancestor, block.parent)
        assertTrue(lifecycle.verify(IosV3Surface.HOME) is IosV3Adoption.Same)
        assertSame(ancestor, block.parent)
        assertEquals(afterLayout, lifecycle.reassertCountForTest(IosV3Surface.HOME))
        assertEquals(1, lifecycle.createdCountForTest(IosV3Surface.HOME))
    }

    // attach-points §2: a changed row removes the old block and adopts the new row (no leak, no gap).
    @Test
    fun `verify on a changed row removes the old block and adopts the new row`() {
        val root = FrameLayout(context)
        val rowA = LinearLayout(context)
        val batteryA = BatteryMeterView(context)
        rowA.addView(batteryA)
        rowA.addView(View(context))
        root.addView(rowA)
        laidOut(root, 300, 100)
        laidOut(rowA, 105, 53)
        laidOut(batteryA, 64, 53)
        val lifecycle = lifecycle()

        assertTrue(lifecycle.adopt(IosV3Surface.HOME, root) is IosV3Adoption.Attached)
        val old = lifecycle.blockForTest(IosV3Surface.HOME)!!

        batteryA.visibility = View.GONE
        root.removeView(rowA) // the vendor replaced the row, not just a sibling appearing
        val rowB = LinearLayout(context)
        val batteryB = BatteryMeterView(context)
        rowB.addView(batteryB)
        rowB.addView(View(context))
        root.addView(rowB)
        laidOut(rowB, 105, 53)
        laidOut(batteryB, 64, 53)

        val result = lifecycle.verify(IosV3Surface.HOME)

        assertTrue(result is IosV3Adoption.Attached)
        assertNull(old.parent)
        val newBlock = lifecycle.blockForTest(IosV3Surface.HOME)!!
        assertNotSame(old, newBlock)
        assertEquals(rowB, newBlock.parent)
        assertEquals(rowB.indexOfChild(batteryB) + 1, rowB.indexOfChild(newBlock))
        assertEquals(2, lifecycle.createdCountForTest(IosV3Surface.HOME))
    }

    // attach-points §2 / C9: a failed create while the row changed must keep the old block and entry,
    // never remove the old block first and leave the new row with the stock battery hidden and no block.
    @Test
    fun `a failed create on a changed row keeps the old block and entry`() {
        val root = FrameLayout(context)
        val rowA = LinearLayout(context)
        val batteryA = BatteryMeterView(context)
        rowA.addView(batteryA)
        rowA.addView(View(context))
        root.addView(rowA)
        laidOut(root, 300, 100)
        laidOut(rowA, 105, 53)
        laidOut(batteryA, 64, 53)
        var calls = 0
        val lifecycle = IosV3SurfaceLifecycle({
            calls++
            if (calls == 2) throw IllegalStateException("create boom")
            IosBlockView(context)
        })

        assertTrue(lifecycle.adopt(IosV3Surface.HOME, root) is IosV3Adoption.Attached)
        val old = lifecycle.blockForTest(IosV3Surface.HOME)!!

        root.removeView(rowA)
        val rowB = LinearLayout(context)
        val batteryB = BatteryMeterView(context)
        rowB.addView(batteryB)
        rowB.addView(View(context))
        root.addView(rowB)
        laidOut(rowB, 105, 53)
        laidOut(batteryB, 64, 53)

        val result = lifecycle.adopt(IosV3Surface.HOME, root)

        assertTrue(result is IosV3Adoption.None)
        assertEquals("create_threw", (result as IosV3Adoption.None).reason)
        assertSame(old, lifecycle.blockForTest(IosV3Surface.HOME))
        assertEquals(1, lifecycle.createdCountForTest(IosV3Surface.HOME))
        assertEquals(0, (0 until rowB.childCount).count { rowB.getChildAt(it) is IosBlockView })
    }

    // attach-points §2 "reasserts" counts only a real re-append: a failed one must not increment.
    @Test
    fun `a failed reappend does not count as a reassert`() {
        val row = FailingReappendRow(context)
        val battery = BatteryMeterView(context)
        row.addView(battery)
        row.addView(View(context)) // trailing sibling so appending leaves the battery+1 position
        laidOut(row, 105, 53)
        laidOut(battery, 64, 53)
        val lifecycle = lifecycle()
        assertTrue(lifecycle.adopt(IosV3Surface.HOME, row) is IosV3Adoption.Attached)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!
        row.removeView(block)
        row.addView(block)
        row.failAdds = true

        val result = lifecycle.verify(IosV3Surface.HOME)

        assertTrue(result is IosV3Adoption.None)
        assertEquals(0, lifecycle.reassertCountForTest(IosV3Surface.HOME))
    }

    // R30 fix 4.2: the row is still the same and visible, so a newly visible sibling must not replace
    // the battery node we adopted (its GONE stub is our own hide). The block stays after the stored
    // anchor and nothing is rebuilt.
    @Test
    fun `a newly visible sibling does not replace the adopted anchor`() {
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val classic = BatteryMeterView(context)
        row.addView(icons)
        row.addView(classic)
        laidOut(row, 105, 53)
        laidOut(icons, 0x53, 53)
        laidOut(classic, 64, 53)
        val proofs = mutableListOf<IosV3ProofData>()
        val lifecycle = lifecycle(proofs)
        lifecycle.adopt(IosV3Surface.HOME, row)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!

        classic.visibility = View.GONE
        val compose = ComposeView(context)
        row.addView(compose)
        laidOut(compose, 80, 34)

        val result = lifecycle.verify(IosV3Surface.HOME)

        assertTrue(result is IosV3Adoption.Same)
        assertEquals(row.indexOfChild(classic) + 1, row.indexOfChild(block))
        assertEquals(1, lifecycle.createdCountForTest(IosV3Surface.HOME))
        assertEquals(0, lifecycle.reassertCountForTest(IosV3Surface.HOME))
        assertEquals("anchor_hidden", proofs.last().attachReason)
    }

    // Our own hide sets the anchor GONE; verify must keep the same block on the stored anchor instead
    // of reporting None (a re-bind) or restoring visibility.
    @Test
    fun `verify keeps the same block when our own hide made the anchor gone`() {
        val (row, battery) = rowWithBattery()
        val proofs = mutableListOf<IosV3ProofData>()
        val lifecycle = lifecycle(proofs)
        assertTrue(lifecycle.adopt(IosV3Surface.HOME, row) is IosV3Adoption.Attached)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!
        val expectedIndex = row.indexOfChild(battery) + 1

        battery.visibility = View.GONE
        val result = lifecycle.verify(IosV3Surface.HOME)

        assertTrue(result is IosV3Adoption.Same)
        assertSame(block, (result as IosV3Adoption.Same).block)
        assertEquals(expectedIndex, row.indexOfChild(block))
        assertEquals(View.GONE, battery.visibility)
        assertEquals("anchor_hidden", proofs.last().attachReason)
    }

    // R28 "Proof": the lifecycle cannot claim success before hide/tint run; it publishes `pending`, and
    // the engine overrides it with measured values only after it has measured them.
    @Test
    fun `verify keeps the lifecycle proof pending until hide and tint are measured`() {
        val (row, _) = rowWithBattery()
        val proofs = mutableListOf<IosV3ProofData>()
        val lifecycle = lifecycle(proofs)
        lifecycle.adopt(IosV3Surface.HOME, row)
        val block = lifecycle.blockForTest(IosV3Surface.HOME)!!
        laidOut(block, 75, 85)

        lifecycle.verify(IosV3Surface.HOME)

        assertEquals("pending", proofs.last().verdict)
        assertEquals(emptyMap<String, String>(), proofs.last().hideRoutes)
        assertEquals(listOf("hide_not_run"), proofs.last().hideFailures)
        assertEquals("pending", proofs.last().tintSource)
        assertEquals("pending", proofs.last().capsuleFollow)
        assertEquals(IosV3Surface.HOME, proofs.last().surface)
        assertEquals("LinearLayout", proofs.last().rowClass)
        assertEquals("BatteryMeterView", proofs.last().batteryClass)
    }

    @Test
    fun `release removes the block and releaseAll clears every surface`() {
        val (row, _) = rowWithBattery()
        val lifecycle = lifecycle()
        lifecycle.adopt(IosV3Surface.HOME, row)
        val home = lifecycle.blockForTest(IosV3Surface.HOME)!!

        lifecycle.release(IosV3Surface.HOME)

        assertNull(home.parent)
        assertNull(lifecycle.blockForTest(IosV3Surface.HOME))
        lifecycle.releaseAll()
    }

    // attach-points §10 "RowChangeListener": layout delta, ancestor scale/alpha copy, no polling.
    // R30 addendum 2: a block inside the row inherits alpha/scale, and the engine has no consumer for
    // the inside observation, so the watcher skips the ancestor walk and the IosV3Follow allocation.
    @Test
    fun `row watcher emits only for the outside path and copies ancestor scale`() {
        val outer = FrameLayout(context)
        val row = LinearLayout(context)
        outer.addView(row)
        val block = View(context)
        row.addView(block)
        row.scaleX = 0.8f
        row.scaleY = 0.9f
        row.alpha = 0.5f
        val follows = mutableListOf<IosV3Follow>()
        val watcher = IosV3RowWatcher(IosV3Surface.HOME) { follows += it }
        watcher.attach(row, block)

        row.layout(0, 0, 100, 50)
        follows.clear()
        row.layout(0, 0, 130, 50)

        assertTrue("a row-placed block inherits alpha/scale; no observation is allocated", follows.isEmpty())
        assertEquals(1f, block.alpha, 0f) // row-placed: inherits the row alpha, own value untouched

        follows.clear()
        row.removeView(block)
        outer.addView(block)
        row.layout(0, 0, 140, 50)

        assertEquals(10, follows.last().widthDelta)
        assertEquals("ancestor_scale", follows.last().reason)
        assertEquals(0.8f, block.scaleX, 0f)
        assertEquals(0.9f, block.scaleY, 0f)
        assertEquals(0.5f, follows.last().alpha, 0f)
        assertEquals(0.5f, block.alpha, 0f) // ancestor-placed: the effective alpha is applied
        watcher.detach()
        follows.clear()
        row.layout(0, 0, 150, 50)
        assertTrue(follows.isEmpty())
    }

    @Test
    fun `follow model computes delta and effective alpha`() {
        assertEquals(30, IosV3FollowModel.widthDelta(100, 130))
        assertEquals(-30, IosV3FollowModel.widthDelta(130, 100))

        val outer = FrameLayout(context)
        val row = LinearLayout(context)
        val block = View(context)
        outer.addView(row)
        row.addView(block)
        outer.alpha = 0.5f
        row.alpha = 0.5f
        assertEquals(0.25f, IosV3FollowModel.effectiveAlpha(row), 0f)

        block.scaleX = 1.2f
        block.scaleY = 1.3f
        val inherited = IosV3FollowModel.copyScaleIfOutside(row, block)
        assertEquals(1.2f, inherited.first, 0f)
        row.removeView(block)
        outer.addView(block)
        row.scaleX = 0.7f
        row.scaleY = 0.6f
        val copied = IosV3FollowModel.copyScaleIfOutside(row, block)
        assertEquals(0.7f, copied.first, 0f)
        assertEquals(0.6f, copied.second, 0f)
    }

    // R28 "Proof" line schema, one line per creation.
    @Test
    fun `proof verdict is strict and the line carries every field`() {
        assertEquals("failed:not_attached", IosV3Proof.verdict(false, true, emptyList()))
        assertEquals("pending:unmeasured", IosV3Proof.verdict(true, false, emptyList()))
        assertEquals("failed:hide_route_none", IosV3Proof.verdict(true, true, listOf("hide_route_none")))
        assertEquals("ok", IosV3Proof.verdict(true, true, emptyList()))

        val proof = IosV3ProofData(
            surface = IosV3Surface.HOME,
            rowClass = "LinearLayout",
            batteryClass = "BatteryMeterView",
            batteryId = "battery",
            index = 1,
            attachRoute = "row",
            attachReason = "attached",
            hideRoutes = mapOf("battery" to "view"),
            hideFailures = emptyList(),
            tintSource = "seed",
            capsuleFollow = "parent",
            reasserts = 0,
            verdict = "ok"
        )
        assertEquals(
                "v3 attach: surface=home row=LinearLayout header=- container=- " +
                "battery=BatteryMeterView id=battery index=1 route=row reason=attached " +
                "hide=battery:view,wifi:-,mobile:-,data:- " +
                "hideReason=battery:-,wifi:-,mobile:-,data:- tint=seed capsule=parent " +
                "reasserts=0 beta=off creations=0 verdict=ok",
            IosV3Proof.line(proof)
        )
    }
}
