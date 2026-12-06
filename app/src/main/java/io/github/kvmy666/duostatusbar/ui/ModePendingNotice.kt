package io.github.kvmy666.duostatusbar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.ModePending
import kotlinx.coroutines.delay

/** How often the notice re-reads the module's last status while the page is on screen. */
private const val POLL_INTERVAL_MS = 1500L

/**
 * R36b-P1: a persistent "restart to apply" banner for a saved mode change.
 *
 * The module reports the change as `modePending=<duo|ios|off>` in its status line until the frozen mode
 * is reloaded. The banner polls [DuoPrefs.status] while it is composed (never in the background) and
 * disappears on its own once the field is gone. The button uses the existing restart helper, so the
 * 10 s debounce and the reload wait are unchanged; nothing here restarts automatically.
 */
@Composable
internal fun ModePendingNotice(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<String?>(null) }
    // F5: set when this restart is within a minute of the last System UI start; the dialog gates it.
    var guardSeconds by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            // A bad status must never crash the app; it simply reads as "nothing pending".
            pending = runCatching { ModePending.read(DuoPrefs.status(context)) }.getOrNull()
            delay(POLL_INTERVAL_MS)
        }
    }

    val tag = pending ?: return

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = DuoSpace.sm)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            )
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.mode_pending_title),
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = stringResource(
                        R.string.mode_pending_body,
                        stringResource(ModePending.labelRes(tag))
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
                Button(onClick = {
                    // Ignore taps while the guard dialog is already open; read the stamp at click time.
                    if (guardSeconds == null) {
                        val seconds = recentRestartSeconds(context)
                        if (seconds != null) guardSeconds = seconds
                        else restartSystemUi(context, "mode-pending")
                    }
                }) {
                    Text(stringResource(R.string.mode_pending_restart))
                }
            }
        }

        guardSeconds?.let { seconds ->
            RecentRestartDialog(
                seconds = seconds,
                onConfirm = {
                    // Clear first: the dialog is gone before the restart, so it cannot fire twice.
                    guardSeconds = null
                    restartSystemUi(context, "mode-pending")
                },
                onDismiss = { guardSeconds = null }
            )
        }
    }
}
