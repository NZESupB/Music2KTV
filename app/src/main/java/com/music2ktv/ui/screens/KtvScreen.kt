package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.lyrics.LyricState
import com.music2ktv.data.playback.PlaybackState
import com.music2ktv.engine.ktv.PlainLyricPagingState
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.GlassDialog
import com.music2ktv.ui.components.LocalModalInteractive
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.formatSongSubtitle
import com.music2ktv.ui.ktv.ArtworkState
import com.music2ktv.ui.ktv.KtvActions
import com.music2ktv.ui.ktv.KtvHudOverlay
import com.music2ktv.ui.ktv.KtvScene
import com.music2ktv.ui.ktv.KtvTrackUiState
import com.music2ktv.ui.ktv.KtvUiState
import com.music2ktv.ui.ktv.PlaybackOverlay
import com.music2ktv.ui.ktv.rememberKtvKeyHandler
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.theme.Music2KtvTheme
import com.music2ktv.ui.theme.Palette

@Composable
private fun rememberPlaybackPosition(state: PlaybackState): () -> Long {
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
    state: KtvUiState,
    actions: KtvActions,
    onExit: () -> Unit,
    onPhone: () -> Unit,
    active: Boolean = true,
    artwork: ArtworkState = ArtworkState(),
) {
    val playback = state.playback
    val lyric = state.lyric
    val settings = state.settings
    val track = state.track
    val isTouch = LocalIsTouch.current
    val animateScene = LocalMotionEnabled.current && playback.playing && active
    var qrWidthDp by remember { mutableFloatStateOf(0f) }
    var qrHeightDp by remember { mutableFloatStateOf(0f) }
    var bottomHudReserveDp by remember { mutableFloatStateOf(0f) }
    val position = rememberPlaybackPosition(playback)
    var overlay by remember { mutableStateOf(PlaybackOverlay.NONE) }
    var skip by remember(playback.queueId) { mutableStateOf(false) }
    var pagingState by remember { mutableStateOf(PlainLyricPagingState()) }
    val effectivePaging = pagingState.syncSource(track?.songId, lyric.selected, lyric.lyrics)
    SideEffect {
        if (pagingState != effectivePaging) pagingState = effectivePaging
    }
    val stepPage: (Int) -> Unit = { delta ->
        pagingState = pagingState.syncSource(track?.songId, lyric.selected, lyric.lyrics).step(delta)
    }
    var displayNotice by remember(track?.songId, lyric.selected, lyric.lyrics) { mutableStateOf<String?>(null) }
    val root = remember { FocusRequester() }
    BackHandler(enabled = active && !skip) {
        overlay = if (overlay == PlaybackOverlay.NONE) PlaybackOverlay.HOME else PlaybackOverlay.NONE
    }
    val keys =
        rememberKtvKeyHandler(
            active,
            skip,
            overlay,
            playback.queueId != null,
            effectivePaging.active,
            onOverlay = { overlay = it },
            onSkip = { skip = true },
            onSeekBy = actions.seekBy,
            onPage = stepPage,
        )
    val qrUrl = if (overlay == PlaybackOverlay.NONE) state.lan.urls.firstOrNull() else null
    val songTitle = track?.title ?: "队列已唱完"
    val songArtist = formatSongSubtitle(track?.artist ?: "请选择歌曲", playback.singer)
    KtvScene(
        songTitle = songTitle,
        songArtist = songArtist,
        lyrics = lyric.lyrics,
        positionMs = { position() + lyric.offsetMs },
        levels = state.levels,
        lyricFontSizeSp = settings.lyricFontSizeSp,
        lyricFont = settings.lyricFont,
        showTranslation = settings.showTranslation,
        modifier =
            Modifier
                .fillMaxSize()
                .then(keys)
                .focusRequester(root)
                .focusable(enabled = active && overlay == PlaybackOverlay.NONE && !skip),
        cover = artwork.cover,
        ambient = artwork.ambient,
        animate = animateScene,
        plainOffset = effectivePaging.pageIndex,
        lyricCandidateKey = Triple(track?.songId, lyric.selected, lyric.lyrics),
        onPlainPageCount = { count ->
            pagingState = pagingState.syncSource(track?.songId, lyric.selected, lyric.lyrics).updatePageCount(count)
        },
        onDisplayNotice = { displayNotice = it },
        bottomHudReserveDp = bottomHudReserveDp,
        topEndQrWidthDp = if (qrUrl != null) qrWidthDp else 0f,
        topEndQrHeightDp = if (qrUrl != null) qrHeightDp else 0f,
    ) {
        val modalInteractive = LocalModalInteractive.current
        LaunchedEffect(active, overlay, skip, isTouch, modalInteractive) {
            if (active && !isTouch && modalInteractive && overlay == PlaybackOverlay.NONE && !skip) {
                withFrameNanos { }
                runCatching { root.requestFocus() }
            }
        }
        if (isTouch) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(active) {
                        if (!active) return@pointerInput
                        detectTapGestures(
                            onTap = {
                                overlay =
                                    when (overlay) {
                                        PlaybackOverlay.NONE -> PlaybackOverlay.CONTROLS
                                        PlaybackOverlay.CONTROLS, PlaybackOverlay.QUICK -> PlaybackOverlay.NONE
                                        PlaybackOverlay.HOME -> PlaybackOverlay.HOME
                                    }
                            },
                            onLongPress = { if (overlay == PlaybackOverlay.NONE) overlay = PlaybackOverlay.QUICK },
                        )
                    }.pointerInput(active, effectivePaging.active, track?.songId, lyric.selected, lyric.lyrics) {
                        if (!active || !effectivePaging.active) return@pointerInput
                        val thresholdPx = 48.dp.toPx()
                        var totalDrag = 0f
                        detectVerticalDragGestures(
                            onDragStart = { totalDrag = 0f },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                totalDrag += dragAmount
                                while (totalDrag <= -thresholdPx) {
                                    stepPage(1)
                                    totalDrag += thresholdPx
                                }
                                while (totalDrag >= thresholdPx) {
                                    stepPage(-1)
                                    totalDrag -= thresholdPx
                                }
                            },
                            onDragEnd = { totalDrag = 0f },
                            onDragCancel = { totalDrag = 0f },
                        )
                    },
            )
        }
        KtvHudOverlay(
            state,
            actions,
            artwork,
            effectivePaging,
            displayNotice,
            position,
            qrUrl,
            overlay,
            active = active && !skip,
            bottomHudReserveDp = bottomHudReserveDp,
            onQrSize = { width, height ->
                qrWidthDp = width
                qrHeightDp = height
            },
            onBottomSize = { bottomHudReserveDp = it },
            onOverlay = { overlay = it },
            onSkip = { skip = true },
            onPhone = onPhone,
        )
        if (active && skip) {
            val current = playback.queueId
            val nextTitle = state.nextSong?.title
            val detail = if (nextTitle == null) "队列中没有下一首。" else "下一首是《$nextTitle》。"
            ConfirmDialog(true, "切到下一首？", "即将切掉《$songTitle》。$detail", "切歌", { skip = false }) {
                skip = false
                actions.next(current)
            }
        }
        val homeVisible = overlay == PlaybackOverlay.HOME
        GlassDialog(
            visible = homeVisible && active,
            onDismissRequest = { overlay = PlaybackOverlay.NONE },
            title = "返回主页？",
            handleBack = false,
            actions = {
                val focus = rememberFocusOn(homeVisible)
                CapsuleButton(
                    "继续演唱",
                    { overlay = PlaybackOverlay.NONE },
                    Modifier.weight(1f).focusRequester(focus),
                    tone = ButtonTone.Accent,
                )
                CapsuleButton("返回主页", onExit, Modifier.weight(1f))
            },
        ) {
            Text("回到点歌主界面，演唱继续播放。", style = MaterialTheme.typography.bodyMedium, color = Palette.InkDim)
        }
    }
}

@Preview(name = "演唱空态", widthDp = 1280, heightDp = 720)
@Composable
private fun KtvScreenPreview() {
    Music2KtvTheme { KtvScreen(KtvUiState(), KtvActions(), {}, {}) }
}

@Preview(name = "演唱歌词", widthDp = 1280, heightDp = 720)
@Composable
private fun KtvLyricsPreview() {
    val lyrics =
        Lyrics(
            listOf(
                LyricLine(0, 8_000, "让音乐陪伴每一个夜晚"),
                LyricLine(8_000, 16_000, "把心里的旋律轻轻唱出来"),
                LyricLine(16_000, 24_000, "这一首歌与你分享"),
            ),
            synced = true,
        )
    val state =
        KtvUiState(
            playback = PlaybackState(queueId = 1L, positionMs = 10_000, durationMs = 180_000),
            track = KtvTrackUiState(1L, "一起唱歌", "示例歌手"),
            lyric = LyricState(documents = listOf(LyricDocument(LyricCandidate("preview", "1", "一起唱歌", "示例歌手", 180_000), lyrics))),
        )
    Music2KtvTheme { KtvScreen(state, KtvActions(), {}, {}) }
}
