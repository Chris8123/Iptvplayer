package de.iptvplayer.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import de.iptvplayer.core.Channel
import kotlinx.coroutines.delay

@Composable
internal fun ChannelSearch(vm: MainViewModel, onPlay: (Channel) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val hits by produceState<List<Channel>?>(null, query) {
        if (query.isBlank()) {
            value = null
            return@produceState
        }
        delay(250)
        value = vm.searchChannels(query)
    }
    Column(Modifier.fillMaxSize()) {
        SearchField(query, str(R.string.search_channels)) { query = it }
        if (hits?.isEmpty() == true) Text(str(R.string.no_results), color = AppColors.textDim, modifier = Modifier.padding(12.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            itemsIndexed(hits.orEmpty()) { _, c ->
                val name = remember(c.name) { cachedDisplayName(c.name) }
                FocusRow(onClick = { onPlay(c) }) {
                    LogoTile(c.logo, name.name)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(name.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            c.group?.let { cachedDisplayName(it).name } ?: NO_GROUP,
                            style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    name.tags.forEach { Chip(it) }
                }
            }
        }
    }
}
