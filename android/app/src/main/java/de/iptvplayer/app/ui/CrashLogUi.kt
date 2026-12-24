package de.iptvplayer.app.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import de.iptvplayer.app.CrashLog
import de.iptvplayer.app.R
import de.iptvplayer.app.str

@Composable
internal fun CrashLogPage(onDone: () -> Unit) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf(CrashLog.entries(context)) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    BackHandler(onBack = onDone)
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
            Text(str(R.string.crash_log), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
        }
        if (entries.isEmpty()) {
            Text(str(R.string.crash_log_empty), color = AppColors.textDim, modifier = Modifier.padding(12.dp))
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            Button(
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, entries.joinToString("\n\n"))
                    runCatching { context.startActivity(Intent.createChooser(send, null)) }
                },
                modifier = Modifier.focusRequester(first),
            ) { Text(str(R.string.share)) }
            OutlinedButton(onClick = { CrashLog.clear(context); entries = emptyList() }) { Text(str(R.string.clear_list)) }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(entries) { FocusRow(onClick = {}) { Text(it, style = MaterialTheme.typography.bodySmall, color = AppColors.textDim) } }
        }
    }
}
