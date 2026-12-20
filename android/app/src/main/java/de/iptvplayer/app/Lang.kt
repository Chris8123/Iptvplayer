package de.iptvplayer.app

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import de.iptvplayer.core.setLanguage
import java.util.Locale

enum class LangChoice(val id: String) {
    SYSTEM("system"), GERMAN("de"), ENGLISH("en");

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

object Lang {
    private lateinit var app: Context
    private var revision by mutableIntStateOf(0)

    @Volatile private var localized: Context? = null

    @Volatile var choice: LangChoice = LangChoice.SYSTEM
        private set

    fun init(context: Context) {
        app = context
        choice = LangChoice.fromId(context.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("lang", null))
        apply()
    }

    fun set(next: LangChoice) {
        app.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("lang", next.id).apply()
        choice = next
        apply()
        applyCore()
        revision++
    }

    fun locale(): Locale = when (choice) {
        LangChoice.GERMAN -> Locale.GERMAN
        LangChoice.ENGLISH -> Locale.ENGLISH
        LangChoice.SYSTEM -> if (Locale.getDefault().language == "de") Locale.GERMAN else Locale.ENGLISH
    }

    private fun apply() {
        val locale = locale()
        val config = Configuration(app.resources.configuration).apply { setLocale(locale) }
        localized = app.createConfigurationContext(config)
    }

    fun applyCore() {
        setLanguage(locale().language)
    }

    fun text(@StringRes id: Int, args: Array<out Any?>): String {
        revision
        return (localized ?: app).getString(id, *args)
    }
}

fun str(@StringRes id: Int, vararg args: Any?): String = Lang.text(id, args)
