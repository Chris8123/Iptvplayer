package de.iptvplayer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lizenztexte der enthaltenen Open-Source-Bibliotheken (assets/third_party_licenses.txt).
 * In Abschnitte zu je 30 Zeilen geteilt, jeder fokussierbar: so scrollt das D-Pad der Fernbedienung.
 */
@Composable
internal fun LicensesPage(onDone: () -> Unit) {
    val context = LocalContext.current
    var chunks by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        chunks = withContext(Dispatchers.IO) {
            context.assets.open("third_party_licenses.txt").bufferedReader().use { it.readLines() }
                .chunked(30).map { it.joinToString("\n") }
        }
    }
    BackHandler(onBack = onDone)
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück", onClick = onDone)
            Text("Open-Source-Lizenzen", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp))
        }
        LazyColumn(Modifier.fillMaxSize()) {
            itemsIndexed(chunks) { _, text ->
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val shape = RoundedCornerShape(6.dp)
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    color = AppColors.textDim,
                    modifier = Modifier.fillMaxWidth()
                        .then(if (focused) Modifier.border(1.dp, AppColors.accent.copy(alpha = 0.5f), shape) else Modifier)
                        .background(Color.Transparent)
                        .focusable(interactionSource = interaction)
                        .padding(4.dp),
                )
            }
        }
    }
}
