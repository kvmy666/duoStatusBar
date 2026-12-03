package io.github.kvmy666.duostatusbar.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.kvmy666.duostatusbar.settings.DuoSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The developer pull-trace switch starts off, writes only [DuoSettings.v3PullTrace], and reports both
 * directions through the section's existing update path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
class PullTraceSettingTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `pull trace is off by default and the switch reports both directions`() {
        var reported: DuoSettings? = null
        compose.setContent {
            var settings by remember { mutableStateOf(DuoSettings()) }
            PullTraceSetting(
                settings = settings,
                onUpdate = {
                    reported = it
                    settings = it
                }
            )
        }

        compose.onNodeWithText("v3 pull trace (developer)").assertExists()
        compose.onNodeWithText(
            "Records shade and Quick Settings frames for 5 minutes and includes them in reports. " +
                "Off by default."
        ).assertExists()

        val toggle = compose.onNode(isToggleable())
        toggle.assertIsOff()

        toggle.performClick()
        toggle.assertIsOn()
        assertEquals(true, reported?.v3PullTrace)

        toggle.performClick()
        toggle.assertIsOff()
        assertEquals(false, reported?.v3PullTrace)
    }
}
