package de.iptvplayer.app.ui

import de.iptvplayer.app.R
import de.iptvplayer.app.str
import androidx.core.net.toUri
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.iptvplayer.core.PlaylistKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import de.iptvplayer.core.XtreamLogin
import de.iptvplayer.core.checkPlaylistUrl
import de.iptvplayer.core.xtreamLogin
import de.iptvplayer.core.xtreamPlaylistUrl

internal fun PlaylistKind.label() = when (this) {
    PlaylistKind.URL -> str(R.string.m3u_playlist_url)
    PlaylistKind.FILE -> str(R.string.m3u_file_storage_usb)
    PlaylistKind.XTREAM -> str(R.string.xtream_codes_server_login)
}

private fun PlaylistKind.help() = when (this) {
    PlaylistKind.URL -> str(R.string.address_of_your_provider_s)
    PlaylistKind.FILE -> str(R.string.an_m3u_m3u8_file_from)
    PlaylistKind.XTREAM -> str(R.string.server_e_g_http_provider)
}

@Composable
internal fun SourceScreen(state: UiState.Setup, vm: MainViewModel) {
    val context = LocalContext.current
    val editing = state.editing
    var kind by rememberSaveable(editing?.id) {
        mutableStateOf(editing?.kind ?: if (xtreamLogin(state.source) != null) PlaylistKind.XTREAM else PlaylistKind.URL)
    }
    val login = remember(state.source) { xtreamLogin(state.source) }
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    var url by rememberSaveable(state.source) { mutableStateOf(if (state.source.startsWith("content://") || login != null) "" else state.source) }
    var server by rememberSaveable(state.source) { mutableStateOf(login?.server.orEmpty()) }
    var user by rememberSaveable(state.source) { mutableStateOf(login?.username.orEmpty()) }
    var pass by rememberSaveable(state.source) { mutableStateOf(login?.password.orEmpty()) }
    var file by rememberSaveable(state.source) { mutableStateOf(state.source.takeIf { it.startsWith("content://") }) }
    var localError by remember { mutableStateOf<String?>(null) }
    var restoring by rememberSaveable { mutableStateOf(false) }

    val fileName by produceState<String?>(null, file) {
        value = file?.let { withContext(Dispatchers.IO) { displayName(context, it) } }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            file = uri.toString()
            localError = null
        }
    }

    fun submit() {
        localError = null
        val source = when (kind) {
            PlaylistKind.URL -> url.trim().takeIf { checkPlaylistUrl(it).valid }
                ?: return run { localError = str(R.string.invalid_address_only_http_or) }
            PlaylistKind.FILE -> file ?: return run { localError = str(R.string.please_choose_a_file_first) }
            PlaylistKind.XTREAM -> runCatching { xtreamPlaylistUrl(XtreamLogin(server, user, pass)) }.getOrNull()
                ?: return run { localError = str(R.string.check_server_http_or_https) }
        }
        vm.submitSource(name, kind, source)
    }

    if (restoring) {
        BackupPage(restoreOnly = true, onDone = { restoring = false }, onRestored = { vm.restart.value = true })
        return
    }
    if (state.canCancel) BackHandler(enabled = !state.busy) { vm.cancelSourceForm() }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }

    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 8.dp)) {
        val wide = maxWidth >= 720.dp
        val options: @Composable () -> Unit = {
            Column {
                Text(str(R.string.source_type), style = MaterialTheme.typography.labelMedium, color = AppColors.accent, modifier = Modifier.padding(start = 12.dp, bottom = 4.dp))
                PlaylistKind.entries.forEachIndexed { i, k ->
                    FocusRow(onClick = { kind = k; localError = null }, highlighted = k == kind, modifier = if (i == 0) Modifier.focusRequester(first) else Modifier) {
                        Text(if (k == kind) "●" else "○", color = if (k == kind) AppColors.accent else AppColors.textDim)
                        Spacer(Modifier.width(12.dp))
                        Text(k.label(), Modifier.weight(1f))
                    }
                }
                if (!state.canCancel && editing == null && !state.busy) {
                    Spacer(Modifier.height(8.dp))
                    FocusRow(onClick = { restoring = true }) {
                        Text("↺", color = AppColors.accent)
                        Spacer(Modifier.width(12.dp))
                        Text(str(R.string.restore_from_backup), Modifier.weight(1f))
                    }
                }
            }
        }
        val form: @Composable () -> Unit = {
            SourceForm(
                kind, state, name, { name = it }, url, { url = it }, server, { server = it }, user, { user = it }, pass, { pass = it },
                fileName = fileName,
                onPickFile = {
                    try {
                        picker.launch(arrayOf("*/*"))
                    } catch (e: ActivityNotFoundException) {
                        localError = str(R.string.this_device_has_no_file)
                    }
                },
                error = localError ?: state.error,
                onSubmit = ::submit,
                vm = vm,
            )
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.height(HEADER_HEIGHT).fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (state.canCancel) HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.cancel)) { if (!state.busy) vm.cancelSourceForm() }
                Text(
                    if (editing == null) str(R.string.add_playlist) else str(R.string.change_source, editing.name),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp),
                )
            }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.width(320.dp)) { options() }
                    Spacer(Modifier.width(24.dp))
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { form() }
                }
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    options()
                    Spacer(Modifier.height(12.dp))
                    form()
                }
            }
        }
    }
}

