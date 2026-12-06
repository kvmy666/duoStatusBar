package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.kvmy666.duostatusbar.R

/**
 * The one top-left menu on every shell page. It holds actions that belong to the app as a whole
 * rather than to a single settings card.
 *
 * A restart asks first: the confirm action is the only path to [restartSystemUi], and the warning
 * states that repeated restarts can trip LSPosed's safe mode. The restart helper itself is not
 * duplicated here; it already reports the real success or failure.
 */
@Composable
internal fun DuoTopLeftMenu(
    modifier: Modifier = Modifier,
    onRestart: (Context) -> Unit = { context -> restartSystemUi(context, "app-menu") }
) {
    val context = LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }
    // Set only when the previous System UI start is under a minute old; the normal dialog is not shown.
    var recentRestart by remember { mutableStateOf<Long?>(null) }

    Box(modifier) {
        IconButton(
            onClick = { menuOpen = true },
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Menu,
                contentDescription = stringResource(R.string.menu_title),
                tint = MaterialTheme.colorScheme.onBackground
            )
        }
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false }
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_restart_system_ui)) },
                onClick = {
                    menuOpen = false
                    // Read the stamp now, not at composition: it changes when System UI restarts.
                    val seconds = recentRestartSeconds(context)
                    if (seconds != null) {
                        recentRestart = seconds
                    } else {
                        confirmRestart = true
                    }
                }
            )
        }
    }

    recentRestart?.let { seconds ->
        RecentRestartDialog(
            seconds = seconds,
            onConfirm = {
                recentRestart = null
                onRestart(context)
            },
            onDismiss = { recentRestart = null }
        )
    }

    if (confirmRestart) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            title = { Text(stringResource(R.string.menu_restart_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.menu_restart_body))
                    Text(stringResource(R.string.menu_restart_warning))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRestart = false
                        onRestart(context)
                    }
                ) { Text(stringResource(R.string.menu_restart_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestart = false }) {
                    Text(stringResource(R.string.menu_restart_cancel))
                }
            }
        )
    }
}
