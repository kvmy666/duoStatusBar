package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.settings.DuoPrefs

/**
 * F5: how long ago System UI actually started, from the module's load stamp, or null when that was more
 * than a minute ago or is unknown.
 *
 * Read at click time (not at composition): the stamp can change while the screen is open, and only the
 * value at the moment of the tap decides whether the guard applies.
 */
internal fun recentRestartSeconds(context: Context): Long? =
    RestartPolicy.recentRestartSeconds(
        nowMs = System.currentTimeMillis(),
        loadMs = DuoPrefs.moduleLoadTime(context)
    )

/**
 * The extra confirmation a restart needs when the previous System UI start is under a minute old.
 *
 * Restarting again that soon can make LSPosed enter safe mode, so the message names the completed
 * seconds and [onConfirm] is the only path that restarts. Cancel reuses the app menu's wording.
 */
@Composable
internal fun RecentRestartDialog(
    seconds: Long,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.menu_restart_title)) },
        text = { Text(stringResource(R.string.restart_guard_message, seconds)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.restart_guard_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.menu_restart_cancel))
            }
        }
    )
}