@Composable
private fun SourceForm(
    kind: PlaylistKind,
    state: UiState.Setup,
    name: String, onName: (String) -> Unit,
    url: String, onUrl: (String) -> Unit,
    server: String, onServer: (String) -> Unit,
    user: String, onUser: (String) -> Unit,
    pass: String, onPass: (String) -> Unit,
    fileName: String?,
    onPickFile: () -> Unit,
    error: String?,
    onSubmit: () -> Unit,
    vm: MainViewModel,
) {
    val (exit, exitActions) = rememberTextFieldExit()
    val fieldMod = Modifier.fillMaxWidth().then(exit)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(kind.help(), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
        OutlinedTextField(
            name, onName, label = { Text(str(R.string.name_optional_e_g_living)) }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = exitActions, modifier = fieldMod,
        )
        when (kind) {
            PlaylistKind.URL -> {
                OutlinedTextField(
                    url, onUrl, label = { Text(str(R.string.m3u_url)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    keyboardActions = exitActions, modifier = fieldMod,
                )
                if (checkPlaylistUrl(url.trim()).insecure) InsecureHint()
            }
            PlaylistKind.FILE -> {
                SettingsEntry(str(R.string.choose_file), fileName ?: str(R.string.no_file_chosen_yet), onClick = onPickFile)
            }
            PlaylistKind.XTREAM -> {
                OutlinedTextField(
                    server, onServer, label = { Text(str(R.string.server_with_port)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    keyboardActions = exitActions, modifier = fieldMod,
                )
                OutlinedTextField(
                    user, onUser, label = { Text(str(R.string.username)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = exitActions, modifier = fieldMod,
                )
                OutlinedTextField(
                    pass, onPass, label = { Text(str(R.string.password)) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = exitActions, modifier = fieldMod,
                )
                if (server.trim().startsWith("http://") || (server.isNotBlank() && "://" !in server)) InsecureHint()
            }
        }
        error?.let { Text("⚠ $it", color = AppColors.warning, style = MaterialTheme.typography.bodyMedium) }
        if (state.busy) {
            Text(str(R.string.loading_large_lists_take_a), color = AppColors.accent)
        } else {
            Button(onClick = onSubmit) { Text(if (state.editing == null) str(R.string.add_and_load) else str(R.string.save_and_load)) }
        }
        if (state.others.isNotEmpty() && !state.busy) {
            Text(str(R.string.or_switch_to_another_playlist), style = MaterialTheme.typography.labelMedium, color = AppColors.textDim, modifier = Modifier.padding(top = 8.dp))
            state.others.forEach { p -> SettingsEntry(p.name, p.kind.label()) { vm.switchPlaylist(p.id) } }
        }
    }
}

@Composable
private fun InsecureHint() = Text(
    str(R.string.warning_http_is_unencrypted_username),
    color = AppColors.warning, style = MaterialTheme.typography.bodySmall,
)

private fun displayName(context: android.content.Context, uri: String): String = runCatching {
    context.contentResolver.query(uri.toUri(), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()?.take(120) ?: str(R.string.selected_file)
