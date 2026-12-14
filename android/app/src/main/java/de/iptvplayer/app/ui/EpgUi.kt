package de.iptvplayer.app.ui

import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import de.iptvplayer.app.IptvApp
import de.iptvplayer.core.Channel
import de.iptvplayer.core.Reminder
import de.iptvplayer.core.displayName
import kotlinx.coroutines.launch
import de.iptvplayer.core.Programme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val timeFmt = SimpleDateFormat("HH:mm", Locale.GERMANY)
private val dayFmt = SimpleDateFormat("EEE dd.MM.", Locale.GERMANY)

fun hhmm(unix: Long): String = timeFmt.format(Date(unix * 1000))

fun nowUnix(): Long = System.currentTimeMillis() / 1000

/** Aktuelle Uhrzeit, aktualisiert alle 30 s (für Fortschrittsbalken). */
@Composable
fun rememberNow(): Long {
    val now by produceState(nowUnix()) {
        while (true) {
            delay(30_000)
            value = nowUnix()
        }
    }
    return now
}

/** Dünner Fortschrittsbalken der laufenden Sendung. */
@Composable
fun ProgrammeProgress(p: Programme, now: Long, modifier: Modifier = Modifier, color: Color = AppColors.accent) {
    val total = (p.stop - p.start).coerceAtLeast(1)
    val frac = ((now - p.start).toFloat() / total).coerceIn(0f, 1f)
    Box(modifier.height(3.dp).background(Color(0x33FFFFFF), RoundedCornerShape(2.dp))) {
        Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(color, RoundedCornerShape(2.dp)))
    }
}

