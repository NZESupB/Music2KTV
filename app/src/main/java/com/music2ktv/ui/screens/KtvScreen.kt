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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.playback.PlaybackState
import com.music2ktv.engine.template.LyricLayout
import com.music2ktv.engine.template.SongInfoPosition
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
import kotlin.math.abs
import android.view.KeyEvent as AndroidKeyEvent

private enum class PlaybackOverlay { NONE, CONTROLS, QUICK, EXIT }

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
    onEditor: () -> Unit,
    onPhone: () -> Unit,
) {
    val playback by vm.playback.collectAsStateWithLifecycle()
    val lyric by vm.lyrics.collectAsStateWithLifecycle()
    val template by vm.template.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val animateScene = settings.animations && playback.playing
    val levels by remember(animateScene) {
        if (animateScene) vm.levels else StaticZeroLevels
    }.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val lan by vm.lan.state.collectAsStateWithLifecycle()
    val isTouch = LocalIsTouch.current
    val density = LocalDensity.current
    var topHudReserveDp by remember { mutableFloatStateOf(0f) }
    var topEndQrReserveDp by remember { mutableFloatStateOf(0f) }
    var bottomHudReserveDp by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(template.songInfoPosition) {
        if (template.songInfoPosition != SongInfoPosition.TOP) topHudReserveDp = 0f
    }
    val artwork by rememberArtwork(
        vm.artwork,
        playback.song,
        template.background,
        loadCover = template.lyric.layout == LyricLayout.SIDE_COVER,
    )
    val position = rememberPlaybackPosition(playback)
    var overlay by remember { mutableStateOf(PlaybackOverlay.NONE) }
    var plainOffset by remember(playback.song?.id) { mutableIntStateOf(0) }
    val root = remember { FocusRequester() }
    var longPress by remember { mutableStateOf(false) }
    LaunchedEffect(overlay, isTouch) { if (!isTouch && overlay == PlaybackOverlay.NONE) root.requestFocus() }
    BackHandler {
        overlay = if (overlay == PlaybackOverlay.NONE) PlaybackOverlay.EXIT else PlaybackOverlay.NONE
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
                    !lyric.lyrics.synced &&
                    code in listOf(AndroidKeyEvent.KEYCODE_DPAD_UP, AndroidKeyEvent.KEYCODE_DPAD_DOWN) -> {
                    if (down) {
                        plainOffset =
                            (
                                plainOffset +
                                    if (code ==
                                        AndroidKeyEvent.KEYCODE_DPAD_UP
                                    ) {
                                        -1
                                    } else {
                                        1
                                    }
                            ).coerceIn(0, (lyric.lyrics.lines.size - 1).coerceAtLeast(0))
                    }
                    true
                }
                else -> false
            }
        }
    val pairingUrl = lan.urls.firstOrNull()
    val qrUrl = if (template.showQrCode && overlay == PlaybackOverlay.NONE) pairingUrl else null
    val touchTopEndQr = qrUrl != null && isTouch
    KtvScene(
        template,
        lyric.lyrics,
        { position() + lyric.offsetMs },
        levels,
        modifier =
            Modifier
                .fillMaxSize()
                .then(keys)
                .focusRequester(root)
                .focusable(),
        bitmap = artwork.bitmap,
        cover = artwork.cover,
        ambient = artwork.ambient,
        animate = animateScene,
        plainOffset = plainOffset,
        isPreview = false,
        topHudReserveDp = topHudReserveDp,
        bottomHudReserveDp = bottomHudReserveDp,
        topEndReserveDp = if (touchTopEndQr) topEndQrReserveDp else 0f,
    ) {
        if (isTouch) {
            // 仅置于背景与歌词之上、底部栏与浮层之下，避免吞掉控制按钮与进度条指针事件；
            // 纯文本垂直翻行放在独立 pointerInput 中消费拖动事件，从而自然取消背景 tap，不改变浮层状态
            val plainLinesCount = lyric.lyrics.lines.size
            val enablePlainSwipe = !lyric.lyrics.synced && plainLinesCount > 0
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
                                        PlaybackOverlay.EXIT -> PlaybackOverlay.EXIT
                                    }
                            },
                            onLongPress = {
                                if (overlay == PlaybackOverlay.NONE) overlay = PlaybackOverlay.QUICK
                            },
                        )
                    }.pointerInput(enablePlainSwipe, plainLinesCount) {
                        if (!enablePlainSwipe) return@pointerInput
                        val thresholdPx = 48.dp.toPx()
                        var totalDrag = 0f
                        var flipped = false
                        detectVerticalDragGestures(
                            onDragStart = {
                                totalDrag = 0f
                                flipped = false
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                totalDrag += dragAmount
                                if (!flipped && abs(totalDrag) >= thresholdPx) {
                                    // 上滑（totalDrag < 0）向下翻一行，下滑（totalDrag > 0）向上翻一行
                                    val delta = if (totalDrag < 0f) 1 else -1
                                    plainOffset = (plainOffset + delta).coerceIn(0, (plainLinesCount - 1).coerceAtLeast(0))
                                    flipped = true
                                }
                            },
                            onDragEnd = {
                                totalDrag = 0f
                                flipped = false
                            },
                            onDragCancel = {
                                totalDrag = 0f
                                flipped = false
                            },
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
                if (touchTopEndQr) {
                    Column(
                        Modifier
                            .align(Alignment.TopEnd)
                            .onSizeChanged { topEndQrReserveDp = with(density) { it.height.toDp().value } }
                            .padding(top = verticalEdgePad, end = horizontalEdgePad),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        PairingQr(qrUrl, Modifier.size(56.dp))
                        Text("扫码点歌", style = MaterialTheme.typography.labelMedium)
                    }
                } else {
                    val qrBottomPad = maxOf(110f, bottomHudReserveDp + 8f).dp
                    Column(
                        Modifier.align(Alignment.BottomStart).padding(start = horizontalEdgePad, bottom = qrBottomPad),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        PairingQr(qrUrl, Modifier.size(76.dp))
                        Text("扫码点歌", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (template.songInfoPosition == SongInfoPosition.TOP) {
                SongInfoRow(
                    playback = playback,
                    next = next,
                    showNextSong = template.showNextSong,
                    isTouch = isTouch,
                    modifier =
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .onSizeChanged { topHudReserveDp = with(density) { it.height.toDp().value } }
                            .padding(
                                start = horizontalEdgePad,
                                end = if (touchTopEndQr) horizontalEdgePad + 72.dp else horizontalEdgePad,
                                top = verticalEdgePad,
                            ),
                )
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { bottomHudReserveDp = with(density) { it.height.toDp().value } }
                    .padding(start = horizontalEdgePad, end = horizontalEdgePad, bottom = verticalEdgePad),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (template.songInfoPosition == SongInfoPosition.BOTTOM) {
                    SongInfoRow(
                        playback = playback,
                        next = next,
                        showNextSong = template.showNextSong,
                        isTouch = isTouch,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                    )
                }
                val status =
                    playback.error ?: if (playback.buffering) {
                        "正在缓冲…"
                    } else if (lyric.loading) {
                        "正在查找歌词…"
                    } else {
                        lyric.message
                    }
                val lanFailure = if (status == null && artwork.error == null) lan.error?.let { "手机点歌启动失败：$it" } else null
                val detail = status ?: artwork.error ?: lanFailure
                if (detail != null) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color =
                            if (playback.error != null || lanFailure != null) {
                                Palette.Danger
                            } else {
                                Palette.InkDim
                            },
                    )
                }
                var dragFraction by remember(playback.queueId) { mutableStateOf<Float?>(null) }
                val latestDurationMs by rememberUpdatedState(playback.durationMs)
                val shownPositionMs = dragFraction?.let { (it * playback.durationMs).toLong() } ?: playback.positionMs
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "${formatDuration(shownPositionMs)} / ${formatDuration(playback.durationMs)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        if (!lyric.lyrics.synced && lyric.lyrics.lines.isNotEmpty()) {
                            if (isTouch) "纯文本歌词 · 上下滑动翻行" else "纯文本歌词 · ↑↓翻行"
                        } else if (isTouch) {
                            "轻触控制 · 长按快捷设置 · 拖动进度条"
                        } else {
                            "OK 控制 · ←→ 5 秒 · 菜单 快捷设置"
                        },
                        style = MaterialTheme.typography.bodyMedium,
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
                                } else if (playback.error !=
                                    null
                                ) {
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
                            if (isTouch) CapsuleButton("离开", { overlay = PlaybackOverlay.EXIT })
                            CapsuleButton("收起", { overlay = PlaybackOverlay.NONE })
                        }
                    }
                }
                PlaybackOverlay.QUICK -> {
                    val focus = rememberFocusOn(Unit)
                    GlassPanel(
                        Modifier.align(Alignment.CenterEnd).padding(end = if (isTouch) 20.dp else 48.dp).width(294.dp),
                        style = GlassStyles.Sheet,
                    ) {
                        Column(
                            Modifier.padding(18.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Text("快捷设置", style = MaterialTheme.typography.titleMedium)
                            CapsuleButton(
                                if (playback.vocalCut) "简易消人声 · 开" else "原唱",
                                { vm.player.setVocalCut(!playback.vocalCut) },
                                Modifier.focusRequester(focus),
                            )
                            CapsuleButton("模板 · ${template.name}", vm::cycleTemplate)
                            CapsuleButton("编辑模板", onEditor)
                            Text("歌词偏移 ${lyric.offsetMs}ms · 正值提前", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CapsuleButton("−100ms", { vm.lyricRepository.offsetBy(-100) })
                                CapsuleButton("+100ms", { vm.lyricRepository.offsetBy(100) })
                            }
                            CapsuleButton("换一个歌词", vm.lyricRepository::nextCandidate)
                            CapsuleButton("重新查找歌词", vm.lyricRepository::refresh)
                            CapsuleButton("手机点歌", onPhone)
                            CapsuleButton("关闭", { overlay = PlaybackOverlay.NONE })
                        }
                    }
                }
                PlaybackOverlay.EXIT -> {
                    val focus = rememberFocusOn(Unit)
                    GlassPanel(Modifier.align(Alignment.Center), style = GlassStyles.Sheet) {
                        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text("离开演唱画面？", style = MaterialTheme.typography.titleMedium)
                            Text("返回点歌可继续点歌，音乐保持播放。", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                CapsuleButton("继续演唱", { overlay = PlaybackOverlay.NONE }, Modifier.focusRequester(focus))
                                CapsuleButton("返回点歌", onExit)
                                CapsuleButton("暂停并返回", {
                                    vm.player.stop()
                                    onExit()
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SongInfoRow(
    playback: PlaybackState,
    next: QueueRow?,
    showNextSong: Boolean,
    isTouch: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(modifier, horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.weight(1f)) {
            Text(playback.song?.title ?: "队列已唱完", style = MaterialTheme.typography.titleLarge, maxLines = 1)
            Text(
                "${playback.song?.artist ?: "请选择歌曲"}${playback.singer?.let { " · $it 点" }.orEmpty()}",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!isTouch) {
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(260.dp)) {
                Text(if (playback.vocalCut) "简易消人声" else "原唱", color = Palette.Cyan)
                if (showNextSong) {
                    Text(
                        next?.let { "下一首：${it.title}${it.singer?.let { singer -> " · $singer" }.orEmpty()}" } ?: "没有待唱歌曲",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.InkDim,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
