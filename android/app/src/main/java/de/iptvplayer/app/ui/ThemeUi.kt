package de.iptvplayer.app.ui

import de.iptvplayer.app.R
import de.iptvplayer.app.str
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import de.iptvplayer.app.IptvApp
import androidx.compose.runtime.remember

private fun Modifier.variantPreview(v: ThemeVariant): Modifier = drawBehind {
    drawRect(v.background)
    val r = 4f + 10f * v.radius
    drawRoundRect(
        v.surface,
        topLeft = Offset(size.width * 0.12f, size.height * 0.18f),
        size = Size(size.width * 0.76f, size.height * 0.28f),
        cornerRadius = CornerRadius(r, r),
    )
    drawRoundRect(
        v.accent,
        topLeft = Offset(size.width * 0.12f, size.height * 0.56f),
        size = Size(size.width * 0.76f, size.height * 0.28f),
        cornerRadius = CornerRadius(r, r),
    )
}

@Composable
internal fun DesignPage(onDone: () -> Unit) {
    val app = LocalContext.current.applicationContext as IptvApp
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    BackHandler(onBack = onDone)
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
            Text(str(R.string.settings_app_design), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            ThemeVariant.entries.forEachIndexed { i, v ->
                val selected = AppColors.variant == v
                FocusRow(onClick = { app.setTheme(v) }, highlighted = selected, modifier = if (i == 0) Modifier.focusRequester(first) else Modifier) {
                    Box(
                        Modifier.size(width = 72.dp, height = 44.dp).clip(themeShape(10)).variantPreview(v)
                            .border(1.dp, AppColors.textDim.copy(alpha = 0.4f), themeShape(10)),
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
