package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Placement
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.iosV3LayoutConfig
import io.github.kvmy666.duostatusbar.hook.v3.iosV3Placement
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContextImpl
import java.io.File

/**
 * R35 item 2: the shade surface is retired, not deleted.
 *
 * An install that used the old shade controls still has `ios_v3_shade_x/y/scale` in its store. Those
 * keys must keep loading and stay readable (`DuoPrefs.read` and the prefs file), while the runtime
 * mapping ignores them and follows Quick Settings. Nothing here should crash or rewrite the store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3ShadeRetiredTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun storeFile(): File =
        File(context.applicationInfo.dataDir, "shared_prefs/duo_settings.xml")

    private fun deleteStore() {
        // DuoApp.onCreate opens the store before the test runs; drop the cache so the file state wins.
        ShadowContextImpl.reset()
        storeFile().delete()
    }

    /** Create a pre-existing, already-migrated store so the one-shot migration leaves it alone. */
    private fun existingStore(values: Map<String, Any?>) {
        deleteStore()
        val editor = context.getSharedPreferences("duo_settings", Context.MODE_PRIVATE).edit()
        for ((key, value) in values) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                null -> editor.remove(key)
            }
        }
        editor.commit()
    }

    @Before
    fun reset() {
        deleteStore()
    }

    @Test
    fun `retired shade values keep loading and stay readable while the engine follows qs`() {
        existingStore(
            mapOf(
                IosV3Migration.KEY_MIGRATED to true,
                DuoPrefs.COL_ENABLED to true,
                DuoPrefs.COL_IOS_MODE to true,
                DuoPrefs.COL_IOS_V3_MODE to DuoPrefs.IOS_V3_SIMPLE,
                DuoPrefs.COL_IOS_V3_SHADE_X to 41,
                DuoPrefs.COL_IOS_V3_SHADE_Y to -17,
                DuoPrefs.COL_IOS_V3_SHADE_SCALE to 175,
                DuoPrefs.COL_IOS_V3_QS_X to -9,
                DuoPrefs.COL_IOS_V3_QS_Y to 12,
                DuoPrefs.COL_IOS_V3_QS_SCALE to 125
            )
        )

        // 1. The old values still load, without a crash, and remain readable through DuoPrefs.read.
        val settings = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
        assertEquals(41, settings.iosV3ShadeX)
        assertEquals(-17, settings.iosV3ShadeY)
        assertEquals(175, settings.iosV3ShadeScale)
        assertEquals(-9, settings.iosV3QsX)
        assertEquals(12, settings.iosV3QsY)
        assertEquals(125, settings.iosV3QsScale)

        // 2. They are ignored, not deleted: the stored keys are still in the prefs file.
        val stored = DuoPrefs.prefs(context)
        assertEquals(41, stored.getInt(DuoPrefs.COL_IOS_V3_SHADE_X, Int.MIN_VALUE))
        assertEquals(-17, stored.getInt(DuoPrefs.COL_IOS_V3_SHADE_Y, Int.MIN_VALUE))
        assertEquals(175, stored.getInt(DuoPrefs.COL_IOS_V3_SHADE_SCALE, Int.MIN_VALUE))

        // 3. The engine mapping reads only the QS owner for the shade role.
        val module = ModuleSettings.DEFAULT.copy(
            enabled = settings.enabled,
            iosMode = settings.iosMode,
            iosV3ShadeX = settings.iosV3ShadeX,
            iosV3ShadeY = settings.iosV3ShadeY,
            iosV3ShadeScale = settings.iosV3ShadeScale,
            iosV3QsX = settings.iosV3QsX,
            iosV3QsY = settings.iosV3QsY,
            iosV3QsScale = settings.iosV3QsScale
        )
        assertEquals(IosV3Placement(-9f, 12f), module.iosV3Placement(IosV3Surface.SHADE))
        assertEquals(IosV3Placement(-9f, 12f), module.iosV3Placement(IosV3Surface.QS))
        assertEquals(1.25f, module.iosV3LayoutConfig(IosV3Surface.SHADE).blockScale, 0f)
    }
}
