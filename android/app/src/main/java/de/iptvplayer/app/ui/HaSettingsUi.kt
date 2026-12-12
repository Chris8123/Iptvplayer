package de.iptvplayer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.ha.HaSettings
import de.iptvplayer.app.ha.HaTlsMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Kurztext für die Einstellungsübersicht. */
@Composable
internal fun haSummary(): String {
    val ha = (LocalContext.current.applicationContext as IptvApp).homeAssistant
    val status by ha.status.collectAsStateWithLifecycle()
    return status
}

/** Einstellungen für die Home-Assistant-Anbindung (MQTT-Broker). */
@Composable
internal fun HaSettingsPage(onDone: () -> Unit) {
    val ha = (LocalContext.current.applicationContext as IptvApp).homeAssistant
    val status by ha.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<HaSettings?>(null) }
    var hasPassword by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { loaded = ha.settings(); hasPassword = ha.hasPassword() }
    }
    BackHandler(onBack = onDone)
    val init = loaded ?: return
    var s by remember(init) { mutableStateOf(init) }
    var port by remember(init) { mutableStateOf(init.port.toString()) }
    var password by remember { mutableStateOf("") }
    var clearPassword by remember { mutableStateOf(false) }
    val (exit, exitActions) = rememberTextFieldExit()

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück", onClick = onDone)
            Text("Home Assistant (MQTT)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Status: $status", color = AppColors.textDim, style = MaterialTheme.typography.bodySmall)
            // Ganze Zeile fokussier- und per OK schaltbar (Fire TV: der kleine Schalter allein war nicht erreichbar).
            FocusRow(onClick = { s = s.copy(enabled = !s.enabled) }) {
                Text("Verbindung zu Home Assistant", Modifier.weight(1f).padding(start = 8.dp))
                Switch(checked = s.enabled, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
            }
            Text(
                "Die App verbindet sich nur ausgehend mit dem MQTT-Broker in deinem Heimnetz (z. B. Mosquitto-Add-on). " +
                    "Es wird kein Port geöffnet. Öffentliche Adressen werden abgelehnt.",
                style = MaterialTheme.typography.bodySmall, color = AppColors.textDim,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(s.host, { s = s.copy(host = it.take(253)) }, label = { Text("Broker (IP oder Name)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), keyboardActions = exitActions, modifier = Modifier.weight(1f).then(exit))
                OutlinedTextField(port, { v -> port = v.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), keyboardActions = exitActions, modifier = Modifier.width(110.dp).then(exit))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(s.username, { s = s.copy(username = it.take(256)) }, label = { Text("Benutzer") }, singleLine = true,
                    keyboardActions = exitActions, modifier = Modifier.weight(1f).then(exit))
                OutlinedTextField(password, { password = it.take(256); clearPassword = false },
                    label = { Text(if (hasPassword && !clearPassword) "Passwort (gespeichert)" else "Passwort") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), keyboardActions = exitActions, modifier = Modifier.weight(1f).then(exit))
            }
            if (hasPassword && password.isEmpty()) {
                FocusRow(onClick = { clearPassword = !clearPassword }) {
                    Text("Gespeichertes Passwort löschen", Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodySmall)
                    Switch(checked = clearPassword, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
                }
            }
            Text("Verschlüsselung", style = MaterialTheme.typography.labelMedium, color = AppColors.accent)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HaTlsMode.entries.forEach { m ->
                    FilterChip(selected = s.tls == m, onClick = {
                        s = s.copy(tls = m)
                        if (port == "1883" && m != HaTlsMode.OFF) port = "8883"
                        if (port == "8883" && m == HaTlsMode.OFF) port = "1883"
                    }, label = { Text(m.label) })
                }
            }
            if (s.tls == HaTlsMode.OFF) {
                Text("Ohne TLS sind Benutzer/Passwort und Befehle im WLAN mitlesbar. Nur im eigenen Heimnetz verwenden.",
                    color = AppColors.warning, style = MaterialTheme.typography.bodySmall)
            }
            if (s.tls == HaTlsMode.PINNED) {
                OutlinedTextField(s.pin, { s = s.copy(pin = it.take(100)) }, label = { Text("SHA-256-Fingerabdruck des Broker-Zertifikats") },
                    singleLine = true, keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            }
            OutlinedTextField(s.deviceName, { s = s.copy(deviceName = it.take(40)) }, label = { Text("Gerätename in Home Assistant") },
                placeholder = { Text("IPTV Player") }, singleLine = true, keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            Button(onClick = {
                val save = s.copy(port = port.toIntOrNull() ?: 0)
                val pw = when {
                    password.isNotEmpty() -> password
                    clearPassword -> ""
                    else -> null
                }
                scope.launch {
                    withContext(Dispatchers.IO) { ha.save(save, pw) }
                    password = ""
                    hasPassword = withContext(Dispatchers.IO) { ha.hasPassword() }
                    clearPassword = false
                }
            }) { Text("Speichern und verbinden") }
            Spacer(Modifier.height(24.dp))
        }
    }
}
