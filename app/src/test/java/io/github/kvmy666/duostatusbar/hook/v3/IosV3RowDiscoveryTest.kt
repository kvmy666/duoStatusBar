package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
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
 * R31f fix 3: a battery that sits inside a vendor `*BatteryContainer` belongs to the header row that
 * owns the container. The container lays out only its own children, so discovering it as the row would
 * insert the block into a foreign layout and leave it 0x0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3RowDiscoveryTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /**
     * The Xiaomi-like shape: `MiuiStatusBatteryContainer` (a ViewGroup that lays out only child 0)
     * inside a measured header. The battery is the container's first child.
     */
    @Test
    fun `battery container resolves to the header row and the block is inserted there`() {
        val header = FrameLayout(context)
        val container = MiuiStatusBatteryContainer(context)
        val battery = BatteryMeterView(context)
        container.addView(
            battery,
            FrameLayout.LayoutParams(64, 20, Gravity.END or Gravity.CENTER_VERTICAL)
        )
        header.addView(
            container,
            FrameLayout.LayoutParams(64, 20, Gravity.END or Gravity.CENTER_VERTICAL)
        )
        layout(header, 300, 60)

        val rows = IosV3RowDiscovery.rows(header)

        assertEquals("the container and its battery are one row", 1, rows.size)
        assertSame("the node is the battery leaf", battery, rows[0].view)
        assertSame("the row is the header, not the container", header, rows[0].row)

        val block = View(context).apply {
            layoutParams = ViewGroup.LayoutParams(120, 20)
        }
        val result = IosV3Inserter.insert(rows[0].row, rows[0].view, block)

        assertTrue("the production inserter places the block: ${result.reason}", result.inserted)
        assertSame("the block belongs to the header", header, block.parent)
        assertFalse("the block never enters the foreign container", container === block.parent)
        assertEquals("the block follows the container in tree order", 1, header.indexOfChild(block))

        layout(header, 300, 60)
        assertTrue("the block was measured inside the header", block.width > 0 && block.height > 0)
    }

    private fun layout(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
    }
}
