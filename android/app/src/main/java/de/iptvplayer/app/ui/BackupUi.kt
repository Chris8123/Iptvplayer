package de.iptvplayer.app.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.R
import de.iptvplayer.app.data.BackupManager
import de.iptvplayer.app.str
import de.iptvplayer.core.BackupDocument
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.SmbFile
import de.iptvplayer.core.SmbTarget
import de.iptvplayer.core.StoreException
import de.iptvplayer.core.backupDecrypt
import de.iptvplayer.core.backupEncrypt
import de.iptvplayer.core.backupFileName
import de.iptvplayer.core.smbList
import de.iptvplayer.core.smbRead
import de.iptvplayer.core.smbTest
import de.iptvplayer.core.smbWrite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.TimeZone

private const val MAX_BACKUP_BYTES = 32 * 1024 * 1024
private const val MIN_PASSWORD = 8

private sealed interface Action {
    data class ExportUri(val uri: Uri) : Action
    data class ExportFolder(val file: File) : Action
    data object ExportSmb : Action
    data class Import(val bytes: ByteArray) : Action
}

private sealed interface Step {
    data object Menu : Step
    data object SmbForm : Step
    data class PickRemote(val files: List<SmbFile>) : Step
    data class PickLocal(val files: List<File>) : Step
    data class Password(val action: Action) : Step
    data class Busy(val text: String) : Step
    data class Result(val ok: Boolean, val text: String, val restored: Boolean = false) : Step
}

private fun backupFolder(app: IptvApp): File? = app.getExternalFilesDir("backup")?.apply { mkdirs() }

private fun newFileName(): String {
    val now = System.currentTimeMillis()
    return backupFileName(((now + TimeZone.getDefault().getOffset(now)) / 1000).toULong())
}

private fun readLimited(open: () -> java.io.InputStream?): ByteArray {
    val input = open() ?: throw IOException()
    input.use {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = it.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BACKUP_BYTES) throw IOException()
        }
        return out.toByteArray()
    }
}

private fun message(e: Throwable): String = when (e) {
    is CoreException -> e.message ?: str(R.string.backup_failed)
    is StoreException -> e.message ?: str(R.string.backup_failed)
    is OutOfMemoryError -> str(R.string.not_enough_memory_for_this)
    else -> str(R.string.backup_failed)
}

