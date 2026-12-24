package de.iptvplayer.app

import android.content.Context
import android.os.Build
import java.io.File
import java.util.Date

private const val MAX_CHARS = 48_000
private const val SEPARATOR = "\n\u2014\u2014\u2014\n"
private val ADDRESS = Regex("""[A-Za-z][A-Za-z0-9+.-]*://\S+""")
private val SECRET = Regex("""(?i)\b(username|password|user|pass|pwd|token|key)=[^\s&]+""")

object CrashLog {
    private fun file(context: Context) = File(context.noBackupFilesDir, "crash.txt")

    fun install(context: Context) {
        val app = context.applicationContext
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val head = "${Date()} · ${app.packageManager.getPackageInfo(app.packageName, 0).versionName} · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
                val f = file(app)
                f.writeText(prepend("$head\n${thread.name}\n${error.stackTraceToString()}", if (f.exists()) f.readText() else ""))
            }
            next?.uncaughtException(thread, error)
        }
    }

    fun entries(context: Context): List<String> =
        runCatching { file(context).readText().split(SEPARATOR).filter { it.isNotBlank() } }.getOrDefault(emptyList())

    fun clear(context: Context) {
        file(context).delete()
    }

    internal fun prepend(entry: String, old: String): String = (redact(entry).trim() + SEPARATOR + old).take(MAX_CHARS)

    internal fun redact(text: String): String = text.replace(ADDRESS, "<\u2026>").replace(SECRET) { "${it.groupValues[1]}=<\u2026>" }
}
