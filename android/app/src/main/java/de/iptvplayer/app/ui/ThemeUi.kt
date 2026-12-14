package de.iptvplayer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import de.iptvplayer.app.IptvApp
import androidx.compose.runtime.remember

private fun Modifier.variantPreview(v: ThemeVariant): Modifier = drawBehind {
    drawRect(Brush.verticalGradient(listOf(v.backdropTop, v.background)))
    if (v.glass) {
        val r = maxOf(size.width, size.height) * 0.9f
        drawRect(Brush.radialGradient(listOf(v.glowA.copy(alpha = 0.6f), Color.Transparent), center = Offset(size.width * 0.1f, 0f), radius = r))
        drawRect(Brush.radialGradient(listOf(v.glowB.copy(alpha = 0.6f), Color.Transparent), center = Offset(size.width * 0.95f, size.height), radius = r))
    }
    val panel = Offset(size.width * 0.18f, size.height * 0.28f)
    drawRoundRect(
        v.surfaceHigh,
        topLeft = panel,
        size = androidx.compose.ui.geometry.Size(size.width * 0.64f, size.height * 0.44f),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(8f, 8f),
    )
    drawCircle(v.accent, radius = size.height * 0.07f, center = Offset(size.width * 0.28f, size.height * 0.5f))
}

@Composable
internal fun DesignPage(onDone: () -> Unit) {
    val app = LocalContext.current.applicationContext as IptvApp
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    BackHandler(onBack = onDone)
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück", onClick = onDone)
            Text("Einstellungen › App › Design", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            ThemeVariant.entries.forEachIndexed { i, v ->
                val selected = AppColors.variant == v
                FocusRow(onClick = { app.setTheme(v) }, highlighted = selected, modifier = if (i == 0) Modifier.focusRequester(first) else Modifier) {
                    Box(
                        Modifier.size(width = 72.dp, height = 44.dp).clip(RoundedCornerShape(10.dp)).variantPreview(v)
                            .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(10.dp)),
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(v.label, style = MaterialTheme.typography.bodyLarge)
                        Text(v.note, style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
                    }
                    RadioButton(selected = selected, onClick = null)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
