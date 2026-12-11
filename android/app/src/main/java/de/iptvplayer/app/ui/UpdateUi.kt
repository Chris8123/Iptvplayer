package de.iptvplayer.app.ui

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

/** Kurztext für die Einstellungen. */
@Composable
internal fun updateSummary(updater: AppUpdater): String {
    val s by updater.state.collectAsStateWithLifecycle()
    val v = "Installiert: ${updater.currentVersion}"
    return when (val st = s) {
        State.Idle -> "$v · OK = jetzt nach Updates suchen"
        State.Checking -> "$v · Suche läuft …"
        is State.UpToDate -> "$v · Aktuell"
        is State.Available -> "$v · Version ${st.info.version} verfügbar – OK zum Installieren"
        is State.Downloading -> "$v · Lädt ${(st.progress * 100).toInt()} % …"
        is State.NeedsPermission -> "$v · Installation erlauben, dann erneut OK"
        is State.Verified -> "$v · Installer wird geöffnet …"
        is State.Ready -> "$v · Installation von ${st.info.version} gestartet"
        is State.Failed -> "$v · ⚠ ${st.message}"
    }
}

internal fun onUpdateEntry(updater: AppUpdater) {
    when (val s = updater.state.value) {
        is State.Available, is State.NeedsPermission, is State.Ready, is State.Downloading, is State.Verified -> updater.dialog.value = true
        is State.Failed -> if (s.info != null) updater.dialog.value = true else updater.check()
        else -> updater.check()
    }
}

/** Update-Hinweis als Dialog; Knöpfe per D-Pad erreichbar, Fokus startet auf der Hauptaktion. */
@Composable
internal fun UpdateDialog(updater: AppUpdater) {
    val visible by updater.dialog.collectAsStateWithLifecycle()
    val state by updater.state.collectAsStateWithLifecycle()
    // Installer direkt nach dem Download aus der Activity öffnen (auch wenn der Dialog ausgeblendet ist;
    // ist die App im Hintergrund, erst bei der Rückkehr).
    val activity = LocalContext.current
    LaunchedEffect(state) { (state as? State.Verified)?.let { updater.openInstaller(activity, it.info) } }
    if (!visible) return
    val focus = remember { FocusRequester() }
    LaunchedEffect(state::class) { runCatching { focus.requestFocus() } }
    val close = { updater.dialog.value = false }
    when (val s = state) {
        is State.Available -> AlertDialog(
            onDismissRequest = updater::later,
            title = { Text("Update auf Version ${s.info.version}") },
            text = {
                Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    Text("Installiert ist ${updater.currentVersion}. Download ${"%.1f".format(s.info.apkSize.toLong() / 1_048_576.0)} MB von GitHub.",
                        style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
                    if (s.info.notes.isNotBlank()) Text(s.info.notes, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text("Jetzt installieren") } },
            dismissButton = { TextButton(updater::later) { Text("Später") } },
        )
        is State.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Update wird geladen …") },
            text = {
                Column {
                    LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${(s.progress * 100).toInt()} % – danach werden Prüfsumme und Signatur geprüft.",
                        Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(updater::cancel, Modifier.focusRequester(focus)) { Text("Abbrechen") } },
        )
        is State.NeedsPermission -> AlertDialog(
            onDismissRequest = close,
            title = { Text("Installation erlauben") },
            text = {
                Text(
                    if (s.manual) {
                        "Fire TV: Einstellungen → Mein Fire TV → Entwickleroptionen → Apps unbekannter Herkunft → " +
                            "„IPTV Player“ einschalten. Danach hier „Installieren“ wählen."
                    } else {
                        "Bitte im geöffneten Fenster „Dieser Quelle vertrauen“ / „Aus dieser Quelle zulassen“ für den " +
                            "IPTV Player einschalten, zurückkehren und „Installieren“ wählen."
                    },
                )
            },
            confirmButton = { TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text("Installieren") } },
            dismissButton = { TextButton(close) { Text("Abbrechen") } },
        )
        is State.Failed -> AlertDialog(
            onDismissRequest = close,
            title = { Text("Update nicht möglich") },
            text = { Text(s.message) },
            confirmButton = {
                if (s.info != null) {
                    TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text("Erneut versuchen") }
                } else {
                    TextButton(close, Modifier.focusRequester(focus)) { Text("OK") }
                }
            },
            dismissButton = { if (s.info != null) TextButton(close) { Text("Schließen") } },
        )
        is State.Ready -> AlertDialog(
            onDismissRequest = close,
            title = { Text("Update ${s.info.version}") },
            text = { Text("Der Android-Installer wurde geöffnet. Falls er geschlossen wurde, hier erneut starten.") },
            confirmButton = { TextButton({ updater.install(s.info) }, Modifier.focusRequester(focus)) { Text("Installieren") } },
            dismissButton = { TextButton(close) { Text("Schließen") } },
        )
        is State.Verified -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Update ${s.info.version}") },
            text = { Text("Geprüft – der Installer wird geöffnet …") },
            confirmButton = {},
        )
        State.Checking -> AlertDialog(
            onDismissRequest = close,
            title = { Text("Suche nach Updates …") },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(close, Modifier.focusRequester(focus)) { Text("Ausblenden") } },
        )
        State.Idle, is State.UpToDate -> LaunchedEffect(Unit) { close() }
    }
}
