package com.music2ktv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.QueueRow
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.EmptyHint
import com.music2ktv.ui.components.GlassPageHeader
import com.music2ktv.ui.components.LocalModalInteractive
import com.music2ktv.ui.components.SongArt
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.formatDuration
import com.music2ktv.ui.formatSongSubtitle
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.queue.QueueActions
import com.music2ktv.ui.queue.QueueUiState
import com.music2ktv.ui.theme.Music2KtvTheme
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers

@Composable
fun QueueScreen(
    uiState: QueueUiState,
    actions: QueueActions,
    focusToken: Int,
    onBack: () -> Unit,
    onPickSongs: () -> Unit,
    onPlay: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    var initialFocusRequested by remember(focusToken) { mutableStateOf(false) }
    val primary = rememberFocusOn(focusToken, enabled = !initialFocusRequested, onFocused = { initialFocusRequested = true })
    val focusManager = LocalFocusManager.current
    val queue = uiState.queue
    val playback = uiState.playback
    val pinButtonWidth = if (isTouch) 68.dp else 60.dp
    var removing by remember { mutableStateOf<QueueRow?>(null) }
    var pendingFocusRemoval by remember { mutableStateOf<Pair<Long?, Long?>?>(null) }
    val queueIds = remember(queue) { queue.map { it.queueId } }
    val rowFocus = remember(queueIds) { queueIds.associateWith { FocusRequester() } }
    val modalInteractive = LocalModalInteractive.current
    val pageActive = LocalPageActive.current
    val listState = rememberLazyListState()
    val next = uiState.nextSong

    LaunchedEffect(queueIds, modalInteractive, pageActive, pendingFocusRemoval) {
        val pending = pendingFocusRemoval ?: return@LaunchedEffect
        if (pending.first in queueIds || !modalInteractive || !pageActive || isTouch) return@LaunchedEffect
        queueIds.indexOf(pending.second).takeIf { it >= 0 }?.let { listState.scrollToItem(it) }
        withFrameNanos { }
        val target = pending.second
        if (target == null) {
            runCatching { primary.requestFocus() }
        } else {
            runCatching { rowFocus[target]?.requestFocus() ?: primary.requestFocus() }
        }
        pendingFocusRemoval = null
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch))) {
        GlassPageHeader(
            title = "已点 ${queue.size} 首",
            onBack = onBack,
        ) {
            if (queue.isNotEmpty()) {
                CapsuleButton("开始演唱", onPlay, tone = ButtonTone.Accent)
            }
            CapsuleButton("+ 继续点歌", onClick = onPickSongs, modifier = Modifier.focusRequester(primary))
        }
        if (queue.isEmpty()) {
            EmptyHint(
                "还没有点歌",
                if (isTouch) "到「点歌」页搜索歌曲并点按加入队列" else "到「点歌」页用首字母找歌，按 OK 加入队列",
                Modifier.fillMaxSize(),
            )
        } else {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                contentPadding = UiTokens.ListContentPadding,
            ) {
                itemsIndexed(queue, key = { _, item -> item.queueId }) { index, item ->
                    val isPlayingItem = item.queueId == playback.queueId
                    val isNextItem = next?.queueId == item.queueId
                    GlassPanel(
                        modifier =
                            Modifier
                                .animateItem(
                                    fadeInSpec = if (motionEnabled) MotionTokens.tweenSpec(160, MotionTokens.Decelerate, true) else null,
                                    placementSpec =
                                        if (motionEnabled) {
                                            MotionTokens.tweenSpec(220, MotionTokens.Emphasized, true)
                                        } else {
                                            null
                                        },
                                    fadeOutSpec = if (motionEnabled) MotionTokens.tweenSpec(140, MotionTokens.Accelerate, true) else null,
                                ).fillMaxWidth()
                                .height(UiTokens.listRowDoubleHeight(isTouch)),
                        style = GlassStyles.Card,
                    ) {
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                        ) {
                            Text(
                                text =
                                    when {
                                        isPlayingItem -> "当前"
                                        isNextItem -> "下一首"
                                        else -> "${index + 1}"
                                    },
                                style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                color = if (isPlayingItem) Palette.Cyan else Palette.InkDim,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.width(48.dp),
                            )
                            if (!isTouch) SongArt(item.songId)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = formatSongSubtitle(item.artist, item.singer),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = formatDuration(item.durationMs),
                                style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                color = Palette.InkDim,
                                textAlign = TextAlign.End,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.widthIn(min = 44.dp),
                            )
                            // 首行无「置顶」时保留同宽占位，使所有行的时长与移除列严格纵向对齐
                            if (!isNextItem && !isPlayingItem) {
                                CapsuleButton(
                                    label = "置顶",
                                    onClick = {
                                        // 首行没有「置顶」：先把焦点移到本行「移除」，随该行一起移到顶部
                                        if (!isTouch) focusManager.moveFocus(FocusDirection.Right)
                                        actions.moveToTop(item)
                                    },
                                    modifier = Modifier.width(pinButtonWidth),
                                    size = ButtonSize.Compact,
                                )
                            } else {
                                Spacer(Modifier.width(pinButtonWidth))
                            }
                            CapsuleButton(
                                label = "移除",
                                onClick = { removing = item },
                                modifier = Modifier.focusRequester(rowFocus.getValue(item.queueId)),
                                size = ButtonSize.Compact,
                            )
                        }
                    }
                }
            }
        }
    }
    removing?.let { song ->
        val current = song.queueId == playback.queueId
        val detail = if (current) next?.let { "下一首是《${it.title}》。" } ?: "队列中没有下一首。" else ""
        ConfirmDialog(true, "移除歌曲？", "将从队列移除《${song.title}》。$detail", "移除", {
            if (!isTouch) pendingFocusRemoval = null to song.queueId
            removing = null
        }) {
            removing = null
            val index = queue.indexOfFirst { it.queueId == song.queueId }
            if (index >= 0) {
                if (!isTouch) {
                    pendingFocusRemoval =
                        song.queueId to
                        if (queue.size == 1) {
                            null
                        } else {
                            queue.getOrNull(if (index < queue.lastIndex) index + 1 else index - 1)?.queueId
                        }
                }
                actions.removeFromQueue(song)
            }
        }
    }
}

@Preview(widthDp = 960, heightDp = 540)
@Composable
private fun QueueScreenPreview() {
    Music2KtvTheme {
        QueueScreen(
            QueueUiState(queue = listOf(QueueRow(1, 1, "海阔天空", "Beyond", 326_000, "客人"))),
            QueueActions(),
            0,
            {},
            {},
            {},
        )
    }
}
