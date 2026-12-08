package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.playback.PlaybackState
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.DownloadProgress
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.engine.ktv.PlainLyricPagingState
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.formatDuration
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.ktv.KtvScene
import com.music2ktv.ui.ktv.rememberArtwork
import com.music2ktv.ui.theme.Palette
import kotlinx.coroutines.flow.MutableStateFlow
import android.view.KeyEvent as AndroidKeyEvent

private enum class PlaybackOverlay { NONE, CONTROLS, QUICK, HOME }

private val StaticZeroLevels = MutableStateFlow(List(32) { 0f })

/** 只在绘制阶段读取逐帧位置，避免整个页面跟随帧率重组。 */
@Composable
fun rememberPlaybackPosition(state: PlaybackState): () -> Long {
    var position by remember { mutableLongStateOf(state.positionMs) }
    LaunchedEffect(state) {
        position = state.positionMs
        if (state.playing) {
            while (true) {
                withFrameNanos {
                    position =
                        (state.positionMs + (System.nanoTime() - state.sampledAtNs) / 1_000_000)
                            .coerceIn(0, state.durationMs.coerceAtLeast(state.positionMs))
                }
            }
        }
    }
    return { position }
}

@Composable
fun KtvScreen(
    vm: MainViewModel,
    onExit: () -> Unit,
    onPhone: () -> Unit,
) {
    val playback by vm.playback.collectAsStateWithLifecycle()
    val lyric by vm.lyrics.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val download =
        DownloadProgress.describe(
            bytesPerSec = playback.downloadBytesPerSec,
            cachedBytes = playback.cachedBytes,
            contentBytes = playback.song?.size ?: 0L,
        )
    val animateScene = settings.animations && playback.playing
    val levels by remember(animateScene) {
        if (animateScene) vm.levels else StaticZeroLevels
    }.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val lan by vm.lan.state.collectAsStateWithLifecycle()
    val isTouch = LocalIsTouch.current
    val density = LocalDensity.current
    var qrWidthDp by remember { mutableFloatStateOf(0f) }
    var qrHeightDp by remember { mutableFloatStateOf(0f) }
    var bottomHudReserveDp by remember { mutableFloatStateOf(0f) }
    val artwork by rememberArtwork(vm.artwork, playback.song)
    val position = rememberPlaybackPosition(playback)
    var overlay by remember { mutableStateOf(PlaybackOverlay.NONE) }
    var pagingState by remember { mutableStateOf(PlainLyricPagingState()) }
    val effectivePaging = pagingState.syncSource(playback.song?.id, lyric.selected, lyric.lyrics)
    SideEffect {
        if (pagingState != effectivePaging) pagingState = effectivePaging
    }
    var displayNotice by remember(playback.song?.id, lyric.selected, lyric.lyrics) { mutableStateOf<String?>(null) }
    val root = remember { FocusRequester() }
    var longPress by remember { mutableStateOf(false) }
    LaunchedEffect(overlay, isTouch) { if (!isTouch && overlay == PlaybackOverlay.NONE) root.requestFocus() }
    BackHandler {
        overlay = if (overlay == PlaybackOverlay.NONE) PlaybackOverlay.HOME else PlaybackOverlay.NONE
    }
    val keys =
        Modifier.onPreviewKeyEvent { event ->
            val code = event.nativeKeyEvent.keyCode
            val down = event.type == KeyEventType.KeyDown
            when {
                code == AndroidKeyEvent.KEYCODE_MENU -> {
                    if (!down) overlay = if (overlay == PlaybackOverlay.QUICK) PlaybackOverlay.NONE else PlaybackOverlay.QUICK
                    true
                }
                code == AndroidKeyEvent.KEYCODE_CHANNEL_UP || code == AndroidKeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (!down) vm.player.next()
                    true
                }
                code == AndroidKeyEvent.KEYCODE_DPAD_CENTER || code == AndroidKeyEvent.KEYCODE_ENTER -> {
                    if (down && event.nativeKeyEvent.repeatCount > 0) {
                        longPress = true
                        overlay = PlaybackOverlay.QUICK
                        true
                    } else if (!down && longPress) {
                        longPress = false
                        true
                    } else if (overlay == PlaybackOverlay.NONE) {
                        if (!down) overlay = PlaybackOverlay.CONTROLS
                        true
                    } else {
                        false
                    }
                }
                overlay == PlaybackOverlay.NONE &&
                    code in
                    listOf(
                        AndroidKeyEvent.KEYCODE_DPAD_LEFT,
                        AndroidKeyEvent.KEYCODE_DPAD_RIGHT,
                    )
                -> {
                    if (down) vm.player.seekBy(if (code == AndroidKeyEvent.KEYCODE_DPAD_LEFT) -5_000 else 5_000)
                    true
                }
                overlay == PlaybackOverlay.NONE &&
                    effectivePaging.active &&
                    code in listOf(AndroidKeyEvent.KEYCODE_DPAD_UP, AndroidKeyEvent.KEYCODE_DPAD_DOWN) -> {
                    if (down) {
                        val delta = if (code == AndroidKeyEvent.KEYCODE_DPAD_UP) -1 else 1
                        pagingState =
                            pagingState
                                .syncSource(playback.song?.id, lyric.selected, lyric.lyrics)
                                .step(delta)
                    }
                    true
                }
                else -> false
            }
        }
    val pairingUrl = lan.urls.firstOrNull()
    val qrUrl = if (overlay == PlaybackOverlay.NONE) pairingUrl else null
    val songTitle = playback.song?.title ?: "队列已唱完"
    val songArtist = "${playback.song?.artist ?: "请选择歌曲"}${playback.singer?.let { " · $it 点" }.orEmpty()}"

    KtvScene(
        songTitle = songTitle,
        songArtist = songArtist,
        lyrics = lyric.lyrics,
        positionMs = { position() + lyric.offsetMs },
        levels = levels,
        lyricFontSizeSp = settings.lyricFontSizeSp,
        lyricFont = settings.lyricFont,
        showTranslation = settings.showTranslation,
        modifier =
            Modifier
                .fillMaxSize()
                .then(keys)
                .focusRequester(root)
                .focusable(enabled = overlay == PlaybackOverlay.NONE),
        cover = artwork.cover,
        ambient = artwork.ambient,
        animate = animateScene,
        plainOffset = effectivePaging.pageIndex,
        lyricCandidateKey = Triple(playback.song?.id, lyric.selected, lyric.lyrics),
        onPlainPageCount = { count ->
            pagingState =
                pagingState
                    .syncSource(playback.song?.id, lyric.selected, lyric.lyrics)
                    .updatePageCount(count)
        },
        onDisplayNotice = { displayNotice = it },
        bottomHudReserveDp = bottomHudReserveDp,
        topEndQrWidthDp = if (qrUrl != null) qrWidthDp else 0f,
        topEndQrHeightDp = if (qrUrl != null) qrHeightDp else 0f,
    ) {
        if (isTouch) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = {
                                overlay =
                                    when (overlay) {
                                        PlaybackOverlay.NONE -> PlaybackOverlay.CONTROLS
                                        PlaybackOverlay.CONTROLS, PlaybackOverlay.QUICK -> PlaybackOverlay.NONE
                                        PlaybackOverlay.HOME -> PlaybackOverlay.HOME
                                    }
                            },
                            onLongPress = {
                                if (overlay == PlaybackOverlay.NONE) overlay = PlaybackOverlay.QUICK
                            },
                        )
                    }.pointerInput(effectivePaging.active, playback.song?.id, lyric.selected, lyric.lyrics) {
                        if (!effectivePaging.active) return@pointerInput
                        val thresholdPx = 48.dp.toPx()
                        var totalDrag = 0f
                        detectVerticalDragGestures(
                            onDragStart = { totalDrag = 0f },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                totalDrag += dragAmount
                                while (totalDrag <= -thresholdPx) {
                                    pagingState =
                                        pagingState
                                            .syncSource(playback.song?.id, lyric.selected, lyric.lyrics)
                                            .step(1)
                                    totalDrag += thresholdPx
                                }
                                while (totalDrag >= thresholdPx) {
                                    pagingState =
                                        pagingState
                                            .syncSource(playback.song?.id, lyric.selected, lyric.lyrics)
                                            .step(-1)
                                    totalDrag -= thresholdPx
                                }
                            },
                            onDragEnd = { totalDrag = 0f },
                            onDragCancel = { totalDrag = 0f },
                        )
                    },
            )
        }
        val next = queue.firstOrNull { it.queueId != playback.queueId }
        val hudInsets = if (isTouch) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier
        val horizontalEdgePad = if (isTouch) 20.dp else 48.dp
        val verticalEdgePad = if (isTouch) 12.dp else 27.dp
        Box(Modifier.fillMaxSize().then(hudInsets)) {
            if (qrUrl != null) {
                Column(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = verticalEdgePad, end = horizontalEdgePad)
                        .onSizeChanged {
                            qrWidthDp = with(density) { it.width.toDp().value }
                            qrHeightDp = with(density) { it.height.toDp().value }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    PairingQr(qrUrl, Modifier.size(if (isTouch) 56.dp else 68.dp))
                    Text("扫码点歌", style = MaterialTheme.typography.labelMedium)
                }
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { bottomHudReserveDp = with(density) { it.height.toDp().value } }
                    .padding(start = horizontalEdgePad, end = horizontalEdgePad, bottom = verticalEdgePad),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val banner =
                    resolveKtvStatusBanner(
                        playbackError = playback.error,
                        buffering = playback.buffering,
                        download = download,
                        downloadError = playback.downloadError,
                        lyricLoading = lyric.loading,
                        lyricMessage = lyric.message,
                        displayNotice = displayNotice,
                        artworkError = artwork.error,
                        lanError = lan.error,
                    )
                if (banner != null) {
                    Text(
                        banner.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color =
                            when (banner.tone) {
                                KtvStatusTone.DANGER -> Palette.Danger
                                KtvStatusTone.WARNING -> Palette.Amber
                                KtvStatusTone.MUTED -> Palette.InkDim
                            },
                    )
                }
                // 缓冲速度持续显示：播放中与暂停回填期间都展示真实载荷速率，无传输时明确显示 0 / 已缓存
                val downloadLabel =
                    when (download) {
                        DownloadProgress.Cached -> "已缓存"
                        is DownloadProgress.Transferring ->
                            "下载 " + BufferingSpeedTracker.formatSpeedOrIdle(download.bytesPerSec)
                        DownloadProgress.Idle -> ""
                    }
                if (downloadLabel.isNotEmpty() && !playback.buffering && playback.error == null) {
                    Text(downloadLabel, style = MaterialTheme.typography.labelMedium, color = Palette.InkDim, maxLines = 1)
                }
                var dragFraction by remember(playback.queueId) { mutableStateOf<Float?>(null) }
                val latestDurationMs by rememberUpdatedState(playback.durationMs)
                val shownPositionMs = dragFraction?.let { (it * playback.durationMs).toLong() } ?: playback.positionMs
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val vocalLabel = if (playback.vocalCut) "简易消人声" else "原唱"
                    val nextLabel =
                        if (!isTouch) {
                            " · " + (next?.let { "下一首：${it.title}" } ?: "没有待唱歌曲")
                        } else {
                            ""
                        }
                    Text(
                        "${formatDuration(shownPositionMs)} / ${formatDuration(playback.durationMs)} · $vocalLabel$nextLabel",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (effectivePaging.active) {
                            val hintAction = if (isTouch) "上下滑动翻页" else "↑↓翻页"
                            "纯文本歌词 ${effectivePaging.shownPageNumber}/${effectivePaging.pageCount} · $hintAction"
                        } else if (isTouch) {
                            "轻触控制 · 长按快捷设置 · 拖动进度条"
                        } else {
                            "OK 控制 · ←→ 5 秒 · 菜单 快捷设置"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                    )
                }
                if (isTouch) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(24.dp)
                            .pointerInput(playback.queueId) {
                                detectTapGestures { offset ->
                                    val duration = latestDurationMs
                                    if (duration > 0 && size.width > 0) {
                                        val fraction = (offset.x / size.width).coerceIn(0f, 1f)
                                        vm.player.seekTo((fraction * duration).toLong())
                                    }
                                }
                            }.pointerInput(playback.queueId) {
                                detectHorizontalDragGestures(
                                    onDragStart = { offset ->
                                        if (latestDurationMs > 0 && size.width > 0) {
                                            dragFraction = (offset.x / size.width).coerceIn(0f, 1f)
                                        }
                                    },
                                    onHorizontalDrag = { change, _ ->
                                        change.consume()
                                        if (latestDurationMs > 0 && size.width > 0) {
                                            dragFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                                        }
                                    },
                                    onDragEnd = {
                                        val duration = latestDurationMs
                                        dragFraction?.let { fraction ->
                                            if (duration > 0) vm.player.seekTo((fraction * duration).toLong())
                                        }
                                        dragFraction = null
                                    },
                                    onDragCancel = { dragFraction = null },
                                )
                            },
                    ) {
                        Canvas(Modifier.fillMaxSize()) {
                            val y = size.height / 2f
                            drawLine(Palette.InkDim.copy(alpha = 0.3f), Offset(0f, y), Offset(size.width, y), 6f)
                            val fraction =
                                (dragFraction ?: (position().toFloat() / playback.durationMs.coerceAtLeast(1)))
                                    .coerceIn(0f, 1f)
                            val x = size.width * fraction
                            drawLine(Palette.Cyan, Offset(0f, y), Offset(x, y), 6f)
                            drawCircle(Palette.Cyan, radius = if (dragFraction != null) 14f else 9f, center = Offset(x, y))
                        }
                    }
                } else {
                    Canvas(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        drawLine(Palette.InkDim.copy(alpha = 0.3f), Offset.Zero, Offset(size.width, 0f), 4f)
                        val fraction = position().toFloat() / playback.durationMs.coerceAtLeast(1)
                        drawLine(Palette.Cyan, Offset.Zero, Offset(size.width * fraction.coerceIn(0f, 1f), 0f), 4f)
                    }
                }
            }
            when (overlay) {
                PlaybackOverlay.NONE -> Unit
                PlaybackOverlay.CONTROLS -> {
                    val focus = rememberFocusOn(Unit)
                    GlassPanel(
                        Modifier.align(Alignment.BottomCenter).padding(bottom = maxOf(94f, bottomHudReserveDp + 8f).dp),
                        style = GlassStyles.Sheet,
                    ) {
                        Row(
                            Modifier
                                .padding(16.dp)
                                .let { if (isTouch) it.horizontalScroll(rememberScrollState()) else it },
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CapsuleButton(
                                if (playback.playing) {
                                    "暂停"
                                } else if (playback.error != null) {
                                    "重试"
                                } else {
                                    "播放"
                                },
                                vm.player::togglePause,
                                Modifier.focusRequester(focus),
                            )
                            CapsuleButton("下一首", vm.player::next)
                            CapsuleButton(if (playback.vocalCut) "恢复原唱" else "消人声", { vm.player.setVocalCut(!playback.vocalCut) })
                            CapsuleButton("重唱", vm.player::restart)
                            CapsuleButton("更多", { overlay = PlaybackOverlay.QUICK })
                            if (isTouch) CapsuleButton("返回主页", { overlay = PlaybackOverlay.HOME })
                            CapsuleButton("收起", { overlay = PlaybackOverlay.NONE })
                        }
                    }
                }
                PlaybackOverlay.QUICK -> {
                    val focus = rememberFocusOn(Unit)
                    GlassPanel(
                        Modifier
                            .align(Alignment.CenterEnd)
                            .padding(top = verticalEdgePad, bottom = verticalEdgePad, end = horizontalEdgePad)
                            .width(332.dp),
                        style = GlassStyles.Sheet,
                    ) {
                        Column(
                            Modifier.padding(horizontal = 16.dp, vertical = 14.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("快捷设置", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                CapsuleButton("关闭", { overlay = PlaybackOverlay.NONE })
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CapsuleButton(
                                    if (playback.vocalCut) "消人声 · 开" else "原唱",
                                    { vm.player.setVocalCut(!playback.vocalCut) },
                                    Modifier.focusRequester(focus),
                                )
                                CapsuleButton(
                                    "翻译 · ${if (settings.showTranslation) "开" else "关"}",
                                    { vm.setShowTranslation(!settings.showTranslation) },
                                    selected = settings.showTranslation,
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "字号 ${settings.lyricFontSizeSp}sp",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                CapsuleButton("−", {
                                    vm.setLyricFontSize(settings.lyricFontSizeSp - LyricLayoutMetrics.FONT_SIZE_STEP_SP)
                                })
                                CapsuleButton("+", {
                                    vm.setLyricFontSize(settings.lyricFontSizeSp + LyricLayoutMetrics.FONT_SIZE_STEP_SP)
                                })
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CapsuleButton("字体 · ${lyricFontLabel(settings.lyricFont)}", vm::cycleLyricFont)
                                CapsuleButton("换一个歌词", vm.lyricRepository::nextCandidate)
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("偏移 ${lyric.offsetMs}ms", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                CapsuleButton("−100ms", { vm.lyricRepository.offsetBy(-100) })
                                CapsuleButton("+100ms", { vm.lyricRepository.offsetBy(100) })
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CapsuleButton("重新查找歌词", vm.lyricRepository::refresh)
                                CapsuleButton("手机点歌", onPhone)
                            }
                        }
                    }
                }
                PlaybackOverlay.HOME -> {
                    val focus = rememberFocusOn(Unit)
                    GlassPanel(Modifier.align(Alignment.Center), style = GlassStyles.Sheet) {
                        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text("返回主页？", style = MaterialTheme.typography.titleMedium)
                            Text("回到点歌主界面，演唱继续播放。", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                CapsuleButton("继续演唱", { overlay = PlaybackOverlay.NONE }, Modifier.focusRequester(focus))
                                CapsuleButton("返回主页", onExit)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun lyricFontLabel(font: LyricFont): String =
    when (font) {
        LyricFont.SANS -> "黑体"
        LyricFont.SERIF -> "衬线"
        LyricFont.MONOSPACE -> "等宽"
    }

internal enum class KtvStatusTone { MUTED, WARNING, DANGER }

internal data class KtvStatusBanner(
    val text: String,
    val tone: KtvStatusTone,
)

internal fun resolveKtvStatusBanner(
    playbackError: String?,
    buffering: Boolean,
    download: DownloadProgress,
    downloadError: String? = null,
    lyricLoading: Boolean,
    lyricMessage: String?,
    displayNotice: String?,
    artworkError: String?,
    lanError: String?,
): KtvStatusBanner? {
    if (playbackError != null) return KtvStatusBanner(playbackError, KtvStatusTone.DANGER)
    if (buffering) {
        val speed =
            when (download) {
                is DownloadProgress.Transferring -> BufferingSpeedTracker.formatSpeedOrIdle(download.bytesPerSec)
                DownloadProgress.Cached -> "已缓存"
                DownloadProgress.Idle -> ""
            }
        return KtvStatusBanner(if (speed.isNotEmpty()) "正在缓冲 · $speed" else "正在缓冲…", KtvStatusTone.MUTED)
    }
    if (lyricLoading) return KtvStatusBanner("正在查找歌词…", KtvStatusTone.MUTED)
    val lyricCombined = listOfNotNull(displayNotice, lyricMessage).joinToString(" · ").ifEmpty { null }
    if (lyricCombined != null) {
        return KtvStatusBanner(lyricCombined, if (displayNotice != null) KtvStatusTone.WARNING else KtvStatusTone.MUTED)
    }
    if (downloadError != null) return KtvStatusBanner("缓存未完成：$downloadError", KtvStatusTone.WARNING)
    if (artworkError != null) return KtvStatusBanner(artworkError, KtvStatusTone.MUTED)
    return lanError?.let { KtvStatusBanner("手机点歌启动失败：$it", KtvStatusTone.DANGER) }
}
