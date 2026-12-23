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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import de.iptvplayer.core.PinOutcome
import de.iptvplayer.core.VodKind
import kotlinx.coroutines.launch

private const val PIN_MAX_DIGITS = 8

internal fun pinError(outcome: PinOutcome): String? = when (outcome) {
    PinOutcome.Ok -> null
    is PinOutcome.Wrong -> str(R.string.pin_wrong, outcome.triesLeft.toInt())
    is PinOutcome.Wait -> str(R.string.pin_wait, outcome.secs.toInt())
    PinOutcome.Invalid -> str(R.string.pin_invalid)
    PinOutcome.NotSet -> str(R.string.pin_invalid)
    PinOutcome.Failed -> str(R.string.pin_failed)
}

@Composable
internal fun PinDialog(title: String, labels: List<String>, onSubmit: suspend (List<String>) -> String?, onClose: (Boolean) -> Unit) {
    val values = remember { mutableStateListOf<String>().apply { repeat(labels.size) { add("") } } }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val (exit, _) = rememberTextFieldExit()
    val requesters = remember { List(labels.size) { FocusRequester() } }
    LaunchedEffect(Unit) { runCatching { requesters.first().requestFocus() } }
    val submit = {
        if (!busy && values.all { it.isNotEmpty() }) {
            busy = true
            scope.launch {
                val message = onSubmit(values.toList())
                busy = false
                if (message == null) {
                    onClose(true)
                } else {
                    error = message
                    for (i in values.indices) values[i] = ""
                    runCatching { requesters.first().requestFocus() }
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = { onClose(false) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                labels.forEachIndexed { i, label ->
                    val last = i == labels.lastIndex
                    OutlinedTextField(
                        value = values[i],
                        onValueChange = { v -> values[i] = v.filter(Char::isDigit).take(PIN_MAX_DIGITS); error = null },
                        label = { Text(label) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = if (last) ImeAction.Done else ImeAction.Next),
                        keyboardActions = KeyboardActions(
                            onDone = { if (last) submit() else runCatching { requesters[i + 1].requestFocus() } },
                            onNext = { runCatching { requesters.getOrNull(i + 1)?.requestFocus() } },
                        ),
                        modifier = Modifier.fillMaxWidth().focusRequester(requesters[i]).then(exit),
                    )
                }
                if (labels.size > 1 && error == null) {
                    val waiting = values.last().isEmpty()
                    Text(
                        str(R.string.pin_repeat_hint),
                        color = if (waiting) AppColors.accent else AppColors.textDim,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                error?.let { Text(it, color = AppColors.warning, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }, enabled = !busy && values.all { it.isNotEmpty() }) { Text(str(R.string.pin_confirm)) }
        },
        dismissButton = { TextButton(onClick = { onClose(false) }) { Text(str(R.string.cancel)) } },
    )
}

@Composable
internal fun pinSummary(vm: MainViewModel): String {
    val set by vm.pinIsSet.collectAsStateWithLifecycle()
    val unlocked by vm.pinIsUnlocked.collectAsStateWithLifecycle()
    return when {
        !set -> str(R.string.pin_summary_off)
        unlocked -> str(R.string.pin_summary_unlocked)
        else -> str(R.string.pin_summary_locked)
    }
}

@Composable
internal fun PinPage(state: UiState.Ready, vm: MainViewModel, onDone: () -> Unit) {
    val isSet by vm.pinIsSet.collectAsStateWithLifecycle()
    val unlocked by vm.pinIsUnlocked.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf("") }
    var groups by remember { mutableStateOf(false) }
    var vodKind by remember { mutableStateOf<VodKind?>(null) }
    val first = remember { FocusRequester() }
    LaunchedEffect(isSet, unlocked, groups) { runCatching { first.requestFocus() } }
    BackHandler { if (groups) groups = false else if (vodKind != null) vodKind = null else onDone() }

    if (groups) {
        PinGroups(state, vm) { groups = false }
        return
    }
    vodKind?.let { kind ->
        PinVodCategories(kind, vm) { vodKind = null }
        return
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(Modifier.height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
            Text(str(R.string.pin_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Text(str(R.string.pin_intro), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            when {
                !isSet -> SettingsEntry(str(R.string.pin_set_action), str(R.string.pin_set_action_hint), Modifier.focusRequester(first)) { dialog = "set" }
                !unlocked -> SettingsEntry(str(R.string.pin_unlock_action), str(R.string.pin_unlock_action_hint), Modifier.focusRequester(first)) { dialog = "unlock" }
                else -> {
                    val count by produceState(0, state.groups) { value = vm.protectedGroupKeys().size }
                    SettingsEntry(str(R.string.pin_groups), str(R.string.pin_groups_hint, count, state.groups.size), Modifier.focusRequester(first)) { groups = true }
                    SettingsEntry(str(R.string.pin_movies), str(R.string.pin_categories_hint)) { vodKind = VodKind.MOVIE }
                    SettingsEntry(str(R.string.pin_series), str(R.string.pin_categories_hint)) { vodKind = VodKind.SERIES }
                    Text(str(R.string.pin_channels_hint), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                    SettingsEntry(str(R.string.pin_lock_now), str(R.string.pin_lock_now_hint)) { vm.lockPin() }
                    SettingsEntry(str(R.string.pin_change), "") { dialog = "change" }
                    SettingsEntry(str(R.string.pin_remove), str(R.string.pin_remove_hint)) { dialog = "remove" }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    val mismatch = { a: String, b: String -> if (a == b) null else str(R.string.pin_mismatch) }
    when (dialog) {
        "set" -> PinDialog(str(R.string.pin_set_action), listOf(str(R.string.pin_field), str(R.string.pin_field_repeat)), { v ->
            mismatch(v[0], v[1]) ?: pinError(vm.setPin(v[0], null))
        }) { dialog = "" }
        "unlock" -> PinDialog(str(R.string.pin_unlock_action), listOf(str(R.string.pin_field)), { v -> pinError(vm.unlockPin(v[0])) }) { dialog = "" }
        "change" -> PinDialog(
            str(R.string.pin_change),
            listOf(str(R.string.pin_field_old), str(R.string.pin_field_new), str(R.string.pin_field_repeat)),
            { v -> mismatch(v[1], v[2]) ?: pinError(vm.setPin(v[1], v[0])) },
        ) { dialog = "" }
        "remove" -> PinDialog(str(R.string.pin_remove_confirm), listOf(str(R.string.pin_field_old)), { v -> pinError(vm.removePin(v[0])) }) { dialog = "" }
    }
}

@Composable
private fun PinGroups(state: UiState.Ready, vm: MainViewModel, onDone: () -> Unit) {
    var protectedKeys by remember { mutableStateOf<Set<String>?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { protectedKeys = vm.protectedGroupKeys() }
    val current = protectedKeys ?: return
    val all = remember(state.groups) { state.groups.map { groupKey(it.name) }.toSet() }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(Modifier.height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
            Text(str(R.string.pin_groups), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
        }
        GroupEditor(
            state.groups,
            all - current,
            { names, hide ->
                val keys = names.map(::groupKey).toSet()
                protectedKeys = if (hide) (protectedKeys ?: emptySet()) - keys else (protectedKeys ?: emptySet()) + keys
                scope.launch { names.forEach { vm.setGroupProtected(it, !hide) } }
            },
            help = str(R.string.pin_groups_note),
        )
    }
}

@Composable
private fun PinVodCategories(kind: VodKind, vm: MainViewModel, onDone: () -> Unit) {
    var categories by remember { mutableStateOf<List<de.iptvplayer.core.Group>?>(null) }
    var protectedKeys by remember { mutableStateOf<Set<String>?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(kind) {
        categories = vm.vodCategoryGroups(kind)
        protectedKeys = vm.protectedVodCategories(kind)
    }
    val list = categories ?: return
    val current = protectedKeys ?: return
    val all = remember(list) { list.map { groupKey(it.name) }.toSet() }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(Modifier.height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
            Text(
                str(if (kind == VodKind.MOVIE) R.string.pin_movies else R.string.pin_series),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp),
            )
        }
        GroupEditor(
            list,
            all - current,
            { names, hide ->
                val keys = names.map(::groupKey).toSet()
                protectedKeys = if (hide) (protectedKeys ?: emptySet()) - keys else (protectedKeys ?: emptySet()) + keys
                scope.launch { names.forEach { n -> n?.let { vm.setVodCategoryProtected(kind, it, !hide) } } }
            },
            help = str(R.string.pin_groups_note),
            noun = str(R.string.pin_categories_noun),
        )
    }
}