/** Kurzzeile „20:15 Tatort“ unter dem Sendernamen. */
@Composable
fun NowLine(current: Programme?, next: Programme?, now: Long, modifier: Modifier = Modifier) {
    val p = current ?: next ?: return
    Column(modifier) {
        Text(
            (if (current == null) "ab ${hhmm(p.start)} " else "") + p.title,
            style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (current != null) ProgrammeProgress(current, now, Modifier.width(120.dp).padding(top = 3.dp))
    }
}

private const val SLOT_SECS = 1800L
private const val LOAD_BEFORE = 3 * 3600L
private const val LOAD_AFTER = 12 * 3600L

/**
 * TV-Guide-Raster im TiviMate-Stil: Sender untereinander, Sendungen als Blöcke
 * auf einer Zeitachse. Fernbedienung: ▲▼ Sender, ◀▶ Sendung/Zeit, OK abspielen,
 * Zurück schließt. Handy: Tippen spielt ab, Pfeile oben verschieben die Zeit.
 */
@Composable
fun GuideScreen(
    title: String,
    channels: List<Channel>,
    firstNumber: Int?,
    startIndex: Int,
    load: (tvgId: String, from: Long, to: Long) -> List<Programme>,
    onPlay: (Int) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** Archivtage je Sender (Catch-up); leer = kein Catch-up. */
    loadArchive: (List<String>) -> List<Int> = { emptyList() },
    onCatchup: (Channel, Programme) -> Unit = { _, _ -> },
) {
    val now = rememberNow()
    var archive by remember(channels) { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(channels) {
        val urls = channels.map { it.url }
        val days = withContext(Dispatchers.IO) { loadArchive(urls) }
        archive = urls.zip(days).filter { it.second > 0 }.toMap()
    }
    /** Vergangene Sendung im Archiv des Senders? */
    fun replayable(c: Channel?, p: Programme?): Boolean {
        if (c == null || p == null) return false
        val days = archive[c.url] ?: return false
        return p.start < now && p.start >= now - days * 86_400L
    }
    // Erinnerungen (Hinweis in der App + Ereignis an Home Assistant): Schlüssel Sender-URL + Beginn.
    val store = (LocalContext.current.applicationContext as IptvApp).playlistStore
    val scope = rememberCoroutineScope()
    var reminders by remember { mutableStateOf<Set<Pair<String, Long>>>(emptySet()) }
    suspend fun reloadReminders() {
        reminders = withContext(Dispatchers.IO) { runCatching { store.reminders() }.getOrDefault(emptyList()) }.map { it.url to it.start }.toSet()
    }
    LaunchedEffect(Unit) { reloadReminders() }
    fun toggleReminder(c: Channel, p: Programme) {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    if ((c.url to p.start) in reminders) store.removeReminder(c.url, p.start)
                    else store.addReminder(Reminder(c.url, displayName(c.name).name, p.title, p.start, p.stop))
                }
            }
            reloadReminders()
        }
    }
    var windowStart by remember { mutableLongStateOf(nowUnix() / SLOT_SECS * SLOT_SECS - SLOT_SECS) }
    var selRow by remember { mutableIntStateOf(startIndex.coerceIn(0, (channels.size - 1).coerceAtLeast(0))) }
    var selTime by remember { mutableLongStateOf(nowUnix()) }
    // Geladene Sendungen je Sender; Ladefenster um windowStart (in 6-h-Schritten).
    val loadBase = windowStart / (6 * 3600) * (6 * 3600)
    val cache = remember(loadBase) { mutableStateMapOf<String, List<Programme>>() }
    val listState = rememberLazyListState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        listState.scrollToItem((selRow - 3).coerceAtLeast(0))
        withFrameNanos { }
        runCatching { focus.requestFocus() }
    }
    LaunchedEffect(selRow) {
        val visible = listState.layoutInfo.visibleItemsInfo
        if (visible.isNotEmpty() && (selRow < visible.first().index + 1 || selRow > visible.last().index - 1)) {
            listState.animateScrollToItem((selRow - 3).coerceAtLeast(0))
        }
    }

    fun programmesOf(i: Int): List<Programme> = channels.getOrNull(i)?.tvgId?.let { cache[it.lowercase()] } ?: emptyList()

    /** OK/Tippen: vergangene Sendung mit Archiv → nachschauen, künftige → Erinnerung an/aus, sonst Sender live. */
    fun activate(row: Int, p: Programme?) {
        val c = channels.getOrNull(row)
        when {
            c != null && p != null && p.start > now -> toggleReminder(c, p)
            p != null && p.stop <= now && replayable(c, p) -> onCatchup(c!!, p)
            else -> onPlay(row)
        }
    }

    val isTv = (LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    // Ganzer Bildschirm (Chris' Wunsch 0.9.6): kein Overscan-Rand mehr, Fire TV/Android TV
    // gleichen den Bildbereich selbst ab.
    BoxWithConstraints(modifier.fillMaxSize().themeBackdrop()) {
        val nameCol: Dp = if (maxWidth < 600.dp) 120.dp else 220.dp
        val minSlotW: Dp = if (maxWidth < 600.dp) 110.dp else 160.dp
        val visibleSlots = ((maxWidth - nameCol) / minSlotW).toInt().coerceAtLeast(2)
        // Halbstunden-Spalten auf die volle Breite strecken: kein leerer Streifen rechts.
        val slotW: Dp = ((maxWidth - nameCol) / visibleSlots).coerceAtLeast(minSlotW / 2)
        val span = visibleSlots * SLOT_SECS

        fun ensureVisible(t: Long) {
            if (t < windowStart) windowStart = t / SLOT_SECS * SLOT_SECS
            else if (t >= windowStart + span) windowStart = (t / SLOT_SECS - visibleSlots + 1) * SLOT_SECS
        }

        fun move(dx: Int) {
            val progs = programmesOf(selRow)
            val cur = progs.firstOrNull { selTime >= it.start && selTime < it.stop }
            selTime = when {
                dx > 0 && cur != null -> cur.stop
                dx < 0 && cur != null -> progs.lastOrNull { it.stop <= cur.start }?.start ?: (cur.start - SLOT_SECS)
                dx > 0 -> progs.firstOrNull { it.start > selTime }?.start ?: (selTime + SLOT_SECS)
                else -> progs.lastOrNull { it.stop <= selTime }?.start ?: (selTime - SLOT_SECS)
            }
            ensureVisible(selTime)
        }

        Column(
            Modifier.fillMaxSize()
                .onKeyEvent { ev ->
                    // Zurück schließt den Guide direkt. Sonst verschiebt Compose beim ersten Druck
                    // nur den Fokus aus dem Guide (Player darunter) und erst der zweite schließt.
                    if (ev.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_BACK) {
                        if (ev.type == KeyEventType.KeyUp && !ev.nativeKeyEvent.isCanceled) onClose()
                        return@onKeyEvent true
                    }
                    if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (ev.nativeKeyEvent.keyCode) {
                        // Am Ende weiter = an den Anfang (und umgekehrt), nur bei neuem Tastendruck.
                        KeyEvent.KEYCODE_DPAD_UP -> selRow = if (selRow == 0 && ev.nativeKeyEvent.repeatCount == 0) channels.size - 1 else (selRow - 1).coerceAtLeast(0)
                        KeyEvent.KEYCODE_DPAD_DOWN -> selRow = if (selRow == channels.size - 1 && ev.nativeKeyEvent.repeatCount == 0) 0 else (selRow + 1).coerceAtMost(channels.size - 1)
                        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> selRow = (selRow - 8).coerceAtLeast(0)
                        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> selRow = (selRow + 8).coerceAtMost(channels.size - 1)
                        KeyEvent.KEYCODE_DPAD_LEFT -> move(-1)
                        KeyEvent.KEYCODE_DPAD_RIGHT -> move(+1)
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                            activate(selRow, programmesOf(selRow).firstOrNull { selTime >= it.start && selTime < it.stop })
                        KeyEvent.KEYCODE_GUIDE -> onClose()
                        else -> return@onKeyEvent false
                    }
                    true
                }
                .focusRequester(focus)
                .focusable(),
        ) {
            // Kopfzeile mit Datum und Zeitachse.
            Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.width(nameCol), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Schließen", tint = AppColors.text,
                        modifier = Modifier.size(40.dp).clickable(onClick = onClose).padding(8.dp))
                    Column {
                        Text(title, style = MaterialTheme.typography.labelLarge, color = AppColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(dayFmt.format(Date(windowStart * 1000)), style = MaterialTheme.typography.labelSmall, color = GuideColors.time)
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
                    for (i in 0 until visibleSlots) {
                        Text(hhmm(windowStart + i * SLOT_SECS), style = MaterialTheme.typography.labelLarge, color = AppColors.text,
                            modifier = Modifier.offset(x = slotW * i).align(Alignment.CenterStart).padding(start = 6.dp))
                    }
                    // Jetzt-Markierung nur in der Zeitleiste (keine Linie quer durch die Titel).
                    if (now in windowStart until windowStart + span) {
                        Box(Modifier.offset(x = slotW * ((now - windowStart).toFloat() / SLOT_SECS) - 1.dp).align(Alignment.BottomStart)
                            .width(3.dp).height(14.dp).background(GuideColors.now))
                    }
                    Row(Modifier.align(Alignment.CenterEnd)) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Früher", tint = AppColors.text,
                            modifier = Modifier.size(40.dp).clickable { windowStart -= SLOT_SECS * 2 }.padding(8.dp))
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Später", tint = AppColors.text,
                            modifier = Modifier.size(40.dp).clickable { windowStart += SLOT_SECS * 2 }.padding(8.dp))
                    }
                }
            }
            // Nur ganze Zeilen anzeigen; der Rest der Höhe geht an die Details (keine Lücke).
            val rowH = guideRowHeight(isTv)
            val detailsMin = if (isTv) 150.dp else 116.dp
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val fullRows = ((maxHeight - detailsMin) / rowH).toInt().coerceAtLeast(1)
            Column(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.height(rowH * fullRows), state = listState) {
                itemsIndexed(channels) { i, c ->
                    val id = c.tvgId?.lowercase()
                    LaunchedEffect(id, loadBase) {
                        if (id != null && cache[id] == null) {
                            cache[id] = withContext(Dispatchers.IO) { load(id, loadBase - LOAD_BEFORE, loadBase + LOAD_AFTER) }
                        }
                    }
                    GuideRow(
                        number = firstNumber?.let { it + i }, channel = c, programmes = id?.let { cache[it] } ?: emptyList(),
                        windowStart = windowStart, span = span, slotW = slotW, nameCol = nameCol, now = now, isTv = isTv,
                        selectedTime = if (i == selRow) selTime else null,
                        archived = archive.containsKey(c.url),
                        reminded = { p -> (c.url to p.start) in reminders },
                        onClick = { selRow = i; onPlay(i) },
                        onProgramme = { p -> selRow = i; selTime = p.start; activate(i, p) },
                    )
                }
            }
            // Details der gewählten Sendung.
            val sel = programmesOf(selRow).firstOrNull { selTime >= it.start && selTime < it.stop }
            // Restliche Höhe (≥ detailsMin): Die Liste darüber springt nicht, der Text bleibt in der Fläche.
            Column(
                Modifier.fillMaxWidth().weight(1f).clipToBounds()
                    .background(AppColors.surface).border(1.dp, GuideColors.rowSelected)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    channels.getOrNull(selRow)?.name.orEmpty() + (sel?.let { " · ${hhmm(it.start)}–${hhmm(it.stop)}" } ?: ""),
                    style = MaterialTheme.typography.labelLarge, color = AppColors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(sel?.title ?: "Keine Programminformationen", style = MaterialTheme.typography.titleMedium, color = AppColors.text,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (sel != null && sel.stop <= now && replayable(channels.getOrNull(selRow), sel)) {
                    Text("↺ OK = Sendung nachschauen (Archiv des Anbieters)", style = MaterialTheme.typography.labelSmall, color = AppColors.accent)
                }
                if (sel != null && sel.start > now) {
                    val on = channels.getOrNull(selRow)?.let { (it.url to sel.start) in reminders } == true
                    Text(if (on) "🔔 Erinnerung gesetzt – OK = entfernen" else "OK = erinnern (Hinweis kurz vor Beginn, auch an Home Assistant)",
                        style = MaterialTheme.typography.labelSmall, color = AppColors.accent)
                }
                sel?.description?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = GuideColors.description, maxLines = if (isTv) 3 else 2, overflow = TextOverflow.Ellipsis)
                }
            }
            }
            }
        }
    }
}