@Composable
internal fun BackupPage(restoreOnly: Boolean, onDone: () -> Unit, onRestored: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as IptvApp
    val manager = remember { BackupManager(app) }
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<Step>(Step.Menu) }
    var smbThen by remember { mutableStateOf<(() -> Unit)?>(null) }
    var smbVersion by remember { mutableStateOf(0) }
    val smb = remember(smbVersion) { manager.smbTarget() }

    BackHandler {
        when (val s = step) {
            Step.Menu -> onDone()
            is Step.Busy -> Unit
            is Step.Result -> if (s.restored) onRestored() else step = Step.Menu
            else -> step = Step.Menu
        }
    }

    fun fail(e: Throwable) { step = Step.Result(false, message(e)) }

    fun runExport(action: Action, password: String) {
        step = Step.Busy(str(R.string.backup_working_export))
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    val collected = manager.collect()
                    val blob = backupEncrypt(collected.document, password)
                    val line = when (action) {
                        is Action.ExportUri -> {
                            val out = context.contentResolver.openOutputStream(action.uri, "wt") ?: throw IOException()
                            out.use { it.write(blob) }
                            str(R.string.backup_done_file)
                        }
                        is Action.ExportFolder -> {
                            action.file.writeBytes(blob)
                            str(R.string.backup_done_app_folder, action.file.absolutePath)
                        }
                        Action.ExportSmb -> {
                            val name = newFileName()
                            smbWrite(manager.smbTarget() ?: throw IOException(), name, blob)
                            str(R.string.backup_done_smb, name)
                        }
                        is Action.Import -> throw IllegalStateException()
                    }
                    if (collected.skippedFilePlaylists > 0) line + "\n" + str(R.string.backup_skipped_file_playlists, collected.skippedFilePlaylists) else line
                }
                step = Step.Result(true, text)
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    fun runImport(bytes: ByteArray, password: String) {
        step = Step.Busy(str(R.string.backup_working_import))
        scope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    val doc: BackupDocument = backupDecrypt(bytes, password)
                    manager.restore(doc)
                    doc.playlists.size
                }
                step = Step.Result(true, str(R.string.backup_done_restore, count), restored = true)
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    val createLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) step = Step.Password(Action.ExportUri(uri))
    }
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            step = Step.Busy(str(R.string.backup_reading))
            scope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) { readLimited { context.contentResolver.openInputStream(uri) } }
                    step = Step.Password(Action.Import(bytes))
                } catch (e: Throwable) {
                    step = Step.Result(false, str(R.string.backup_file_unreadable))
                }
            }
        }
    }

    fun exportFile() {
        try {
            createLauncher.launch(newFileName())
        } catch (e: ActivityNotFoundException) {
            val dir = backupFolder(app)
            step = if (dir == null) Step.Result(false, str(R.string.backup_no_file_picker, "-"))
            else Step.Password(Action.ExportFolder(File(dir, newFileName())))
        }
    }

    fun importFile() {
        try {
            openLauncher.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            val dir = backupFolder(app)
            val files = dir?.listFiles { f -> f.isFile && f.name.endsWith(".fvbak") }?.sortedByDescending { it.name }.orEmpty()
            step = if (files.isEmpty()) Step.Result(false, str(R.string.backup_no_file_picker, dir?.absolutePath ?: "-"))
            else Step.PickLocal(files)
        }
    }

    fun withSmb(then: () -> Unit) {
        if (smb != null) then() else { smbThen = then; step = Step.SmbForm }
    }

    fun importSmb() {
        step = Step.Busy(str(R.string.backup_reading))
        scope.launch {
            try {
                val files = withContext(Dispatchers.IO) { smbList(manager.smbTarget() ?: throw IOException()) }
                step = if (files.isEmpty()) Step.Result(false, str(R.string.backup_smb_none)) else Step.PickRemote(files)
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    when (val s = step) {
        Step.Menu -> BackupMenu(restoreOnly, smb, onBack = onDone,
            onExportFile = ::exportFile,
            onExportSmb = { withSmb { step = Step.Password(Action.ExportSmb) } },
            onImportFile = ::importFile,
            onImportSmb = { withSmb(::importSmb) },
            onSmbSetup = { smbThen = null; step = Step.SmbForm })
        Step.SmbForm -> SmbForm(manager, smb, scope, onBack = { step = Step.Menu }, onRemoved = { smbVersion++; smbThen = null; step = Step.Menu }, onSaved = {
            smbVersion++
            val next = smbThen
            smbThen = null
            if (next != null) next() else step = Step.Menu
        })
        is Step.PickRemote -> PickList(str(R.string.backup_choose), s.files.map { it.name to formatSize(it.size.toLong()) }, onBack = { step = Step.Menu }) { i ->
            val name = s.files[i].name
            step = Step.Busy(str(R.string.backup_reading))
            scope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) { smbRead(manager.smbTarget() ?: throw IOException(), name) }
                    step = Step.Password(Action.Import(bytes))
                } catch (e: Throwable) {
                    fail(e)
                }
            }
        }
        is Step.PickLocal -> PickList(str(R.string.backup_choose), s.files.map { it.name to formatSize(it.length()) }, onBack = { step = Step.Menu }) { i ->
            step = Step.Busy(str(R.string.backup_reading))
            scope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) { readLimited { s.files[i].inputStream() } }
                    step = Step.Password(Action.Import(bytes))
                } catch (e: Throwable) {
                    step = Step.Result(false, str(R.string.backup_file_unreadable))
                }
            }
        }
        is Step.Password -> {
            BackupMenu(restoreOnly, smb, onBack = {}, onExportFile = {}, onExportSmb = {}, onImportFile = {}, onImportSmb = {}, onSmbSetup = {})
            val exporting = s.action !is Action.Import
            PasswordDialog(
                exporting = exporting,
                warnReplace = !exporting && !restoreOnly,
                onCancel = { step = Step.Menu },
                onConfirm = { pw -> if (exporting) runExport(s.action, pw) else runImport((s.action as Action.Import).bytes, pw) },
            )
        }
        is Step.Busy -> Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
            Text(s.text, style = MaterialTheme.typography.titleMedium, color = AppColors.accent)
        }
        is Step.Result -> {
            val first = remember { FocusRequester() }
            LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
            Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    (if (s.ok) "✓ " else "⚠ ") + s.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (s.ok) AppColors.text else AppColors.warning,
                )
                Button(onClick = { if (s.restored) onRestored() else step = Step.Menu }, modifier = Modifier.focusRequester(first)) {
                    Text(if (s.restored) str(R.string.backup_restart) else str(R.string.back))
                }
            }
        }
    }
}

