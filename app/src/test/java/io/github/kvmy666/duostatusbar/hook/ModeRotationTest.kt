package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.content.res.Configuration
import android.database.MatrixCursor
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.settings.DuoOrientation
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import io.github.kvmy666.duostatusbar.settings.DuoSettingsProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R36b-P1b: rotation derives the same owner once the mode is one value for both orientations.
 *
 * The app writes the owner mode into both rows ([DuoPrefs.syncMode]); a rotation re-reads the other
 * row, so [ModeFreeze] must keep the first owner and never record `modePending`. This reproduces the
 * module's live path: provider row → [DuoSettingsClient.fromCursor] → [featureSetFor] → [ModeFreeze].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModeRotationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun prefs() = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE)

    @Before
    fun clear() {
        prefs().edit().clear().commit()
    }

    private fun owner(settings: ModuleSettings): BarOwner =
        featureSetFor(
            settings,
            adbOverride = null,
            iosDrawingReady = settings.iosMode,
            otherOrientationEnabled = false
        ).owner

    @Test
    fun `rotation after a mode write keeps the same owner and never pends`() {
        // The seeded landscape mode is the opposite of the requested one, so every case would derive a
        // different owner without the shared mode write (the old per-orientation disagreement).
        val requestedModes = listOf(
            Triple("off", DuoSettings(enabled = false, iosMode = false), true to false),
            Triple("duo", DuoSettings(enabled = true, iosMode = false), false to true),
            Triple("ios", DuoSettings(enabled = false, iosMode = true), false to false)
        )

        for ((name, requested, landMode) in requestedModes) {
            prefs().edit().clear().commit()
            // A saved landscape row from the per-orientation build that disagrees with portrait.
            prefs().edit()
                .putBoolean(DuoPrefs.KEY_LANDSCAPE_SET, true)
                .putBoolean(DuoPrefs.COL_ENABLED, false)
                .putBoolean(DuoPrefs.COL_IOS_MODE, false)
                .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, landMode.first)
                .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, landMode.second)
                .commit()
            DuoPrefs.write(context, requested, DuoOrientation.PORTRAIT)
            DuoPrefs.syncMode(context, requested)

            val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
            val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
            assertEquals("$name: enabled must agree", portrait.enabled, landscape.enabled)
            assertEquals("$name: iosMode must agree", portrait.iosMode, landscape.iosMode)

            val revision = DuoPrefs.revision(context)
            val cursor = MatrixCursor(DuoPrefs.COLUMNS).apply {
                addRow(DuoSettingsProvider.rowFor(portrait, revision, landscape))
            }
            try {
                cursor.moveToFirst()
                val portraitSettings =
                    DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
                val landscapeSettings =
                    DuoSettingsClient.fromCursor(cursor, Configuration.ORIENTATION_LANDSCAPE)

                val ownerPortrait = owner(portraitSettings)
                val ownerLandscape = owner(landscapeSettings)
                assertEquals("$name: both orientations derive the same owner", ownerPortrait, ownerLandscape)

                val freeze = ModeFreeze()
                val first = freeze.decide(ownerPortrait, authoritative = true, revision = revision)
                assertEquals("$name: the first authoritative read freezes", ownerPortrait, first.frozen)

                val rotated = freeze.decide(ownerLandscape, authoritative = true, revision = revision)
                assertEquals("$name: rotation keeps the frozen owner", ownerPortrait, rotated.frozen)
                assertNull("$name: no mode may be pending after rotation", rotated.pending)
                assertFalse("$name: rotation must not log a pending request", rotated.logPending)
            } finally {
                cursor.close()
            }
        }
    }
}
