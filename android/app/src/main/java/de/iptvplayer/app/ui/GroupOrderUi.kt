package de.iptvplayer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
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
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.iptvplayer.core.Group

private const val JUMP = 10

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GroupOrderPage(state: UiState.Ready, vm: MainViewModel, onDone: () -> Unit) {
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val hiddenGroups = remember(state) { state.groups.filter { groupKey(it.name) in state.hidden } }
    var list by remember { mutableStateOf(state.groups.filter { groupKey(it.name) !in state.hidden }) }
    var moving by remember { mutableStateOf<String?>(null) }
    var swallowOkUp by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    fun move(key: String, delta: Int) {
        val i = list.indexOfFirst { groupKey(it.name) == key }
        if (i < 0) return
        val j = (i + delta).coerceIn(0, list.lastIndex)
        if (j == i) return
        list = list.toMutableList().also { val g = it.removeAt(i); it.add(j, g) }
    }

    val movingIndex = list.indexOfFirst { groupKey(it.name) == moving }
    LaunchedEffect(movingIndex) {
        if (movingIndex >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == movingIndex }) {
            listState.scrollToItem((movingIndex - 3).coerceAtLeast(0))
        }
    }

    fun save() {
        val order = (list + hiddenGroups).map { groupKey(it.name) }
        vm.saveGroupOrder(order)
        onDone()
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)
            .onPreviewKeyEvent { ev ->
                val code = ev.nativeKeyEvent.keyCode
                val ok = code == android.view.KeyEvent.KEYCODE_DPAD_CENTER || code == android.view.KeyEvent.KEYCODE_ENTER
                if (ev.type != KeyEventType.KeyDown) {
                    if (ok && swallowOkUp) { swallowOkUp = false; return@onPreviewKeyEvent true }
                    return@onPreviewKeyEvent false
                }
                val m = moving ?: return@onPreviewKeyEvent false
                if (ok && ev.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent true
                when (code) {
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> { move(m, -1); true }
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { move(m, +1); true }
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> { move(m, -JUMP); true }
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> { move(m, +JUMP); true }
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> { moving = null; swallowOkUp = true; true }
                    android.view.KeyEvent.KEYCODE_BACK -> { moving = null; true }
                    else -> true
                }
            },
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück", onClick = onDone)
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text("Reihenfolge der Gruppen", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (keyboard) "Langes OK = verschieben · ▲▼ ein Platz · ◀▶ zehn Plätze · OK = ablegen" else "Gruppe antippen und mit ↑↓ verschieben",
                    style = MaterialTheme.typography.bodySmall, color = AppColors.textDim,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            Button(onClick = ::save) { Text("Speichern") }
            OutlinedButton(onClick = { vm.saveGroupOrder(emptyList()); onDone() }) { Text("Zurücksetzen") }
        }
        Text(
            "Die Nummern der Sender richten sich nach dieser Reihenfolge. Ausgeblendete Gruppen stehen am Ende.",
            style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, modifier = Modifier.padding(bottom = 4.dp),
        )
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            itemsIndexed(list, key = { _, g -> groupKey(g.name) }) { i, g -> OrderRow(g, i + 1, moving == groupKey(g.name), keyboard, { moving = groupKey(g.name) }, ::move) }
        }
    }
}

@Composable
private fun OrderRow(g: Group, position: Int, isMoving: Boolean, keyboard: Boolean, onSelect: () -> Unit, move: (String, Int) -> Unit) {
    val key = groupKey(g.name)
    FocusRow(onClick = onSelect, onLongClick = onSelect, highlighted = isMoving) {
        Text("$position", Modifier.width(44.dp), style = MaterialTheme.typography.labelMedium, color = AppColors.textDim)
        Text(g.name ?: NO_GROUP, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (isMoving) AppColors.accent else AppColors.text)
        Text("${g.channelCount}", style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
        if (isMoving && keyboard) {
            Spacer(Modifier.width(8.dp))
            Text("▲▼", color = AppColors.accent)
        }
        if (!keyboard) {
            HeaderIcon(Icons.Filled.KeyboardArrowUp, "Nach oben") { move(key, -1) }
            HeaderIcon(Icons.Filled.KeyboardArrowDown, "Nach unten") { move(key, +1) }
        }
    }
}
