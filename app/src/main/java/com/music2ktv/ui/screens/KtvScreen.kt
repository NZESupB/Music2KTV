package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import com.music2ktv.engine.io.ByteFormat
import com.music2ktv.engine.io.DownloadProgress
import com.music2ktv.engine.io.PlaybackControlDefaults
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.engine.ktv.PlainLyricPagingState
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.GlassDialog
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.ProgressTrack
import com.music2ktv.ui.components.formatDuration
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.ktv.KtvScene
import com.music2ktv.ui.ktv.rememberArtwork
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers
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
    active: Boolean = true,
) {
    val playback by vm.playback.collectAsStateWithLifecycle()
    val lyric by vm.lyrics.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val motionEnabled = LocalMotionEnabled.current
    val download =
        DownloadProgress.describe(
            bytesPerSec = playback.downloadBytesPerSec,
            cachedBytes = playback.cachedBytes,
            contentBytes = playback.song?.size ?: 0L,
        )
    val animateScene = motionEnabled && playback.playing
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
    var skip by remember(playback.queueId) { mutableStateOf(false) }
    var pagingState by remember { mutableStateOf(PlainLyricPagingState()) }
    val effectivePaging = pagingState.syncSource(playback.song?.id, lyric.selected, lyric.lyrics)
    SideEffect {
        if (pagingState != effectivePaging) pagingState = effectivePaging
    }
    var displayNotice by remember(playback.song?.id, lyric.selected, lyric.lyrics) { mutableStateOf<String?>(null) }
    val root = remember { FocusRequester() }
    var longPress by remember { mutableStateOf(false) }
    LaunchedEffect(active, overlay, isTouch) {
        if (active && !isTouch && overlay == PlaybackOverlay.NONE) {
            runCatching { root.requestFocus() }
        }
    }
    BackHandler(enabled = active && !skip) {
        overlay = if (overlay == PlaybackOverlay.NONE) PlaybackOverlay.HOME else PlaybackOverlay.NONE
    }
    val keys =
        Modifier.onPreviewKeyEvent { event ->
            if (!active || skip || overlay == PlaybackOverlay.HOME) return@onPreviewKeyEvent false
            val code = event.nativeKeyEvent.keyCode
            val down = event.type == KeyEventType.KeyDown
            when {
                code == AndroidKeyEvent.KEYCODE_MENU -> {
                    if (!down) overlay = if (overlay == PlaybackOverlay.QUICK) PlaybackOverlay.NONE else PlaybackOverlay.QUICK
                    true
                }
                code == AndroidKeyEvent.KEYCODE_CHANNEL_UP || code == AndroidKeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (!down && playback.queueId != null) skip = true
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
                    if (down) {
                        vm.player.seekBy(
                            if (code ==
                                AndroidKeyEvent.KEYCODE_DPAD_LEFT
                            ) {
                                -PlaybackControlDefaults.SEEK_STEP_MS
                            } else {
                                PlaybackControlDefaults.SEEK_STEP_MS
                            },
                        )
                    }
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
    var lastQrUrl by remember { mutableStateOf<String?>(null) }
    if (qrUrl != null) lastQrUrl = qrUrl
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
                // 仅在无浮层且处于激活态时允许根节点聚焦，避免嵌套焦点在浮层开启时消费首次返回键
                .focusable(enabled = active && overlay == PlaybackOverlay.NONE && !skip),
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
            AnimatedVisibility(
                visible = qrUrl != null,
                modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = verticalEdgePad, end = horizontalEdgePad),
                enter =
                    if (motionEnabled) {
                        fadeIn(MotionTokens.tweenSpec(MotionTokens.FAST_MS, MotionTokens.Decelerate, true))
                    } else {
                        EnterTransition.None
                    },
                exit =
                    if (motionEnabled) {
                        fadeOut(MotionTokens.tweenSpec(120, MotionTokens.Accelerate, true))
                    } else {
                        ExitTransition.None
                    },
            ) {
                val shownUrl = qrUrl ?: lastQrUrl
                if (shownUrl != null) {
                    Column(
                        Modifier.onSizeChanged {
                            qrWidthDp = with(density) { it.width.toDp().value }
                            qrHeightDp = with(density) { it.height.toDp().value }
                        },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        PairingQr(shownUrl, Modifier.size(if (isTouch) 56.dp else 68.dp))
                        Text("扫码点歌", style = MaterialTheme.typography.labelMedium)
                    }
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
                // 缓冲速度持续显示：播放中与暂停回填期间都展示真实载荷速率，无传输时明确显示 0 / 已缓存
                val downloadLabel =
                    when (download) {
                        DownloadProgress.Cached -> "已缓存"
                        is DownloadProgress.Transferring ->
                            "下载 " + ByteFormat.formatSpeedOrIdle(download.bytesPerSec)
                        DownloadProgress.Idle -> ""
                    }
                // 合并单行状态槽位，避免状态横幅与下载速率交替出现造成底部 HUD 高度频繁抖动
                if (banner != null) {
                    Text(
                        text = banner.text,
                        style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                        color =
                            when (banner.tone) {
                                KtvStatusTone.DANGER -> Palette.Danger
                                KtvStatusTone.WARNING -> Palette.Amber
                                KtvStatusTone.MUTED -> Palette.InkDim
                            },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (downloadLabel.isNotEmpty() && !playback.buffering && playback.error == null) {
                    Text(
                        text = downloadLabel,
                        style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                        color = Palette.InkDim,
                        maxLines = 1,
                    )
                }

                var dragFraction by remember(playback.queueId) { mutableStateOf<Float?>(null) }
                val latestDurationMs by rememberUpdatedState(playback.durationMs)
                val shownPositionMs = dragFraction?.let { (it * playback.durationMs).toLong() } ?: playback.positionMs
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val vocalLabel = playback.vocalStatus
                    val nextLabel =
                        if (!isTouch) {
                            " · " + (next?.let { "下一首：${it.title}" } ?: "没有待唱歌曲")
                        } else {
                            ""
                        }
                    Text(
                        text = "${formatDuration(shownPositionMs)} / ${formatDuration(playback.durationMs)} · $vocalLabel$nextLabel",
                        style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text =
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
                        ProgressTrack(
                            fractionProvider = {
                                (dragFraction ?: (position().toFloat() / playback.durationMs.coerceAtLeast(1))).coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxSize(),
                            trackHeight = 4.dp,
                            thumbRadius = if (dragFraction != null) 7.dp else 5.dp,
                        )
                    }
                } else {
                    ProgressTrack(
                        fractionProvider = { position().toFloat() / playback.durationMs.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        trackHeight = 4.dp,
                    )
                }
            }

            // 1. 底部控制条浮层
            val controlsVisible = overlay == PlaybackOverlay.CONTROLS
            AnimatedVisibility(
                visible = controlsVisible,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = maxOf(94f, bottomHudReserveDp + 8f).dp),
                enter =
                    if (motionEnabled) {
                        fadeIn(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, true)) +
                            slideInVertically(MotionTokens.tweenSpec(MotionTokens.MEDIUM_MS, MotionTokens.Decelerate, true)) { it / 3 }
                    } else {
                        EnterTransition.None
                    },
                exit =
                    if (motionEnabled) {
                        fadeOut(MotionTokens.tweenSpec(130, MotionTokens.Accelerate, true)) +
                            slideOutVertically(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, true)) { it / 4 }
                    } else {
                        ExitTransition.None
                    },
            ) {
                val controlsActive = active && controlsVisible && !skip
                CompositionLocalProvider(LocalPageActive provides controlsActive) {
                    val focus = rememberFocusOn(controlsVisible)
                    GlassPanel(
                        modifier = Modifier.blockFocusWhen(!controlsActive),
                        style = GlassStyles.Sheet,
                    ) {
                        Row(
                            Modifier
                                .let { if (isTouch) it.horizontalScroll(rememberScrollState()) else it }
                                .padding(horizontal = UiTokens.SheetPadding, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CapsuleButton(
                                label =
                                    if (playback.playing) {
                                        "暂停"
                                    } else if (playback.error != null) {
                                        "重试"
                                    } else {
                                        "播放"
                                    },
                                onClick = vm.player::togglePause,
                                modifier = Modifier.widthIn(min = 68.dp).focusRequester(focus),
                                tone = ButtonTone.Accent,
                            )
                            CapsuleButton("下一首", { skip = true }, enabled = playback.queueId != null)
                            CapsuleButton(
                                label = if (playback.vocalCut) "恢复原唱" else "AI 消人声",
                                onClick = { vm.player.setVocalCut(!playback.vocalCut) },
                                modifier = Modifier.widthIn(min = 84.dp),
                                selected = playback.vocalCut,
                            )
                            CapsuleButton("重唱", vm.player::restart)
                            CapsuleButton("更多", { overlay = PlaybackOverlay.QUICK })
                            if (isTouch) CapsuleButton("返回主页", { overlay = PlaybackOverlay.HOME })
                            CapsuleButton("收起", { overlay = PlaybackOverlay.NONE })
                        }
                    }
                }
            }

            // 2. 右侧快捷设置面板（双列整齐栅格）
            val quickVisible = overlay == PlaybackOverlay.QUICK
            AnimatedVisibility(
                visible = quickVisible,
                modifier =
                    Modifier
                        .align(Alignment.CenterEnd)
                        .padding(top = verticalEdgePad, bottom = verticalEdgePad, end = horizontalEdgePad),
                enter =
                    if (motionEnabled) {
                        fadeIn(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, true)) +
                            slideInHorizontally(MotionTokens.tweenSpec(220, MotionTokens.Emphasized, true)) { it / 2 }
                    } else {
                        EnterTransition.None
                    },
                exit =
                    if (motionEnabled) {
                        fadeOut(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, true)) +
                            slideOutHorizontally(MotionTokens.tweenSpec(MotionTokens.FAST_MS, MotionTokens.Accelerate, true)) { it / 2 }
                    } else {
                        ExitTransition.None
                    },
            ) {
                val quickActive = active && quickVisible && !skip
                val stepperWidth = UiTokens.stepperButtonWidth(isTouch)
                val offsetBtnWidth = if (isTouch) 76.dp else 68.dp
                CompositionLocalProvider(LocalPageActive provides quickActive) {
                    val focus = rememberFocusOn(quickVisible)
                    GlassPanel(
                        modifier = Modifier.width(332.dp).blockFocusWhen(!quickActive),
                        style = GlassStyles.Sheet,
                    ) {
                        Column(
                            Modifier.padding(horizontal = UiTokens.SheetPadding, vertical = 14.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("快捷设置", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                CapsuleButton("关闭", { overlay = PlaybackOverlay.NONE }, size = ButtonSize.Compact)
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CapsuleButton(
                                    label = if (playback.vocalCut) "消人声 · 开" else "原唱",
                                    onClick = { vm.player.setVocalCut(!playback.vocalCut) },
                                    modifier = Modifier.weight(1f).focusRequester(focus),
                                    selected = playback.vocalCut,
                                )
                                CapsuleButton(
                                    label = "翻译 · ${if (settings.showTranslation) "开" else "关"}",
                                    onClick = { vm.setShowTranslation(!settings.showTranslation) },
                                    modifier = Modifier.weight(1f),
                                    selected = settings.showTranslation,
                                )
                            }
                            Text(
                                text = playback.vocalStatus,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Palette.InkDim,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CapsuleButton(
                                    label = "轻度 · 75%",
                                    onClick = { vm.player.setVocalCutStrength(PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH) },
                                    modifier = Modifier.weight(1f),
                                    selected = playback.vocalStrength == PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH,
                                )
                                CapsuleButton(
                                    label = "标准 · 100%",
                                    onClick = { vm.player.setVocalCutStrength(PlaybackControlDefaults.VOCAL_CUT_FULL_STRENGTH) },
                                    modifier = Modifier.weight(1f),
                                    selected = playback.vocalStrength == PlaybackControlDefaults.VOCAL_CUT_FULL_STRENGTH,
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "字号 ${settings.lyricFontSizeSp}sp",
                                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                                    modifier = Modifier.weight(1f),
                                )
                                CapsuleButton(
                                    label = "−",
                                    onClick = { vm.setLyricFontSize(settings.lyricFontSizeSp - LyricLayoutMetrics.FONT_SIZE_STEP_SP) },
                                    modifier = Modifier.width(stepperWidth),
                                    size = ButtonSize.Compact,
                                )
                                CapsuleButton(
                                    label = "+",
                                    onClick = { vm.setLyricFontSize(settings.lyricFontSizeSp + LyricLayoutMetrics.FONT_SIZE_STEP_SP) },
                                    modifier = Modifier.width(stepperWidth),
                                    size = ButtonSize.Compact,
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CapsuleButton(
                                    label = "字体 · ${lyricFontLabel(settings.lyricFont)}",
                                    onClick = vm::cycleLyricFont,
                                    modifier = Modifier.weight(1f),
                                )
                                CapsuleButton(
                                    label = "换一个歌词",
                                    onClick = vm.lyricRepository::nextCandidate,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "偏移 ${formatOffsetMs(lyric.offsetMs)}",
                                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                                    modifier = Modifier.weight(1f),
                                )
                                CapsuleButton(
                                    label = "−100ms",
                                    onClick = { vm.lyricRepository.offsetBy(-PlaybackControlDefaults.LYRIC_OFFSET_STEP_MS) },
                                    modifier = Modifier.widthIn(min = offsetBtnWidth),
                                    size = ButtonSize.Compact,
                                )
                                CapsuleButton(
                                    label = "+100ms",
                                    onClick = { vm.lyricRepository.offsetBy(PlaybackControlDefaults.LYRIC_OFFSET_STEP_MS) },
                                    modifier = Modifier.widthIn(min = offsetBtnWidth),
                                    size = ButtonSize.Compact,
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CapsuleButton(
                                    label = "重新查找歌词",
                                    onClick = vm.lyricRepository::refresh,
                                    modifier = Modifier.weight(1f),
                                )
                                CapsuleButton(
                                    label = "手机点歌",
                                    onClick = onPhone,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. 返回主页模态弹窗（复用标准 GlassDialog；返回键由 KtvScreen 顶层 BackHandler 统一管理）
        val homeVisible = overlay == PlaybackOverlay.HOME
        if (active && skip) {
            val current = playback.queueId
            val nextTitle = queue.firstOrNull { it.queueId != current }?.title
            val detail = if (nextTitle == null) "队列中没有下一首。" else "下一首是《$nextTitle》。"
            ConfirmDialog(true, "切到下一首？", "即将切掉《$songTitle》。$detail", "切歌", { skip = false }) {
                skip = false
                if (vm.playback.value.queueId == current) vm.player.next()
            }
        }
        GlassDialog(
            visible = homeVisible,
            onDismissRequest = { overlay = PlaybackOverlay.NONE },
            title = "返回主页？",
            handleBack = false,
            actions = {
                val focus = rememberFocusOn(homeVisible)
                CapsuleButton(
                    label = "继续演唱",
                    onClick = { overlay = PlaybackOverlay.NONE },
                    modifier = Modifier.weight(1f).focusRequester(focus),
                    tone = ButtonTone.Accent,
                )
                CapsuleButton(
                    label = "返回主页",
                    onClick = onExit,
                    modifier = Modifier.weight(1f),
                )
            },
        ) {
            Text(
                text = "回到点歌主界面，演唱继续播放。",
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.InkDim,
            )
        }
    }
}

private fun formatOffsetMs(offsetMs: Long): String = if (offsetMs > 0L) "+${offsetMs}ms" else "${offsetMs}ms"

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
                is DownloadProgress.Transferring -> ByteFormat.formatSpeedOrIdle(download.bytesPerSec)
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
