package de.iptvplayer.app.ha

import kotlinx.coroutines.async
import java.nio.ByteBuffer
import de.iptvplayer.core.haFetchIntro
import de.iptvplayer.core.HaIntro
import de.iptvplayer.core.HaFrame
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import de.iptvplayer.core.haFetchImage
import de.iptvplayer.core.HaNoticeSpec
import de.iptvplayer.core.HaGauge
import android.os.SystemClock
import android.graphics.BitmapFactory
import android.graphics.Bitmap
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

enum class NoticePlace(@StringRes private val labelRes: Int) {
    TOP_RIGHT(R.string.notice_top_right), TOP_LEFT(R.string.notice_top_left), BOTTOM_RIGHT(R.string.notice_bottom_right);

    val label: String get() = str(labelRes)
}

enum class NoticeSize(@StringRes private val labelRes: Int, val scale: Float) {
    SMALL(R.string.notice_small, 0.85f), NORMAL(R.string.notice_normal, 1f), LARGE(R.string.notice_large, 1.25f);

    val label: String get() = str(labelRes)
}

data class NoticeStyle(val place: NoticePlace = NoticePlace.TOP_RIGHT, val size: NoticeSize = NoticeSize.NORMAL)

data class HaSettings(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 1883,
    val username: String = "",
    val tls: HaTlsMode = HaTlsMode.OFF,
    val pin: String = "",
    val deviceName: String = "",
)

private const val INTRO_TRIES = 2
private const val INTRO_RETRY_MS = 1_000L

class HomeAssistant(context: Context, private val secure: SecureStore) : HaListener {
    private val prefs = context.getSharedPreferences("home_assistant", Context.MODE_PRIVATE)
    private var client: HaClient? = null

    private val _status = MutableStateFlow(str(R.string.off))

    val status: StateFlow<String> = _status.asStateFlow()

    private val _commands = MutableSharedFlow<HaCommand>(extraBufferCapacity = 16)

    val commands: SharedFlow<HaCommand> = _commands.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val images = HashMap<String, Job>()
    private var pending = emptyList<PendingNotice>()
    private var tick: Job? = null
    @Volatile private var visible = false
    @Volatile private var favourites = emptyList<String>()

    private val _notices = MutableStateFlow<List<HaNotice>>(emptyList())

    val notices: StateFlow<List<HaNotice>> = _notices.asStateFlow()

    private val _style = MutableStateFlow(
        NoticeStyle(
            runCatching { NoticePlace.valueOf(prefs.getString("notice_place", null).orEmpty()) }.getOrDefault(NoticePlace.TOP_RIGHT),
            runCatching { NoticeSize.valueOf(prefs.getString("notice_size", null).orEmpty()) }.getOrDefault(NoticeSize.NORMAL),
        ),
    )

    val style: StateFlow<NoticeStyle> = _style.asStateFlow()

    fun setStyle(s: NoticeStyle) {
        _style.value = s
        prefs.edit().putString("notice_place", s.place.name).putString("notice_size", s.size.name).apply()
    }

    fun setVisible(v: Boolean) {
        visible = v
        client?.setVisible(v)
        if (!v) return
        val now = SystemClock.elapsedRealtime()
        val due = pending.due(now)
        pending = emptyList()
        due.forEach { receive(it.spec, it.at) }
    }

    fun setFavourites(names: List<String>) {
        favourites = names
        client?.setFavourites(names)
    }

    private fun receive(spec: HaNoticeSpec, at: Long) {
        if (!visible) {
            if (spec.important) pending = (pending.filter { it.spec.key != spec.key } + PendingNotice(spec, at)).takeLast(MAX_PENDING)
            return
        }
        images.remove(spec.key)?.cancel()
        images.values.removeAll { !it.isActive }
        if (spec.imageUrl == null && spec.intro == null) return show(spec, at, null)
        images[spec.key] = scope.launch {
            val broker = settings().host
            val live = async { spec.imageUrl?.let { loadImage(it, broker) } }
            val intro = spec.intro?.let { loadIntro(it, broker) }.orEmpty()
            intro.forEachIndexed { i, frame ->
                if (i == 0) show(spec, at, frame, replay = true) else swapImage(spec.key, frame, replay = true)
                delay(spec.intro?.frameMs?.toLong() ?: 0L)
            }
            if (intro.isEmpty()) show(spec, at, live.await()) else live.await()?.let { swapImage(spec.key, it) }
            val url = spec.imageUrl ?: return@launch
            val refresh = spec.refreshSecs?.toLong() ?: return@launch
            while (_notices.value.any { it.key == spec.key }) {
                loadImage(url, broker)?.let { swapImage(spec.key, it) }
                delay(refresh * 1000)
            }
        }
    }

