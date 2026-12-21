package de.iptvplayer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.Lang
import de.iptvplayer.app.LangChoice
import de.iptvplayer.app.R
import de.iptvplayer.app.str

internal fun LangChoice.displayName(): String = when (this) {
    LangChoice.SYSTEM -> str(R.string.language_system)
    LangChoice.GERMAN -> str(R.string.language_german)
    LangChoice.ENGLISH -> str(R.string.language_english)
    LangChoice.TURKISH -> str(R.string.language_turkish)
    LangChoice.SPANISH -> str(R.string.language_spanish)
    LangChoice.RUSSIAN -> str(R.string.language_russian)
    LangChoice.ALBANIAN -> str(R.string.language_albanian)
}

@Composable
internal fun LanguagePage(onDone: () -> Unit) {
    val app = LocalContext.current.applicationContext as IptvApp
    val selectedFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { selectedFocus.requestFocus() } }
    BackHandler(onBack = onDone)
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
            Text(str(R.string.settings_app_language), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            LangChoice.entries.forEach { choice ->
                val selected = Lang.choice == choice
                FocusRow(
                    onClick = {
                        if (!selected) {
                            Lang.set(choice)
                            Thread({ app.homeAssistant.restart() }, "ha-restart").start()
                        }
                    },
                    highlighted = selected,
                    modifier = if (selected) Modifier.focusRequester(selectedFocus) else Modifier,
                ) {
                    Text(choice.displayName(), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    RadioButton(selected = selected, onClick = null)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
