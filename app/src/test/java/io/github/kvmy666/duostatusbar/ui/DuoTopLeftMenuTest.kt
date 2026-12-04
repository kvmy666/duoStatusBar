package io.github.kvmy666.duostatusbar.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The one top-left menu on the shell pages. Opening the menu only reveals the restart item; the
 * restart callback runs after the confirmation dialog is accepted and never before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
class DuoTopLeftMenuTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `restart only runs after the dialog is confirmed`() {
        var restarts = 0
        compose.setContent {
            DuoTheme {
                DuoTopLeftMenu(onRestart = { restarts++ })
            }
        }

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Restart System UI").assertExists()
        assertEquals("opening the menu must not restart", 0, restarts)

        compose.onNodeWithText("Restart System UI").performClick()
        compose.onNodeWithText("Restart System UI?").assertExists()
        compose.onNodeWithText("The screen will blink for a few seconds.").assertExists()
        compose.onNodeWithText("Repeated restarts can put LSPosed in safe mode.").assertExists()
        assertEquals("showing the dialog must not restart", 0, restarts)

        compose.onNodeWithText("Cancel").performClick()
        assertEquals("Cancel must not restart", 0, restarts)

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Restart System UI").performClick()
        compose.onNodeWithText("Restart").performClick()
        assertEquals("the confirmed action restarts exactly once", 1, restarts)
    }

    @Test
    fun `the home screen exposes the same menu`() {
        compose.setContent {
            DuoTheme {
                DuoHomeScreen()
            }
        }

        compose.onNodeWithContentDescription("Menu").assertIsDisplayed()
    }
}
