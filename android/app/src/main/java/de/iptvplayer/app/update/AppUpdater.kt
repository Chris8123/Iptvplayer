package de.iptvplayer.app.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import de.iptvplayer.core.UpdateInfo
import de.iptvplayer.core.UpdateProgress
import de.iptvplayer.core.checkForUpdate
import de.iptvplayer.core.downloadUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest

/**
 * App-Update über GitHub Releases. Abfrage, Download und SHA-256-Prüfung im Rust-Kern
 * (`update.rs`); hier: Signatur-/Paketprüfung über den PackageManager und der Android-Installer.
 */
class AppUpdater(private val context: Context) {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data class UpToDate(val version: String) : State
        data class Available(val info: UpdateInfo) : State
        data class Downloading(val info: UpdateInfo, val progress: Float) : State
        /** „Unbekannte Apps installieren“ fehlt noch; danach erneut „Installieren“. */
        data class NeedsPermission(val info: UpdateInfo, val manual: Boolean) : State
        /** Geprüft; die Oberfläche öffnet jetzt den Installer (aus der Activity, siehe [openInstaller]). */
        data class Verified(val info: UpdateInfo) : State
        data class Ready(val info: UpdateInfo) : State
        data class Failed(val message: String, val info: UpdateInfo?) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences("updater", Context.MODE_PRIVATE)
    private val dir = File(context.cacheDir, "updates")
    private val apk = File(dir, "update.apk")
    private var job: Job? = null
    @Volatile private var cancelled = false

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** Dialog sichtbar (beim Start nur, wenn ein neues Update gefunden wurde). */
    val dialog = MutableStateFlow(false)

    val currentVersion: String = packageInfo(context.packageName)?.versionName ?: "0"

