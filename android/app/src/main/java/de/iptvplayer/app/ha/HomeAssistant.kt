package de.iptvplayer.app.ha

import de.iptvplayer.app.R
import de.iptvplayer.app.str
import android.content.Context
import de.iptvplayer.app.data.SecureStore
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.HaClient
import de.iptvplayer.core.HaCommand
import de.iptvplayer.core.HaConfig
import de.iptvplayer.core.HaListener
import de.iptvplayer.core.HaNoticeIcon
import de.iptvplayer.core.HaState
import de.iptvplayer.core.HaTls
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import androidx.annotation.StringRes
import java.security.SecureRandom

enum class HaTlsMode(@StringRes private val labelRes: Int) {
    OFF(R.string.tls_off_port_1883), SYSTEM(R.string.tls_valid_certificate), PINNED(R.string.tls_fingerprint);

    val label: String get() = str(labelRes)
}

data class HaNotice(
    val title: String?,
    val label: String?,
    val message: String,
    val image: android.graphics.Bitmap?,
    val icon: HaNoticeIcon,
    val countdown: HaCountdown?,
    val seconds: Int,
    val id: Long,
)

data class HaCountdown(val total: Int, val endsAt: Long) {
    fun remaining(now: Long): Int = ((endsAt - now + 999) / 1000).coerceIn(0L, total.toLong()).toInt()
}

data class HaSettings(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 1883,
    val username: String = "",
    val tls: HaTlsMode = HaTlsMode.OFF,
    val pin: String = "",
    val deviceName: String = "",
)

class HomeAssistant(context: Context, private val secure: SecureStore) : HaListener {
    private val prefs = context.getSharedPreferences("home_assistant", Context.MODE_PRIVATE)
    private var client: HaClient? = null

    private val _status = MutableStateFlow(str(R.string.off))

    val status: StateFlow<String> = _status.asStateFlow()

    private val _commands = MutableSharedFlow<HaCommand>(extraBufferCapacity = 16)

    val commands: SharedFlow<HaCommand> = _commands.asSharedFlow()

    private val _notice = MutableStateFlow<HaNotice?>(null)

    val notice: StateFlow<HaNotice?> = _notice.asStateFlow()

    fun showNotice(n: HaNotice) { _notice.value = n }

    fun dismissNotice(id: Long) { if (_notice.value?.id == id) _notice.value = null }

    fun dismissCountdown() { if (_notice.value?.countdown != null) _notice.value = null }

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

    @Synchronized
    fun restart() {
        client?.let { it.stop(); it.close() }
        client = null
        val s = settings()
        if (!s.enabled) {
            _status.value = str(R.string.off)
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
            _status.value = str(R.string.connecting)
            client = HaClient(cfg, this).also { it.start() }
        } catch (e: CoreException) {
            _status.value = e.message ?: str(R.string.invalid_settings)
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
        _status.value = if (connected) message else str(R.string.disconnected_message, message)
    }

    private fun deviceId(): String {
        prefs.getString("device_id", null)?.let { return it }
        val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
        val id = b.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("device_id", id).apply()
        return id
    }
}