private fun formatSize(bytes: Long): String = if (bytes < 1024 * 1024) "${(bytes + 1023) / 1024} KB" else "%.1f MB".format(bytes / 1048576.0)

@Composable
private fun BackupMenu(
    restoreOnly: Boolean,
    smb: SmbTarget?,
    onBack: () -> Unit,
    onExportFile: () -> Unit,
    onExportSmb: () -> Unit,
    onImportFile: () -> Unit,
    onImportSmb: () -> Unit,
    onSmbSetup: () -> Unit,
) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    val target = smb?.let { "\\\\${it.host}\\${it.share}" }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onBack)
            Text(
                if (restoreOnly) str(R.string.restore_from_backup) else str(R.string.backup_title),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp),
            )
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (!restoreOnly) {
                SettingsEntry(str(R.string.backup_export_file), str(R.string.backup_export_file_hint), Modifier.focusRequester(first), onExportFile)
                SettingsEntry(
                    str(R.string.backup_export_smb),
                    target?.let { str(R.string.backup_to_share, it) } ?: str(R.string.backup_smb_not_set),
                    onClick = onExportSmb,
                )
            }
            SettingsEntry(
                str(R.string.backup_import_file), str(R.string.backup_import_file_hint),
                if (restoreOnly) Modifier.focusRequester(first) else Modifier, onImportFile,
            )
            SettingsEntry(
                str(R.string.backup_import_smb),
                target?.let { str(R.string.backup_from_share, it) } ?: str(R.string.backup_smb_not_set),
                onClick = onImportSmb,
            )
            SettingsEntry(str(R.string.backup_smb_setup), str(R.string.backup_smb_setup_hint), onClick = onSmbSetup)
            Text(
                str(R.string.backup_contents),
                style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, modifier = Modifier.padding(12.dp),
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun PickList(title: String, rows: List<Pair<String, String>>, onBack: () -> Unit, onPick: (Int) -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onBack)
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            rows.forEachIndexed { i, (name, info) ->
                SettingsEntry(name, info, if (i == 0) Modifier.focusRequester(first) else Modifier) { onPick(i) }
            }
        }
    }
}

@Composable
private fun PasswordDialog(exporting: Boolean, warnReplace: Boolean, onCancel: () -> Unit, onConfirm: (String) -> Unit) {
    var pw by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    val (exit, exitActions) = rememberTextFieldExit()
    val transform: VisualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation()
    val error = when {
        !exporting -> null
        pw.isNotEmpty() && pw.length < MIN_PASSWORD -> str(R.string.backup_password_short, MIN_PASSWORD)
        again.isNotEmpty() && again != pw -> str(R.string.backup_password_mismatch)
        else -> null
    }
    val valid = if (exporting) pw.length >= MIN_PASSWORD && pw == again else pw.isNotEmpty()
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (exporting) str(R.string.backup_password_title_export) else str(R.string.backup_password_title_import)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (exporting) str(R.string.backup_password_hint_export) else if (warnReplace) str(R.string.backup_password_hint_replace) else str(R.string.backup_password_hint_import),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(pw, { pw = it.take(256) }, label = { Text(str(R.string.backup_password)) }, singleLine = true,
                    visualTransformation = transform, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
                if (exporting) {
                    OutlinedTextField(again, { again = it.take(256) }, label = { Text(str(R.string.backup_password_repeat)) }, singleLine = true,
                        visualTransformation = transform, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        keyboardActions = exitActions, modifier = Modifier.fillMaxWidth().then(exit))
                }
                FocusRow(onClick = { show = !show }) {
                    Text(str(R.string.backup_password_show), Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodySmall)
                    Switch(checked = show, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
                }
                error?.let { Text(it, color = AppColors.warning, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(pw) }, enabled = valid) {
                Text(if (exporting) str(R.string.backup_start_export) else str(R.string.backup_start_import))
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(str(R.string.cancel)) } },
    )
}

