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
    fun `a newer 109-value push into an old 107-column module uses 107`() {
        assertEquals(107, DuoSettingsClient.bridgeColumnCount(109, 107))
    }

    @Test
    fun `a 107-value push into a 109-column module uses 107 and defaults the metadata`() {
        assertEquals(107, DuoSettingsClient.bridgeColumnCount(107, 109))
        // The current pre-metadata row: portrait 54 + landscape 53, without the two metadata columns.
        val columns = DuoPrefs.COLUMNS.take(107).toTypedArray()
        val full = DuoSettingsProvider.rowFor(DuoSettings(), 1L)
        val values = full.take(107)
        val cursor = MatrixCursor(columns).apply { addRow(values.toTypedArray()) }
        cursor.moveToFirst()
        val read = DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
        // No throw; missing tail columns fall back to defaults.
        assertEquals(DuoPrefs.DEFAULT_EDGE_PADDING, read.edgePadding)
        assertEquals(true, read.downloadProgressEnabled)
        assertEquals(false, read.burnInEnabled)
        assertEquals("", read.hiddenStockIcons)
    }

    @Test
    fun `the legacy 73-column skew still truncates without throwing`() {
        assertEquals(73, DuoSettingsClient.bridgeColumnCount(81, 73))
        assertEquals(73, DuoSettingsClient.bridgeColumnCount(73, 81))
        val columns = DuoPrefs.COLUMNS.take(73).toTypedArray()
        val full = DuoSettingsProvider.rowFor(DuoSettings(), 1L)
        val values = full.take(73)
        val cursor = MatrixCursor(columns).apply { addRow(values.toTypedArray()) }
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
