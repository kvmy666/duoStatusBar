package io.github.kvmy666.duostatusbar.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import io.github.kvmy666.duostatusbar.rememberResumed
import kotlinx.coroutines.delay

/**
 * R37-A3: a status re-read that runs only while the screen is resumed. A `while (true) { delay() }`
 * inside a plain `LaunchedEffect` keeps posting to the main looper after the app is backgrounded (the
 * activity is stopped, not destroyed), so every 1.5 s poll kept waking the app and the settings
 * provider for as long as the process lived. This runs [tick] at once on resume, then every
 * [intervalMs], and stops on pause, the same pattern the settings tab already used.
 */
@Composable
internal fun ResumedPoll(intervalMs: Long, key: Any? = Unit, tick: () -> Unit) {
    val resumed = rememberResumed()
    val latest by rememberUpdatedState(tick)
    LaunchedEffect(resumed, key, intervalMs) {
        if (!resumed) return@LaunchedEffect
        while (true) {
            latest()
            delay(intervalMs)
        }
    }
}
