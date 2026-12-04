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

    private val v3Ids = listOf(
        R.string.settings_ios_v3_layout,
        R.string.settings_ios_v3_mode,
        R.string.settings_ios_v3_mode_detail,
        R.string.settings_ios_v3_simple,
        R.string.settings_ios_v3_advanced,
        R.string.settings_ios_v3_open_preview,
        R.string.settings_ios_v3_open_preview_detail,
        R.string.settings_ios_percent_inside,
        R.string.settings_ios_percent_inside_detail,
        R.string.ios_v3_preview_title,
        R.string.ios_v3_preview_detail,
        R.string.ios_v3_back,
        R.string.ios_v3_surface_home,
        R.string.ios_v3_surface_keyguard,
        R.string.ios_v3_surface_shade,
        R.string.ios_v3_surface_qs,
        R.string.ios_v3_block_placement,
        R.string.ios_v3_piece_placement,
        R.string.ios_v3_axis_x,
        R.string.ios_v3_axis_y,
        R.string.ios_v3_value_dp,
        R.string.ios_v3_block_size,
        R.string.ios_v3_piece_size,
        R.string.ios_v3_piece_cell,
        R.string.ios_v3_piece_wifi,
        R.string.ios_v3_piece_battery,
        R.string.ios_v3_recommended,
        R.string.ios_v3_back_to_recommended,
        R.string.ios_v3_gap_value,
        R.string.ios_v3_gap_measured,
        R.string.ios_v3_background_placeholder,
        R.string.ios_v3_background_placeholder_detail,
        R.string.ios_v3_drag_hint,
        R.string.ios_v3_drag_block,
        R.string.ios_v3_shade_locked,
        R.string.settings_v3_pull_trace,
        R.string.settings_v3_pull_trace_detail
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

    @Test
    fun `removed v2 strings are gone`() {
        val removed = listOf(
            "settings_ios_v3_beta",
            "settings_ios_v3_beta_detail",
            "settings_ios_v3_legacy_note",
            "settings_ios_icons",
            "settings_ios_icons_detail",
            "settings_ios_offset",
            "settings_ios_scale",
            "settings_ios_hide_extras",
            "settings_ios_hide_extras_detail",
            "settings_sim_display",
            "settings_sim_display_detail",
            "settings_sim_display_auto",
            "settings_sim_display_single",
            "settings_sim_display_dual",
            "ios_icon_battery",
            "ios_icon_wifi",
            "ios_icon_cell"
        )
        for (name in removed) {
            assertEquals(
                "$name must be removed",
                0,
                context.resources.getIdentifier(name, "string", context.packageName)
            )
        }
    }

    @Test
    fun `english v3 preview strings resolve and format values`() {
        v3Ids.forEach { id ->
            assertTrue("string resource $id is blank", context.getString(id).isNotBlank())
        }
        assertEquals("X: +12 dp", context.getString(R.string.ios_v3_value_dp, "X", 12))
        assertEquals(
            "Signal - Wi-Fi: 6.0 dp",
            context.getString(R.string.ios_v3_gap_value, "Signal", "Wi-Fi", 6f)
        )
        assertEquals(
            "Signal - Wi-Fi: measured on device",
            context.getString(R.string.ios_v3_gap_measured, "Signal", "Wi-Fi")
        )
    }
}
