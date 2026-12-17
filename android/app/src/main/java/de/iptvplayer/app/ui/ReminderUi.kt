package de.iptvplayer.app.ui

import de.iptvplayer.app.R
import de.iptvplayer.app.str
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.player.PlayerViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val REMINDER_SHOW_MS = 3 * 60_000L

@Composable
internal fun ReminderDialog(vm: MainViewModel, player: PlayerViewModel) {
    val r by player.reminder.collectAsStateWithLifecycle()
    val reminder = r ?: return
    val scope = rememberCoroutineScope()
    var error by remember(reminder) { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(reminder) {
        runCatching { focus.requestFocus() }
        delay(REMINDER_SHOW_MS)
        player.dismissReminder()
    }
    val min = ((reminder.start - System.currentTimeMillis() / 1000) / 60).coerceAtLeast(0)
    AlertDialog(
        onDismissRequest = player::dismissReminder,
        title = { Text(str(R.string.reminder_title, if (min > 0) str(R.string.in_min, min) else str(R.string.now_word), reminder.channel)) },
        text = { Text(error ?: reminder.title) },
        confirmButton = {
            Button(
                onClick = {
                    val s = vm.state.value as? UiState.Ready
                    if (s == null) { error = str(R.string.channel_list_is_still_loading); return@Button }
                    val lineup = buildLineup(s.groups.filter { groupKey(it.name) !in s.hidden }, s.favoritesCount, s.recentCount)
                    scope.launch {
                        if (!player.switchToReminder(lineup)) error = str(R.string.channel_is_not_in_the)
                    }
                },
                modifier = Modifier.focusRequester(focus),
            ) { Text(str(R.string.switch_now)) }
        },
        dismissButton = { TextButton(onClick = player::dismissReminder) { Text(str(R.string.later)) } },
    )
}