@Composable
private fun SmbForm(manager: BackupManager, current: SmbTarget?, scope: CoroutineScope, onBack: () -> Unit, onRemoved: () -> Unit, onSaved: () -> Unit) {
    var host by remember { mutableStateOf(current?.host.orEmpty()) }
    var port by remember { mutableStateOf(current?.port?.toInt()?.takeIf { it != 0 && it != 445 }?.toString().orEmpty()) }
    var share by remember { mutableStateOf(current?.share.orEmpty()) }
    var folder by remember { mutableStateOf(current?.folder ?: "Fernvio") }
    var user by remember { mutableStateOf(current?.username.orEmpty()) }
    var pass by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf(current?.domain.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var ok by remember { mutableStateOf(false) }
    val (exit, exitActions) = rememberTextFieldExit()
    val fieldMod = Modifier.fillMaxWidth().then(exit)
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = { if (!busy) onBack() })
            Text(str(R.string.backup_smb_setup), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(str(R.string.backup_smb_info), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
            OutlinedTextField(host, { host = it.take(253) }, label = { Text(str(R.string.backup_smb_host)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), keyboardActions = exitActions, modifier = fieldMod.focusRequester(first))
            OutlinedTextField(port, { v -> port = v.filter(Char::isDigit).take(5) }, label = { Text(str(R.string.backup_smb_port)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), keyboardActions = exitActions, modifier = fieldMod)
            OutlinedTextField(share, { share = it.take(80) }, label = { Text(str(R.string.backup_smb_share)) }, singleLine = true,
                keyboardActions = exitActions, modifier = fieldMod)
            OutlinedTextField(folder, { folder = it.take(200) }, label = { Text(str(R.string.backup_smb_folder)) }, singleLine = true,
                keyboardActions = exitActions, modifier = fieldMod)
            OutlinedTextField(user, { user = it.take(128) }, label = { Text(str(R.string.username)) }, singleLine = true,
                keyboardActions = exitActions, modifier = fieldMod)
            OutlinedTextField(pass, { pass = it.take(256) },
                label = { Text(if (current != null && pass.isEmpty()) str(R.string.backup_smb_password_saved) else str(R.string.password)) },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), keyboardActions = exitActions, modifier = fieldMod)
            OutlinedTextField(domain, { domain = it.take(128) }, label = { Text(str(R.string.backup_smb_domain)) }, singleLine = true,
                keyboardActions = exitActions, modifier = fieldMod)
            error?.let { Text("⚠ $it", color = AppColors.warning, style = MaterialTheme.typography.bodyMedium) }
            if (ok) Text("✓ " + str(R.string.backup_smb_ok), color = AppColors.accent)
            if (busy) {
                Text(str(R.string.backup_smb_testing), color = AppColors.accent)
            } else {
                Button(onClick = {
                    val p = port.toIntOrNull()
                    if (port.isNotEmpty() && (p == null || p !in 1..65535)) { error = str(R.string.backup_smb_bad_port); return@Button }
                    val target = SmbTarget(host.trim(), (p ?: 0).toUShort(), share.trim(), folder.trim(), user.trim(), pass.ifEmpty { current?.password.orEmpty() }, domain.trim())
                    busy = true; error = null; ok = false
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { smbTest(target); manager.saveSmbTarget(target) }
                            ok = true
                            onSaved()
                        } catch (e: Throwable) {
                            error = message(e)
                        }
                        busy = false
                    }
                }) { Text(str(R.string.backup_smb_save_test)) }
                if (current != null) {
                    TextButton(onClick = { manager.saveSmbTarget(null); onRemoved() }) { Text(str(R.string.backup_smb_remove)) }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
