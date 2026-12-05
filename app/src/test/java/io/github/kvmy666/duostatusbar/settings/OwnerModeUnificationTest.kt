package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R36b-P1b: the owner mode (`enabled`, `ios_mode`) is one value for both orientations.
 *
 * The two UI persist paths write the mode into both rows with [DuoPrefs.syncMode] after the ordinary
 * row write, so every other setting stays per orientation. A store written by the older
 * per-orientation build is reconciled at app start with portrait winning ([DuoPrefs.reconcileMode]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnerModeUnificationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun prefs() = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE)

    @Before
    fun clear() {
        prefs().edit().clear().commit()
    }

    @Test
    fun `a settings write also writes the mode into the other row, mode only`() {
        prefs().edit()
            .putBoolean(DuoPrefs.KEY_LANDSCAPE_SET, true)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, true)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, false)
            .putInt(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_SIZE_PERCENT, 140)
            .commit()

        val mode = DuoSettings(enabled = false, iosMode = true, sizePercent = 90)
        DuoPrefs.write(context, mode, DuoOrientation.PORTRAIT)
        DuoPrefs.syncMode(context, mode)

        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        assertFalse(portrait.enabled)
        assertTrue(portrait.iosMode)
        assertEquals(90, portrait.sizePercent)

        val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
        assertFalse("the portrait mode must be written to the landscape row", landscape.enabled)
        assertTrue(landscape.iosMode)
        assertEquals("every other setting stays per orientation", 140, landscape.sizePercent)

        val raw = prefs()
        assertFalse(raw.getBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, true))
        assertTrue(raw.getBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, false))
    }

    @Test
    fun `a mode saved in landscape reaches the portrait row`() {
        val mode = DuoSettings(enabled = true, iosMode = false, sizePercent = 80)
        DuoPrefs.write(context, mode, DuoOrientation.LANDSCAPE)
        DuoPrefs.syncMode(context, mode)

        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        assertTrue(portrait.enabled)
        assertFalse(portrait.iosMode)
        assertEquals("the landscape settings copy must not leak into portrait", 100, portrait.sizePercent)
    }

    @Test
    fun `migration writes the portrait mode into a disagreeing landscape row`() {
        prefs().edit()
            .putBoolean(DuoPrefs.KEY_LANDSCAPE_SET, true)
            .putBoolean(DuoPrefs.COL_ENABLED, true)
            .putBoolean(DuoPrefs.COL_IOS_MODE, false)
            .putInt(DuoPrefs.COL_SIZE_PERCENT, 120)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, false)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, true)
            .putInt(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_SIZE_PERCENT, 80)
            .putLong(DuoPrefs.COL_REVISION, 7L)
            .commit()

        assertTrue(DuoPrefs.reconcileMode(context))

        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
        assertTrue(portrait.enabled)
        assertFalse(portrait.iosMode)
        assertTrue(landscape.enabled)
        assertFalse(landscape.iosMode)
        assertEquals("migration touches no other column", 80, landscape.sizePercent)
        assertEquals("migration is not user activity", 7L, DuoPrefs.revision(context))
    }

    @Test
    fun `migration does not write when both rows agree`() {
        prefs().edit()
            .putBoolean(DuoPrefs.KEY_LANDSCAPE_SET, true)
            .putBoolean(DuoPrefs.COL_ENABLED, true)
            .putBoolean(DuoPrefs.COL_IOS_MODE, false)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, true)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, false)
            .putLong(DuoPrefs.COL_REVISION, 3L)
            .commit()

        assertFalse(DuoPrefs.reconcileMode(context))

        assertEquals(3L, DuoPrefs.revision(context))
    }

    @Test
    fun `migration ignores an unsaved landscape row`() {
        prefs().edit()
            .putBoolean(DuoPrefs.COL_ENABLED, true)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, false)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, true)
            .commit()

        assertFalse(DuoPrefs.reconcileMode(context))

        // An unsaved landscape row has always mirrored portrait; the raw land keys are irrelevant.
        assertTrue(DuoPrefs.read(context, DuoOrientation.LANDSCAPE).enabled)
    }

    @Test
    fun `a restored backup is reconciled to the portrait mode`() {
        // Build a backup whose two rows disagree (the pre-148 shape).
        prefs().edit()
            .putBoolean(DuoPrefs.KEY_LANDSCAPE_SET, true)
            .putBoolean(DuoPrefs.COL_ENABLED, true)
            .putBoolean(DuoPrefs.COL_IOS_MODE, false)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, false)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_IOS_MODE, true)
            .putLong(DuoPrefs.COL_REVISION, 5L)
            .commit()
        val json = DuoPrefs.backupJson(context)

        prefs().edit().clear().commit()
        assertTrue(DuoPrefs.restoreJson(context, json).success)

        // The production restore handler now reconciles before it publishes the restore.
        assertTrue(DuoPrefs.reconcileMode(context))

        val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
        assertEquals(portrait.enabled, landscape.enabled)
        assertEquals(portrait.iosMode, landscape.iosMode)
        assertTrue(portrait.enabled)
        assertFalse(portrait.iosMode)
    }

    @Test
    fun `a missing landscape ios_mode already follows portrait`() {
        prefs().edit()
            .putBoolean(DuoPrefs.KEY_LANDSCAPE_SET, true)
            .putBoolean(DuoPrefs.COL_ENABLED, true)
            .putBoolean(DuoPrefs.COL_IOS_MODE, true)
            .putBoolean(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED, true)
            .commit()

        assertFalse(DuoPrefs.reconcileMode(context))
    }
}
