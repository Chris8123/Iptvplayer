package de.iptvplayer.app.ui

import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.OutlinedButton
import de.iptvplayer.app.ha.NoticeSize
import de.iptvplayer.app.ha.NoticePlace
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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

@Composable
internal fun haSummary(): String {
    val ha = (LocalContext.current.applicationContext as IptvApp).homeAssistant
    val status by ha.status.collectAsStateWithLifecycle()
    return status
}

@Composable
internal fun HaSettingsPage(onDone: () -> Unit) {
    var page by rememberSaveable { mutableStateOf("") }
    var last by rememberSaveable { mutableStateOf("enabled") }
    when (page) {
        "notices" -> HaNoticePage { page = "" }
        "connection" -> HaConnectionPage { page = "" }
        else -> HaMenu(last, onOpen = { last = it; page = it }, onDone)
    }
}

@Composable
private fun HaHeader(title: String, onDone: () -> Unit) {
    BackHandler(onBack = onDone)
    Row(verticalAlignment = Alignment.CenterVertically) {
        HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun HaMenu(last: String, onOpen: (String) -> Unit, onDone: () -> Unit) {
    val ha = (LocalContext.current.applicationContext as IptvApp).homeAssistant
    val status by ha.status.collectAsStateWithLifecycle()
    val style by ha.style.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<HaSettings?>(null) }
    LaunchedEffect(Unit) { saved = withContext(Dispatchers.IO) { ha.settings() } }
    val s = saved ?: return
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    fun entry(key: String) = if (key == last) Modifier.focusRequester(focus) else Modifier
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        HaHeader(str(R.string.smart_home), onDone)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FocusRow(onClick = {
                val next = s.copy(enabled = !s.enabled)
                saved = next
                if (next.enabled && next.host.isBlank()) onOpen("connection") else scope.launch(Dispatchers.IO) { ha.save(next, null) }
            }, modifier = entry("enabled")) {
                Column(Modifier.weight(1f)) {
                    Text(str(R.string.connection_to_home_assistant), style = MaterialTheme.typography.bodyLarge)
                    Text(str(R.string.status, status), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
                }
                Switch(checked = s.enabled, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
            }
            SettingsEntry(str(R.string.notices_on_screen), "${style.place.label} · ${style.size.label}", entry("notices")) { onOpen("notices") }
            SettingsEntry(str(R.string.connection_details), s.host.ifBlank { str(R.string.home_assistant_mqtt) }, entry("connection")) { onOpen("connection") }
        }
    }
}

@Composable
private fun HaNoticePage(onDone: () -> Unit) {
    val ha = (LocalContext.current.applicationContext as IptvApp).homeAssistant
    val style by ha.style.collectAsStateWithLifecycle()
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HaHeader(str(R.string.notices_on_screen), onDone)
        Text(str(R.string.notice_position), style = MaterialTheme.typography.labelMedium, color = AppColors.accent)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NoticePlace.entries.forEach { p ->
                FilterChip(selected = style.place == p, onClick = { ha.setStyle(style.copy(place = p)) }, label = { Text(p.label) },
                    modifier = if (p == NoticePlace.entries.first()) Modifier.focusRequester(first) else Modifier)
            }
        }
        Text(str(R.string.notice_size), style = MaterialTheme.typography.labelMedium, color = AppColors.accent)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NoticeSize.entries.forEach { z -> FilterChip(selected = style.size == z, onClick = { ha.setStyle(style.copy(size = z)) }, label = { Text(z.label) }) }
        }
        OutlinedButton(onClick = ha::showSample) { Text(str(R.string.notice_show_sample)) }
    }
}

@Composable
private fun HaConnectionPage(onDone: () -> Unit) {
    val ha = (LocalContext.current.applicationContext as IptvApp).homeAssistant
    val status by ha.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<HaSettings?>(null) }
    var hasPassword by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { loaded = ha.settings(); hasPassword = ha.hasPassword() }
    }
    val init = loaded ?: return
    var s by remember(init) { mutableStateOf(init) }
    var port by remember(init) { mutableStateOf(init.port.toString()) }
    var password by remember { mutableStateOf("") }
    var clearPassword by remember { mutableStateOf(false) }
    val (exit, exitActions) = rememberTextFieldExit()

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        HaHeader(str(R.string.connection_details), onDone)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(str(R.string.status, status), color = AppColors.textDim, style = MaterialTheme.typography.bodySmall)

            Text(
                str(R.string.the_app_only_connects_outbound),
                style = MaterialTheme.typography.bodySmall, color = AppColors.textDim,
            )
            OutlinedTextField(s.host, { s = s.copy(host = it.take(253)) }, label = { Text(str(R.string.broker_ip_or_name)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            OutlinedTextField(port, { v -> port = v.filter(Char::isDigit).take(5) }, label = { Text(str(R.string.port)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            OutlinedTextField(s.username, { s = s.copy(username = it.take(256)) }, label = { Text(str(R.string.user)) }, singleLine = true,
                keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            OutlinedTextField(password, { password = it.take(256); clearPassword = false },
                label = { Text(if (hasPassword && !clearPassword) str(R.string.password_saved) else str(R.string.password)) },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            if (hasPassword && password.isEmpty()) {
                FocusRow(onClick = { clearPassword = !clearPassword }) {
                    Text(str(R.string.delete_saved_password), Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodySmall)
                    Switch(checked = clearPassword, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
                }
            }
            Text(str(R.string.encryption), style = MaterialTheme.typography.labelMedium, color = AppColors.accent)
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
                Text(str(R.string.without_tls_username_password_and),
                    color = AppColors.warning, style = MaterialTheme.typography.bodySmall)
            }
            if (s.tls == HaTlsMode.PINNED) {
                OutlinedTextField(s.pin, { s = s.copy(pin = it.take(100)) }, label = { Text(str(R.string.sha_256_fingerprint_of_the)) },
                    singleLine = true, keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            }
            OutlinedTextField(s.deviceName, { s = s.copy(deviceName = it.take(40)) }, label = { Text(str(R.string.device_name_in_home_assistant)) },
                placeholder = { Text("Fernvio") }, singleLine = true, keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
            Button(onClick = {
                val save = s.copy(enabled = true, port = port.toIntOrNull() ?: 0)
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
            }) { Text(str(R.string.save_and_connect)) }
            Spacer(Modifier.height(24.dp))
        }
    }
}
