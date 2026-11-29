package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The iOS capability strings must exist in English, and the detail copy must carry the UI family label.
 * Resource lookups only: the repo has no Compose UI test dependency.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosStringsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val ids = listOf(
        R.string.settings_ios_unsupported,
        R.string.settings_ios_unsupported_detail,
        R.string.module_health_ios_title,
        R.string.module_health_ios_text,
        R.string.module_health_ios_unsupported_title,
        R.string.module_health_ios_unsupported_text,
        R.string.home_status_ios,
        R.string.home_status_ios_unsupported
    )

    private val pieceIds = listOf(
        R.string.settings_ios_piece_engine,
        R.string.settings_ios_piece_battery,
        R.string.settings_ios_piece_wifi,
        R.string.settings_ios_piece_cell,
        R.string.settings_ios_piece_label,
        R.string.settings_ios_piece_stacked,
        R.string.settings_ios_piece_extras,
        R.string.settings_ios_piece_order,
        R.string.settings_ios_piece_clock
    )

    @Test
    fun `english piece labels and the unsupported format resolve`() {
        pieceIds.forEach { id ->
            assertTrue("string resource $id is blank", context.getString(id).isNotBlank())
        }
        assertEquals(
            "Not available on this UI: Stacked signals",
            context.getString(R.string.settings_ios_piece_unsupported, "Stacked signals")
        )
    }

    @Test
    fun `english capability strings resolve and format the family`() {
        ids.forEach { id ->
            assertTrue("string resource $id is blank", context.getString(id).isNotBlank())
        }
        assertEquals(
            "iOS mode is not supported on OxygenOS yet.",
            context.getString(R.string.settings_ios_unsupported_detail, "OxygenOS")
        )
        assertEquals("Not available on this UI", context.getString(R.string.settings_ios_unsupported))
    }
}