@Composable
private fun GuideRow(
    number: Int?,
    channel: Channel,
    programmes: List<Programme>,
    windowStart: Long,
    span: Long,
    slotW: Dp,
    nameCol: Dp,
    now: Long,
    isTv: Boolean,
    selectedTime: Long?,
    archived: Boolean,
    reminded: (Programme) -> Boolean,
    onClick: () -> Unit,
    onProgramme: (Programme) -> Unit,
) {
    val rowSel = selectedTime != null
    Row(Modifier.fillMaxWidth().height(guideRowHeight(isTv)).padding(vertical = 1.dp)) {
        Row(
            Modifier.width(nameCol).fillMaxHeight()
                .background(if (rowSel) GuideColors.rowSelected else AppColors.surface)
                .clickable(onClick = onClick).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            number?.let { Text("$it", style = MaterialTheme.typography.labelMedium, color = GuideColors.time, modifier = Modifier.width(34.dp), maxLines = 1) }
            ChannelLogo(channel.logo, channel.name, 28.dp)
            Spacer(Modifier.width(6.dp))
            Text(channel.name, style = if (isTv) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.labelMedium,
                color = AppColors.text, fontWeight = if (rowSel) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            val end = windowStart + span
            if (programmes.isEmpty()) {
                Text("Keine Programminformationen", style = MaterialTheme.typography.labelMedium, color = GuideColors.time,
                    modifier = Modifier.align(Alignment.CenterStart).padding(start = 8.dp))
            }
            for (p in programmes) {
                if (p.stop <= windowStart || p.start >= end) continue
                val s = maxOf(p.start, windowStart)
                val e = minOf(p.stop, end)
                val x = slotW * ((s - windowStart).toFloat() / SLOT_SECS)
                val w = slotW * ((e - s).toFloat() / SLOT_SECS)
                val selected = selectedTime != null && selectedTime >= p.start && selectedTime < p.stop
                val live = now >= p.start && now < p.stop
                val shape = RoundedCornerShape(4.dp)
                Box(
                    Modifier.offset(x = x).width(w).fillMaxHeight().padding(1.dp)
                        .clip(shape)
                        .background(if (selected) GuideColors.selected else if (live) GuideColors.live else GuideColors.block)
                        .then(if (selected) Modifier.border(2.dp, AppColors.accent, shape) else Modifier)
                        .clickable { onProgramme(p) },
                ) {
                    // Laufende Sendung: bereits gesehener Teil leicht heller (statt einer Linie durch den Text).
                    if (live && !selected) {
                        val done = ((now - s).toFloat() / (e - s).coerceAtLeast(1)).coerceIn(0f, 1f)
                        Box(Modifier.fillMaxHeight().fillMaxWidth(done).background(GuideColors.progress))
                    }
                    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                        Text((if (reminded(p)) "🔔 " else "") + p.title,
                            style = if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium,
                            color = if (selected) Color.Black else Color.White,
                            fontWeight = if (live || selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // ↺ = im Archiv, kann nachgeschaut werden.
                        val replay = archived && p.stop <= now
                        Text((if (replay) "↺ " else "") + "${hhmm(p.start)}–${hhmm(p.stop)}",
                            style = if (isTv) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelSmall,
                            color = if (selected) AppColors.onAccent else if (replay) AppColors.accent else GuideColors.time, maxLines = 1)
                    }
                }
            }
        }
    }
}

private fun guideRowHeight(isTv: Boolean): Dp = if (isTv) 60.dp else 52.dp

/** Farben des TV-Guides: hoher Kontrast auch auf Fernsehern mit kräftigem Bildmodus. */
private object GuideColors {
    val block = Color(0xFF232326)
    val live = Color(0xFF1E2F47)
    val progress: Color get() = AppColors.accent.copy(alpha = 0.25f)
    val selected: Color get() = AppColors.accent
    val rowSelected = Color(0xFF2A3A52)
    val time = Color(0xFFD1D1D6)
    val description = Color(0xFFD1D1D6)
    val now = Color(0xFFFF453A)
}
