package io.github.kvmy666.duostatusbar.settings

import android.content.res.Configuration
import android.database.MatrixCursor
import io.github.kvmy666.duostatusbar.hook.DuoSettingsClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsBridgeSkewTest {

    @Test
    fun `a newer 153-value push into an old 109-column module uses 109`() {
        assertEquals(109, DuoSettingsClient.bridgeColumnCount(153, 109))
    }

    @Test
    fun `a 109-value push into a 153-column module uses 109 and defaults the v3 tail`() {
        assertEquals(109, DuoSettingsClient.bridgeColumnCount(109, 153))
        // A schema-1 module's bridge row: the pre-v3 anchors plus metadata at 107/108, no v3 pairs.
        val push = DuoSettingsProvider.bridgeRowFor(DuoSettings(), 1L).take(109)
        val row = DuoSettingsClient.bridgeValuesToRow(push)
        val cursor = MatrixCursor(DuoPrefs.COLUMNS).apply { addRow(row) }
        cursor.moveToFirst()
        val read = DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
        // No throw; missing tail columns fall back to defaults.
        assertEquals(DuoPrefs.DEFAULT_EDGE_PADDING, read.edgePadding)
        assertEquals(true, read.downloadProgressEnabled)
        assertEquals(false, read.burnInEnabled)
        assertEquals("", read.hiddenStockIcons)
        // The v3 tail is absent from an old push.
        assertEquals(null, row[DuoPrefs.COLUMNS.indexOf(DuoPrefs.COL_IOS_V3_MODE)])
    }

    @Test
    fun `the legacy 73-column skew still truncates without throwing`() {
        assertEquals(73, DuoSettingsClient.bridgeColumnCount(81, 73))
        assertEquals(73, DuoSettingsClient.bridgeColumnCount(73, 81))
        val push = DuoSettingsProvider.bridgeRowFor(DuoSettings(), 1L).take(73)
        val row = DuoSettingsClient.bridgeValuesToRow(push)
        val cursor = MatrixCursor(DuoPrefs.COLUMNS).apply { addRow(row) }
        cursor.moveToFirst()
        val read = DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
        // No throw; missing tail columns fall back to defaults.
        assertEquals(DuoPrefs.DEFAULT_EDGE_PADDING, read.edgePadding)
    }

    @Test
    fun `provider row invariant`() {
        val row = DuoSettingsProvider.rowFor(DuoSettings(), 1L)
        assertEquals(DuoPrefs.COLUMNS.size, row.size)
    }

    @Test
    fun `empty values are ignored without throwing`() {
        // Exercise the helper boundary; an empty push must not produce a cursor.
        assertEquals(0, DuoSettingsClient.bridgeColumnCount(0, DuoPrefs.COLUMNS.size))
    }
}