    private fun swapImage(key: String, image: Bitmap, replay: Boolean = false) =
        _notices.update { list -> list.map { if (it.key == key) it.copy(image = image, replay = replay) else it } }

    private suspend fun loadIntro(intro: HaIntro, broker: String): List<Bitmap>? = withContext(Dispatchers.IO) {
        repeat(INTRO_TRIES) { attempt ->
            if (attempt > 0) delay(INTRO_RETRY_MS)
            runCatching { haFetchIntro(intro.url, broker, intro.frames).map { it.toBitmap() } }.onSuccess { return@withContext it }
        }
        null
    }

    private suspend fun loadImage(url: String, broker: String) =
        withContext(Dispatchers.IO) { runCatching { decodeNoticeImage(haFetchImage(url, broker)) }.getOrNull() }

    private fun show(spec: HaNoticeSpec, at: Long, image: Bitmap?, replay: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        _notices.update { it.with(noticeOf(spec, at, now).copy(image = image, replay = replay), now) }
        schedule()
    }

    private fun schedule() {
        tick?.cancel()
        tick = scope.launch {
            while (true) {
                val next = _notices.value.nextChange(SystemClock.elapsedRealtime()) ?: break
                delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                _notices.update { it.settled(SystemClock.elapsedRealtime()) }
            }
        }
    }

    private fun dismiss(key: String?) {
        pending = pending.filterNot { if (key == null) it.spec.countdownSecs != null else it.spec.key == key }
        images.filterKeys { it == key }.values.forEach { it.cancel() }
        _notices.update { list -> list.filterNot { if (key == null) it.countdown != null else it.key == key }.settled(SystemClock.elapsedRealtime()) }
    }

    fun tapped(n: HaNotice) {
        n.spec.action?.let { client?.publishNoticeAction(it.id, n.spec.title.orEmpty()) }
        dismiss(n.key)
    }

    fun answer(): Boolean {
        val n = _notices.value.firstOrNull { it.spec.action != null } ?: return false
        tapped(n)
        return true
    }

    fun showSample() {
        val gauge = HaGauge(21.5, 5.0, 30.0, "°C", 20.3)
        val now = SystemClock.elapsedRealtime()
        receive(sample("sample-timer", str(R.string.notice_sample_timer), HaNoticeIcon.KITCHEN, 90u, null), now)
        receive(sample("sample-heating", str(R.string.notice_sample_heating), HaNoticeIcon.HEATING, null, gauge), now)
    }

    private fun sample(key: String, title: String, icon: HaNoticeIcon, countdown: UInt?, gauge: HaGauge?) =
        HaNoticeSpec(key, title, null, "", null, null, null, icon, countdown, gauge, null, false, false, 8u)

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
            client = HaClient(cfg, this).also {
                it.setVisible(visible)
                it.setFavourites(favourites)
                it.start()
            }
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
        when (command) {
            is HaCommand.Notify -> scope.launch { receive(command.notice, SystemClock.elapsedRealtime()) }
            is HaCommand.Dismiss -> scope.launch { dismiss(command.key) }
            else -> _commands.tryEmit(command)
        }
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

private fun decodeNoticeImage(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 1280 || bounds.outHeight / (sample * 2) >= 1280) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

private fun HaFrame.toBitmap(): Bitmap =
    Bitmap.createBitmap(width.toInt(), height.toInt(), Bitmap.Config.ARGB_8888).also { it.copyPixelsFromBuffer(ByteBuffer.wrap(rgba)) }