    /** Beim App-Start: höchstens alle 6 h nachsehen (GitHub erlaubt 60 Abfragen/h ohne Login). */
    fun checkOnStart() {
        cleanupInstalled()
        val last = prefs.getLong("last_check", 0)
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS && last <= System.currentTimeMillis()) return
        check(fromStart = true)
    }

    fun check(fromStart: Boolean = false) {
        if (job?.isActive == true) return
        _state.value = State.Checking
        job = scope.launch {
            _state.value = try {
                val info = checkForUpdate(currentVersion)
                prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
                if (info == null) State.UpToDate(currentVersion) else State.Available(info)
            } catch (e: Exception) {
                State.Failed(e.message ?: "Update-Prüfung fehlgeschlagen", null)
            }
            val s = _state.value
            when {
                // Beim Start nur melden, wenn es etwas Neues gibt und nicht „Später“ für genau diese Version gewählt wurde.
                fromStart -> if (s is State.Available && prefs.getString("dismissed", null) != s.info.version) dialog.value = true
                s !is State.UpToDate -> dialog.value = true
            }
        }
    }

    fun later() {
        (_state.value as? State.Available)?.let { prefs.edit().putString("dismissed", it.info.version).apply() }
        dialog.value = false
    }

    fun cancel() {
        cancelled = true
        job?.cancel()
        dialog.value = false
    }

    /** Lädt (falls nötig), prüft und öffnet den Installer. */
    fun install(info: UpdateInfo) {
        if (job?.isActive == true) return
        cancelled = false
        dialog.value = true
        job = scope.launch {
            try {
                if (!verified(info)) {
                    dir.mkdirs()
                    _state.value = State.Downloading(info, 0f)
                    downloadUpdate(info, apk.path, object : UpdateProgress {
                        override fun onProgress(done: ULong, total: ULong): Boolean {
                            _state.value = State.Downloading(info, if (total > 0u) done.toFloat() / total.toFloat() else 0f)
                            return !cancelled
                        }
                    })
                    verifyPackage(info)?.let { error ->
                        apk.delete()
                        _state.value = State.Failed(error, null)
                        return@launch
                    }
                }
                _state.value = State.Verified(info)
            } catch (e: Exception) {
                apk.delete()
                _state.value = if (cancelled) State.Available(info) else State.Failed(e.message ?: "Download fehlgeschlagen", info)
            }
        }
    }

    /** Liegt die geprüfte APK schon bereit? Wird vor jeder Installation neu geprüft. */
    private fun verified(info: UpdateInfo): Boolean =
        apk.isFile && apk.length() == info.apkSize.toLong() && sha256(apk) == info.sha256 && verifyPackage(info) == null

    /**
     * Paketname, Version und Signatur-Zertifikat der heruntergeladenen APK gegen die
     * installierte App. `null` = in Ordnung, sonst Fehlermeldung.
     */
    private fun verifyPackage(info: UpdateInfo): String? {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SIGNATURES or (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: return "Update-Datei ist keine gültige App"
        if (archive.packageName != context.packageName) return "Update-Datei gehört zu einer anderen App – abgelehnt"
        val installed = packageInfo(context.packageName, flags) ?: return "Installierte App nicht lesbar"
        if (versionCode(archive) <= versionCode(installed)) return "Update-Datei ist nicht neuer als die installierte Version"
        if (archive.versionName != info.version) return "Versionsnummer der Datei passt nicht zum Release"
        val a = signers(archive)
        val i = signers(installed)
        if (a.isEmpty() || a != i) return "Signatur des Updates passt nicht zur installierten App – abgelehnt"
        return null
    }

    /**
     * Öffnet den Installer. Muss mit dem Activity-Kontext im Vordergrund aufgerufen werden:
     * Ein Start aus dem Hintergrund-Thread mit dem App-Kontext blockieren manche Systeme
     * (z. B. MIUI/HyperOS) nach dem langen Download stillschweigend. Prüft die Datei vorher erneut.
     */
    fun openInstaller(activity: Context, info: UpdateInfo) {
        if (_state.value != State.Verified(info)) return
        _state.value = State.Ready(info)
        scope.launch {
            val ok = try { verified(info) } catch (_: Exception) { false }
            if (!ok) {
                apk.delete()
                _state.value = State.Failed("Update-Datei wurde verändert – bitte erneut laden", info)
                return@launch
            }
            kotlinx.coroutines.withContext(Dispatchers.Main) { launchInstaller(activity, info) }
        }
    }

    private fun launchInstaller(activity: Context, info: UpdateInfo) {
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            val manual = try { activity.startActivity(intent); false } catch (_: ActivityNotFoundException) { true }
            _state.value = State.NeedsPermission(info, manual)
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        @Suppress("DEPRECATION")
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(intent)
            _state.value = State.Ready(info)
            dialog.value = false
        } catch (_: ActivityNotFoundException) {
            _state.value = State.Failed("Kein Installer auf diesem Gerät gefunden", info)
        }
    }

    /** Nach erfolgreichem Update liegt die alte APK noch im Cache: entfernen. */
    private fun cleanupInstalled() {
        if (!apk.exists()) return
        @Suppress("DEPRECATION")
        val v = context.packageManager.getPackageArchiveInfo(apk.path, 0)?.let(::versionCode)
        val installed = packageInfo(context.packageName)?.let(::versionCode) ?: return
        if (v == null || v <= installed) apk.delete()
    }

    private fun packageInfo(name: String, flags: Int = 0): PackageInfo? = try {
        context.packageManager.getPackageInfo(name, flags)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    companion object {
        private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

        @Suppress("DEPRECATION")
        private fun versionCode(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

        /** SHA-256 aller Signatur-Zertifikate (aktueller Schlüssel). */
        @Suppress("DEPRECATION")
        private fun signers(p: PackageInfo): Set<String> {
            val certs = if (Build.VERSION.SDK_INT >= 28 && p.signingInfo != null) {
                val s = p.signingInfo!!
                if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory?.takeLast(1)?.toTypedArray()
            } else {
                p.signatures
            }
            return certs.orEmpty().map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
        }

        private fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return hex(md.digest())
        }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}
