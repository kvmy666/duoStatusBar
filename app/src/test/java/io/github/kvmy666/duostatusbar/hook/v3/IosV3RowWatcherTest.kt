package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The row watcher and the follow arithmetic (`.pm/out-r28/attach-points.md` §10 "RowChangeListener";
 * `.pm/R28-report.md` "What the v3 engine must implement" and "Risk register" 1/3), plus the proof line
 * schema shared with the engine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3RowWatcherTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    // attach-points §10: layout delta, ancestor scale/alpha copy, no polling.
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
