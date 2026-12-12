package de.iptvplayer.app.ui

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

/** Anzeigename der Quellen-Art. */
internal fun PlaylistKind.label() = when (this) {
    PlaylistKind.URL -> "M3U-Playlist (Adresse)"
    PlaylistKind.FILE -> "M3U-Datei (Speicher/USB)"
    PlaylistKind.XTREAM -> "Xtream Codes (Server + Zugang)"
}

private fun PlaylistKind.help() = when (this) {
    PlaylistKind.URL -> "Adresse der M3U/M3U8-Liste deines Anbieters, beginnt mit http:// oder https://. " +
        "Die Adresse enthält oft Benutzername und Passwort; sie wird verschlüsselt auf dem Gerät gespeichert."
    PlaylistKind.FILE -> "Eine .m3u/.m3u8-Datei aus dem Gerätespeicher oder von einem USB-Stick. " +
        "Beim Aktualisieren wird dieselbe Datei erneut gelesen – der Speicher muss dann erreichbar sein. " +
        "Hinweis: Fire TV Sticks haben meist keine Dateiauswahl."
    PlaylistKind.XTREAM -> "Server (z. B. http://anbieter.example:8080), Benutzername und Passwort aus den Zugangsdaten deines Anbieters. " +
        "Live-TV, Filme, Serien, Programmführer und Catch-up werden darüber geladen. Die Daten bleiben verschlüsselt auf dem Gerät."
}

/** Quelle einrichten: beim ersten Start, „Playlist hinzufügen“ und „Quelle ändern“. */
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
    // Dateiname über den ContentResolver: nicht im Haupt-Thread abfragen.
    val fileName by produceState<String?>(null, file) {
        value = file?.let { withContext(Dispatchers.IO) { displayName(context, it) } }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            // Lesezugriff auch nach einem Neustart (zum Aktualisieren).
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            file = uri.toString()
            localError = null
        }
    }

    fun submit() {
        localError = null
        val source = when (kind) {
            PlaylistKind.URL -> url.trim().takeIf { checkPlaylistUrl(it).valid }
                ?: return run { localError = "Ungültige Adresse – nur http:// oder https:// ist erlaubt." }
            PlaylistKind.FILE -> file ?: return run { localError = "Bitte zuerst eine Datei auswählen." }
            PlaylistKind.XTREAM -> runCatching { xtreamPlaylistUrl(XtreamLogin(server, user, pass)) }.getOrNull()
                ?: return run { localError = "Server (http:// oder https://), Benutzername und Passwort prüfen." }
        }
        vm.submitSource(name, kind, source)
    }

    if (state.canCancel) BackHandler(enabled = !state.busy) { vm.cancelSourceForm() }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }

    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 8.dp)) {
        val wide = maxWidth >= 720.dp
        val options: @Composable () -> Unit = {
            Column {
                Text("Art der Quelle", style = MaterialTheme.typography.labelMedium, color = AppColors.accent, modifier = Modifier.padding(start = 12.dp, bottom = 4.dp))
                PlaylistKind.entries.forEachIndexed { i, k ->
                    FocusRow(onClick = { kind = k; localError = null }, highlighted = k == kind, modifier = if (i == 0) Modifier.focusRequester(first) else Modifier) {
                        Text(if (k == kind) "●" else "○", color = if (k == kind) AppColors.accent else AppColors.textDim)
                        Spacer(Modifier.width(12.dp))
                        Text(k.label(), Modifier.weight(1f))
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
                        localError = "Auf diesem Gerät gibt es keine Dateiauswahl. Bitte „M3U-Playlist (Adresse)“ oder Xtream Codes verwenden."
                    }
                },
                error = localError ?: state.error,
                onSubmit = ::submit,
                vm = vm,
            )
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.height(HEADER_HEIGHT).fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (state.canCancel) HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Abbrechen") { if (!state.busy) vm.cancelSourceForm() }
                Text(
                    if (editing == null) "Playlist hinzufügen" else "Quelle ändern · ${editing.name}",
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
            name, onName, label = { Text("Name (optional, z. B. „Wohnzimmer“)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = exitActions, modifier = fieldMod,
        )
        when (kind) {
            PlaylistKind.URL -> {
                OutlinedTextField(
                    url, onUrl, label = { Text("M3U-Adresse") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    keyboardActions = exitActions, modifier = fieldMod,
                )
                if (checkPlaylistUrl(url.trim()).insecure) InsecureHint()
            }
            PlaylistKind.FILE -> {
                SettingsEntry("Datei auswählen …", fileName ?: "Noch keine Datei gewählt", onClick = onPickFile)
            }
            PlaylistKind.XTREAM -> {
                OutlinedTextField(
                    server, onServer, label = { Text("Server (mit Port)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    keyboardActions = exitActions, modifier = fieldMod,
                )
                OutlinedTextField(
                    user, onUser, label = { Text("Benutzername") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = exitActions, modifier = fieldMod,
                )
                OutlinedTextField(
                    pass, onPass, label = { Text("Passwort") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = exitActions, modifier = fieldMod,
                )
                if (server.trim().startsWith("http://") || (server.isNotBlank() && "://" !in server)) InsecureHint()
            }
        }
        error?.let { Text("⚠ $it", color = AppColors.warning, style = MaterialTheme.typography.bodyMedium) }
        if (state.busy) {
            Text("Wird geladen … (große Listen brauchen einige Minuten)", color = AppColors.accent)
        } else {
            Button(onClick = onSubmit) { Text(if (state.editing == null) "Hinzufügen und laden" else "Speichern und laden") }
        }
        if (state.others.isNotEmpty() && !state.busy) {
            Text("Oder zu einer anderen Playlist wechseln:", style = MaterialTheme.typography.labelMedium, color = AppColors.textDim, modifier = Modifier.padding(top = 8.dp))
            state.others.forEach { p -> SettingsEntry(p.name, p.kind.label()) { vm.switchPlaylist(p.id) } }
        }
    }
}

@Composable
private fun InsecureHint() = Text(
    "Achtung: http:// ist unverschlüsselt – Benutzername und Passwort sind im Netzwerk mitlesbar.",
    color = AppColors.warning, style = MaterialTheme.typography.bodySmall,
)

/** Dateiname einer gewählten Datei (nur zur Anzeige). */
private fun displayName(context: android.content.Context, uri: String): String = runCatching {
    context.contentResolver.query(uri.toUri(), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()?.take(120) ?: "Gewählte Datei"
