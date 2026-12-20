package de.iptvplayer.app.ui

import android.graphics.drawable.AnimatedImageDrawable
import android.text.format.Formatter
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import de.iptvplayer.app.R
import de.iptvplayer.app.media.Loaded
import de.iptvplayer.app.media.MAX_VIEW_BYTES
import de.iptvplayer.app.media.MediaImages
import de.iptvplayer.app.media.MediaNode
import de.iptvplayer.app.media.MediaViewModel
import de.iptvplayer.app.media.safeLabel
import de.iptvplayer.app.media.Active
import de.iptvplayer.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private const val MAX_ZOOM = 6f
private const val VIEW_DIM = 3072
private val SLIDE_SECONDS = listOf(3, 5, 8, 15)

private class PageState {
    var scale by mutableFloatStateOf(1f)
    var x by mutableFloatStateOf(0f)
    var y by mutableFloatStateOf(0f)
    var rotation by mutableIntStateOf(0)
    fun reset() { scale = 1f; x = 0f; y = 0f }
}

@Composable
fun ImageViewerScreen(vm: MediaViewModel, v: Active.Viewer) {
    val backend = remember(v) { vm.backend(v.sourceId) }
    val pager = rememberPagerState(initialPage = v.index.coerceIn(0, v.images.lastIndex)) { v.images.size }
    val pages = remember(v) { HashMap<Int, PageState>() }
    var bars by remember { mutableStateOf(true) }
    var info by remember { mutableStateOf(false) }
    var slides by remember { mutableStateOf(false) }
    var slideIdx by remember { mutableIntStateOf(1) }
    val focus = remember { FocusRequester() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val view = LocalView.current

    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    LaunchedEffect(bars) { if (bars) { delay(6000); if (!info) bars = false } }
    LaunchedEffect(slides, slideIdx, pager.currentPage) {
        if (!slides) return@LaunchedEffect
        delay(SLIDE_SECONDS[slideIdx] * 1000L)
        pager.animateScrollToPage((pager.currentPage + 1) % v.images.size)
    }
    BackHandler {
        if (info) info = false else vm.close()
    }

    fun page() = pages.getOrPut(pager.currentPage) { PageState() }
    fun go(delta: Int) { scope.launch { pager.animateScrollToPage((pager.currentPage + delta).mod(v.images.size)) } }
    fun zoom(f: Float) { val p = page(); p.scale = (p.scale * f).coerceIn(1f, MAX_ZOOM); if (p.scale == 1f) { p.x = 0f; p.y = 0f } }
    fun pan(dx: Float, dy: Float) { val p = page(); p.x += dx; p.y += dy }

    Box(
        Modifier.fillMaxSize().background(Color.Black).focusRequester(focus).focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val zoomed = page().scale > 1.01f
                when (ev.nativeKeyEvent.keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> { if (zoomed) pan(120f, 0f) else go(-1); true }
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> { if (zoomed) pan(-120f, 0f) else go(1); true }
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> { if (zoomed) pan(0f, 120f) else zoom(1.5f); true }
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { if (zoomed) pan(0f, -120f) else bars = true; true }
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> { bars = !bars; true }
                    android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { slides = !slides; true }
                    android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, android.view.KeyEvent.KEYCODE_PAGE_DOWN -> { go(1); true }
                    android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS, android.view.KeyEvent.KEYCODE_MEDIA_REWIND, android.view.KeyEvent.KEYCODE_PAGE_UP -> { go(-1); true }
                    android.view.KeyEvent.KEYCODE_PLUS, android.view.KeyEvent.KEYCODE_NUMPAD_ADD, android.view.KeyEvent.KEYCODE_ZOOM_IN -> { zoom(1.5f); true }
                    android.view.KeyEvent.KEYCODE_MINUS, android.view.KeyEvent.KEYCODE_NUMPAD_SUBTRACT, android.view.KeyEvent.KEYCODE_ZOOM_OUT -> { zoom(1f / 1.5f); true }
                    android.view.KeyEvent.KEYCODE_I -> { info = !info; true }
                    else -> false
                }
            },
    ) {
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, userScrollEnabled = (pages[pager.currentPage]?.scale ?: 1f) <= 1.01f) { i ->
            val node = v.images[i]
            val st = pages.getOrPut(i) { PageState() }
            LaunchedEffect(pager.currentPage) { if (pager.currentPage != i) st.reset() }
            val loaded by produceState<Result<Loaded?>?>(null, node.locator) {
                value = withContext(Dispatchers.IO) {
                    runCatching { backend?.let { b -> MediaImages.decode(b.readBytes(node, MAX_VIEW_BYTES), node.name, VIEW_DIM) } }
                }
            }
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(i) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            st.scale = (st.scale * zoom).coerceIn(1f, MAX_ZOOM)
                            if (st.scale > 1f) { st.x += pan.x; st.y += pan.y } else { st.x = 0f; st.y = 0f }
                        }
                    }
                    .pointerInput(i) {
                        detectTapGestures(
                            onDoubleTap = { if (st.scale > 1f) st.reset() else st.scale = 2.5f },
                            onTap = { bars = !bars },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                val layer = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = st.scale; scaleY = st.scale; translationX = st.x; translationY = st.y; rotationZ = st.rotation * 90f
                }
                when (val r = loaded) {
                    null -> CircularProgressIndicator(color = Color.White)
                    else -> when (val l = r.getOrNull()) {
                        is Loaded.Still -> Image(l.bitmap.asImageBitmap(), node.name, layer, contentScale = ContentScale.Fit)
                        is Loaded.Anim -> AndroidView(
                            factory = { c -> ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setImageDrawable(l.drawable); (l.drawable as? AnimatedImageDrawable)?.start() } },
                            modifier = layer,
                        )
                        null -> Text(str(R.string.media_image_unsupported, node.name), color = Color.White, modifier = Modifier.padding(32.dp))
                    }
                }
            }
        }
        if (bars) {
            Row(
                Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), Color.White) { vm.close() }
                Text(
                    "${pager.currentPage + 1} / ${v.images.size}  ·  ${safeLabel(v.images[pager.currentPage].name)}",
                    color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 1, modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                HeaderIcon(if (slides) MediaIcons.Pause else MediaIcons.Slideshow, str(R.string.media_slideshow), Color.White) { slides = !slides }
                if (slides) {
                    Text("${SLIDE_SECONDS[slideIdx]} s", color = Color.White, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.clickable { slideIdx = (slideIdx + 1) % SLIDE_SECONDS.size }.padding(horizontal = 8.dp))
                }
                HeaderIcon(MediaIcons.ZoomIn, str(R.string.media_zoom_in), Color.White) { zoom(1.5f) }
                HeaderIcon(MediaIcons.ZoomOut, str(R.string.media_zoom_out), Color.White) { zoom(1f / 1.5f) }
                HeaderIcon(MediaIcons.Rotate, str(R.string.media_rotate), Color.White) { val p = page(); p.rotation = (p.rotation + 1) % 4 }
                HeaderIcon(Icons.Filled.Info, str(R.string.media_info), Color.White) { info = !info }
            }
        }
        if (info) InfoPanel(v.images[pager.currentPage], Modifier.align(Alignment.BottomStart))
    }
}

@Composable
private fun InfoPanel(n: MediaNode, modifier: Modifier) {
    val ctx = LocalContext.current
    Column(modifier.padding(16.dp).background(Color.Black.copy(alpha = 0.7f)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(safeLabel(n.name), color = Color.White, style = MaterialTheme.typography.bodyMedium)
        if (n.size > 0) Text(Formatter.formatFileSize(ctx, n.size), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
        if (n.modified > 0) Text(DateFormat.getDateTimeInstance().format(Date(n.modified)), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
    }
}
