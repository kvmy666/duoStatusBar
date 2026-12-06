package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F5: all app restart paths read how long ago System UI actually started (the module load stamp) and
 * ask again, with the safe-mode message, when it was less than a minute ago.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
class RecentRestartMenuGuardTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun stampAgo(agoMs: Long) {
        Settings.Global.putLong(
            context.contentResolver,
            "duo_statusbar_last_load",
            System.currentTimeMillis() - agoMs
        )
    }

    @Test
    fun `a restart within a minute shows the safe mode message and waits for confirmation`() {
        stampAgo(30_000L)
        var restarts = 0
        compose.setContent {
            DuoTheme {
                DuoTopLeftMenu(onRestart = { restarts++ })
            }
        }

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Restart System UI").performClick()

        compose.onNodeWithText(
            "System UI restarted 30 s ago. Restarting again this soon can make LSPosed enter safe mode. Restart anyway?"
        ).assertExists()
        assertEquals("the guard must not restart without confirmation", 0, restarts)

        compose.onNodeWithText("Restart anyway").performClick()
        assertEquals("confirming the guard restarts exactly once", 1, restarts)
    }

    @Test
    fun `an old stamp still shows the normal confirmation`() {
        stampAgo(120_000L)
        var restarts = 0
        compose.setContent {
            DuoTheme {
                DuoTopLeftMenu(onRestart = { restarts++ })
            }
        }

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Restart System UI").performClick()

        compose.onNodeWithText("Restart System UI?").assertExists()
        compose.onNodeWithText(
            "System UI restarted 120 s ago. Restarting again this soon can make LSPosed enter safe mode. Restart anyway?"
        ).assertDoesNotExist()
        assertEquals("showing the normal dialog must not restart", 0, restarts)
    }

    @Test
    fun `an unknown stamp still shows the normal confirmation`() {
        Settings.Global.putLong(context.contentResolver, "duo_statusbar_last_load", 0L)
        var restarts = 0
        compose.setContent {
            DuoTheme {
                DuoTopLeftMenu(onRestart = { restarts++ })
            }
        }

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Restart System UI").performClick()

        compose.onNodeWithText("Restart System UI?").assertExists()
        compose.onNodeWithText("Restart anyway").assertDoesNotExist()
        assertEquals("showing the normal dialog must not restart", 0, restarts)
    }
}
