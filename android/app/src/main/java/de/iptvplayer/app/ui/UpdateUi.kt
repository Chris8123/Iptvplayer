package de.iptvplayer.app.ui

import de.iptvplayer.app.R
import de.iptvplayer.app.str
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.update.AppUpdater
import de.iptvplayer.app.update.AppUpdater.State

@Composable
internal fun rememberUpdater(): AppUpdater = (LocalContext.current.applicationContext as IptvApp).updater

@Composable
internal fun updateSummary(updater: AppUpdater): String {
    val s by updater.state.collectAsStateWithLifecycle()
    val v = str(R.string.installed, updater.currentVersion)
    return when (val st = s) {
        State.Idle -> str(R.string.ok_check_for_updates_now, v)
        State.Checking -> str(R.string.checking, v)
        is State.UpToDate -> str(R.string.up_to_date, v)
        is State.Available -> str(R.string.version_available_ok_to_install, v, st.info.version)
        is State.Downloading -> str(R.string.downloading, v, (st.progress * 100).toInt())
        is State.NeedsPermission -> str(R.string.allow_installation_then_ok_again, v)
        is State.Verified -> str(R.string.opening_installer, v)
        is State.Ready -> str(R.string.installation_of_started, v, st.info.version)
        is State.Failed -> str(R.string.text, v, st.message)
    }
}

internal fun onUpdateEntry(updater: AppUpdater) {
    when (val s = updater.state.value) {
        is State.Available, is State.NeedsPermission, is State.Ready, is State.Downloading, is State.Verified -> updater.dialog.value = true
        is State.Failed -> if (s.info != null) updater.dialog.value = true else updater.check()
        else -> updater.check()
    }
}

@Composable
internal fun UpdateDialog(updater: AppUpdater) {
    val visible by updater.dialog.collectAsStateWithLifecycle()
    val state by updater.state.collectAsStateWithLifecycle()

    val activity = LocalContext.current
    LaunchedEffect(state) { (state as? State.Verified)?.let { updater.openInstaller(activity, it.info) } }
    if (!visible) return
    val focus = remember { FocusRequester() }
    LaunchedEffect(state::class) { runCatching { focus.requestFocus() } }
    val close = { updater.dialog.value = false }
    when (val s = state) {
        is State.Available -> AlertDialog(
            onDismissRequest = updater::later,
            title = { Text(str(R.string.update_to_version, s.info.version)) },
            text = {
                Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    Text(str(R.string.installed_is_download_mb_from, updater.currentVersion, "%.1f".format(s.info.apkSize.toLong() / 1_048_576.0)),
                        style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
                    if (s.info.notes.isNotBlank()) Text(s.info.notes, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text(str(R.string.install_now)) } },
            dismissButton = { TextButton(updater::later) { Text(str(R.string.later)) } },
        )
        is State.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text(str(R.string.downloading_update)) },
            text = {
                Column {
                    LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                    Text(str(R.string.then_checksum_and_signature_are, (s.progress * 100).toInt()),
                        Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(updater::cancel, Modifier.focusRequester(focus)) { Text(str(R.string.cancel)) } },
        )
        is State.NeedsPermission -> AlertDialog(
            onDismissRequest = close,
            title = { Text(str(R.string.allow_installation)) },
            text = {
                Text(
                    if (s.manual) {
                        str(R.string.fire_tv_settings_my_fire)
                    } else {
                        str(R.string.in_the_window_that_opened)
                    },
                )
            },
            confirmButton = { TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text(str(R.string.install)) } },
            dismissButton = { TextButton(close) { Text(str(R.string.cancel)) } },
        )
        is State.Failed -> AlertDialog(
            onDismissRequest = close,
            title = { Text(str(R.string.update_not_possible)) },
            text = { Text(s.message) },
            confirmButton = {
                if (s.info != null) {
                    TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text(str(R.string.try_again)) }
                } else {
                    TextButton(close, Modifier.focusRequester(focus)) { Text("OK") }
                }
            },
            dismissButton = { if (s.info != null) TextButton(close) { Text(str(R.string.close)) } },
        )
        is State.Ready -> AlertDialog(
            onDismissRequest = close,
            title = { Text(str(R.string.update, s.info.version)) },
            text = { Text(str(R.string.the_android_installer_was_opened)) },
            confirmButton = { TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text(str(R.string.install)) } },
            dismissButton = { TextButton(close) { Text(str(R.string.close)) } },
        )
        is State.Verified -> AlertDialog(
            onDismissRequest = {},
            title = { Text(str(R.string.update, s.info.version)) },
            text = { Text(str(R.string.verified_opening_the_installer)) },
            confirmButton = {},
        )
        State.Checking -> AlertDialog(
            onDismissRequest = close,
            title = { Text(str(R.string.checking_for_updates)) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(close, Modifier.focusRequester(focus)) { Text(str(R.string.hide)) } },
        )
        State.Idle, is State.UpToDate -> LaunchedEffect(Unit) { close() }
    }
}
