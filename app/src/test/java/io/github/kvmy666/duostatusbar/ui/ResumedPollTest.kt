package io.github.kvmy666.duostatusbar.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R37-A3 battery: the app's 1.5 s status polls run only while the screen is resumed. Before, a
 * `while (true) { delay() }` in a plain LaunchedEffect kept waking the backgrounded app (and the
 * settings provider) for the whole process lifetime.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ResumedPollTest {

    @get:Rule
    val compose = createComposeRule()

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    @Test
    fun `the poll ticks while resumed and stops when the app is backgrounded`() {
        compose.mainClock.autoAdvance = false
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.RESUMED
        var ticks = 0
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ResumedPoll(intervalMs = 1_500L) { ticks++ }
            }
        }
        advance(16)
        advance(4_600)
        val whileResumed = ticks
        assertTrue("resumed poll must tick (got $whileResumed)", whileResumed >= 3)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        advance(16)
        val atPause = ticks
        advance(60_000)
        assertEquals("a backgrounded app must not poll", atPause, ticks)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        advance(16)
        advance(1_600)
        assertTrue("the poll resumes on return (got $ticks vs $atPause)", ticks > atPause)
    }
}
