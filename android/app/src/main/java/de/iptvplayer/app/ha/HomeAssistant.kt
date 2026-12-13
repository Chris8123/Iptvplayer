package de.iptvplayer.app.ha

import android.content.Context
import de.iptvplayer.app.data.SecureStore
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.HaClient
import de.iptvplayer.core.HaCommand
import de.iptvplayer.core.HaConfig
import de.iptvplayer.core.HaListener
import de.iptvplayer.core.HaState
import de.iptvplayer.core.HaTls
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom

/** TLS-Modus in den Einstellungen. */
enum class HaTlsMode(val label: String) { OFF("Aus (Port 1883)"), SYSTEM("TLS, gültiges Zertifikat"), PINNED("TLS, Fingerabdruck") }

/** Hinweis aus Home Assistant, der im Bild eingeblendet wird. */
data class HaNotice(val title: String?, val message: String, val image: android.graphics.Bitmap?, val seconds: Int, val id: Long)

data class HaSettings(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 1883,
    val username: String = "",
    val tls: HaTlsMode = HaTlsMode.OFF,
    val pin: String = "",
    val deviceName: String = "",
)

/**
 * Verbindung zu Home Assistant über den MQTT-Broker (Logik im Rust-Kern).
 * Standardmäßig aus. Das Broker-Passwort liegt verschlüsselt im [SecureStore].
 */
class HomeAssistant(context: Context, private val secure: SecureStore) : HaListener {
    private val prefs = context.getSharedPreferences("home_assistant", Context.MODE_PRIVATE)
    private var client: HaClient? = null

    private val _status = MutableStateFlow("Aus")
    /** Verbindungszustand als Text für die Einstellungen. */
    val status: StateFlow<String> = _status.asStateFlow()

    private val _commands = MutableSharedFlow<HaCommand>(extraBufferCapacity = 16)
    /** Befehle aus Home Assistant (nur ausgeführt, solange die App im Vordergrund ist). */
    val commands: SharedFlow<HaCommand> = _commands.asSharedFlow()

    private val _notice = MutableStateFlow<HaNotice?>(null)
    /** Aktuell eingeblendeter Hinweis (ein neuer ersetzt den alten). */
    val notice: StateFlow<HaNotice?> = _notice.asStateFlow()

    fun showNotice(n: HaNotice) { _notice.value = n }

    fun dismissNotice(id: Long) { if (_notice.value?.id == id) _notice.value = null }

    fun settings() = HaSettings(
        enabled = prefs.getBoolean("enabled", false),
        host = prefs.getString("host", "").orEmpty(),
        port = prefs.getInt("port", 1883),
        username = prefs.getString("user", "").orEmpty(),
        tls = runCatching { HaTlsMode.valueOf(prefs.getString("tls", "OFF").orEmpty()) }.getOrDefault(HaTlsMode.OFF),
        pin = prefs.getString("pin", "").orEmpty(),
        deviceName = prefs.getString("name", "").orEmpty(),
    )

    fun hasPassword(): Boolean = secure.loadHaPassword() != null

    /** Speichert und verbindet neu. `password` = null lässt das gespeicherte unverändert. Nicht im Main-Thread aufrufen. */
    fun save(s: HaSettings, password: String?) {
        prefs.edit()
            .putBoolean("enabled", s.enabled)
            .putString("host", s.host.trim())
            .putInt("port", s.port)
            .putString("user", s.username.trim())
            .putString("tls", s.tls.name)
            .putString("pin", s.pin.trim())
            .putString("name", s.deviceName.trim())
            .apply()
        if (password != null) secure.saveHaPassword(password)
        restart()
    }

    /** (Neu) verbinden mit den gespeicherten Einstellungen. Nicht im Main-Thread aufrufen (Keystore). */
    @Synchronized
    fun restart() {
        client?.let { it.stop(); it.close() }
        client = null
        val s = settings()
        if (!s.enabled) {
            _status.value = "Aus"
            return
        }
        val cfg = HaConfig(
            host = s.host,
            port = s.port.coerceIn(0, 65535).toUShort(),
            username = s.username.ifBlank { null },
            password = secure.loadHaPassword(),
            tls = when (s.tls) {
                HaTlsMode.OFF -> HaTls.Off
                HaTlsMode.SYSTEM -> HaTls.System
                HaTlsMode.PINNED -> HaTls.Pinned(s.pin)
            },
            deviceName = s.deviceName,
            deviceId = deviceId(),
        )
        try {
            _status.value = "Verbinde …"
            client = HaClient(cfg, this).also { it.start() }
        } catch (e: CoreException) {
            _status.value = e.message ?: "Ungültige Einstellungen"
        }
    }

    fun publish(state: HaState) {
        client?.publishState(state)
    }

    fun publishReminder(title: String, channel: String, startUnix: Long) {
        client?.publishReminder(title, channel, startUnix)
    }

    override fun onCommand(command: HaCommand) {
        _commands.tryEmit(command)
    }

    override fun onConnection(connected: Boolean, message: String) {
        _status.value = if (connected) message else "Getrennt: $message"
    }

    /** Feste, zufällige Geräte-ID (12 Hex-Zeichen), damit HA das Gerät wiedererkennt. */
    private fun deviceId(): String {
        prefs.getString("device_id", null)?.let { return it }
        val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
        val id = b.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("device_id", id).apply()
        return id
    }
}
