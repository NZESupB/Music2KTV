package com.music2ktv.ui.picker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.SongRow
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.BrowseSelection
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.SongArt
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.formatDuration
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.collectWhileActive
import com.music2ktv.ui.shell.TvPickerFocus
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private data class SongPage(
    val rows: List<SongRow> = emptyList(),
    val error: String? = null,
)

@Composable
internal fun TvSongPage(
    state: PickerUiState,
    actions: PickerActions,
    browse: BrowseSelection,
    title: String,
    positions: Map<Long, Int>,
    focus: TvPickerFocus,
    focusToken: Int,
    onPage: (Int) -> Unit,
    onEmpty: () -> Unit,
    query: String? = null,
    onClose: (() -> Unit)? = null,
) {
    val active = LocalPageActive.current
    val isTouch = LocalIsTouch.current
    val keyboard = query != null
    var retry by remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val headerHeight = UiTokens.buttonCompactHeight(isTouch)
        val minRowHeight = if (isTouch) 46.dp else 52.dp
        val rowsPerPage = ((maxHeight - headerHeight) / (minRowHeight + UiTokens.SpacingTight)).toInt().coerceIn(3, PICKER_ROWS)
        val offset = browse.page * rowsPerPage
        val batch = browse.copy(page = offset / PICKER_PAGE_SIZE)
        val start = offset % PICKER_PAGE_SIZE
        val page =
            key(batch, query, retry) {
                val source =
                    remember(actions.songs) {
                        actions
                            .songs(query.orEmpty(), batch)
                            .map { SongPage(it) }
                            .catch { emit(SongPage(error = "读取曲库失败 · ${it.javaClass.simpleName}")) }
                    }
                val loaded by source.collectWhileActive(active, null)
                loaded
            }
        val songs = page?.rows.orEmpty()
        val rows = songs.subList(start.coerceAtMost(songs.size), (start + rowsPerPage).coerceAtMost(songs.size))
        val hasNext = songs.size > start + rowsPerPage
        val hasPrevious = browse.page > 0
        val grouped = browse.mode != BrowseMode.SEARCH
        val total = state.songCount
        var pendingRepeat by remember { mutableStateOf<SongRow?>(null) }
        val adding = state.addingSongs
        var enterLast by remember(query) { mutableStateOf(false) }
        var restoreResultFocus by remember { mutableStateOf(false) }
        val turn: (Int) -> Unit = { step ->
            focus.pendingResultFocus = true
            enterLast = step < 0
            focus.songId = null
            onPage(step)
        }
        val selected = rows.indexOfFirst { it.id == focus.songId }.takeIf { it >= 0 } ?: if (enterLast) rows.lastIndex else 0
        rememberFocusOn(
            listOf(focusToken, browse, query, page == null, rows.isEmpty()),
            focus.list,
            enabled = active && page != null && pendingRepeat == null && (!keyboard || focus.pendingResultFocus || restoreResultFocus),
            onFocused = {
                focus.pendingResultFocus = false
                restoreResultFocus = false
            },
        )
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight)) {
            Row(
                Modifier.fillMaxWidth().height(headerHeight),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
            ) {
                Text(
                    title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (hasPrevious || hasNext) {
                    CapsuleButton("上一页", { turn(-1) }, enabled = hasPrevious && page != null, size = ButtonSize.Compact)
                    Text(
                        if (keyboard ||
                            grouped ||
                            total == 0
                        ) {
                            "${browse.page + 1}"
                        } else {
                            "${browse.page + 1} / ${(total + rowsPerPage - 1) / rowsPerPage}"
                        },
                        style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                    )
                    CapsuleButton("下一页", { turn(1) }, enabled = hasNext, size = ButtonSize.Compact)
                } else if (page != null) {
                    Text("${rows.size} 首", style = MaterialTheme.typography.bodyMedium, color = Palette.InkDim)
                }
                if (onClose != null) {
                    CapsuleButton(
                        "完成",
                        onClose,
                        Modifier.focusRequester(focus.home).onFocusChanged { if (it.isFocused) focus.pendingResultFocus = false },
                        size = ButtonSize.Compact,
                    )
                }
            }
            when {
                page == null ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CapsuleButton(
                            "正在加载…",
                            {},
                            Modifier.focusRequester(focus.list).onFocusChanged { if (it.isFocused) focus.pendingResultFocus = true },
                            enabled = false,
                        )
                    }
                page.error != null ->
                    Column(verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
                        Text(page.error, color = Palette.Danger)
                        CapsuleButton("重试", {
                            focus.pendingResultFocus = true
                            retry++
                        }, Modifier.focusRequester(focus.list))
                    }
                rows.isEmpty() -> {
                    val action =
                        when {
                            hasPrevious -> "返回上一页"
                            !query.isNullOrEmpty() -> "清空搜索"
                            keyboard -> "完成搜索"
                            grouped -> "返回分类"
                            else -> "管理数据源"
                        }
                    EmptyLibrary(state.scans, focus.list, action) { if (hasPrevious) turn(-1) else onEmpty() }
                }
                else ->
                    rows.forEachIndexed { index, song ->
                        val position = positions[song.id]
                        val selectedRow = index == selected
                        var focused by remember(song.id) { mutableStateOf(false) }
                        GlassSurface(
                            onClick = {
                                if (position != null) pendingRepeat = song else actions.enqueue(song) { pendingRepeat = song }
                            },
                            enabled = song.id !in adding,
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .then(if (selectedRow) Modifier.focusRequester(focus.list) else Modifier)
                                    .onFocusChanged {
                                        focused = it.isFocused
                                        if (focused) focus.songId = song.id
                                    }.focusProperties {
                                        left = focus.search
                                        right = if (keyboard) FocusRequester.Cancel else focus.preview
                                        if (index == 0 && !hasPrevious) up = if (keyboard) focus.home else FocusRequester.Default
                                        if (index == rows.lastIndex && !hasNext) down = if (keyboard) focus.home else focus.player
                                    }.onPreviewKeyEvent { event ->
                                        when {
                                            event.type != KeyEventType.KeyDown -> false
                                            index == 0 && event.key == Key.DirectionUp && hasPrevious -> {
                                                turn(-1)
                                                true
                                            }
                                            index == rows.lastIndex && event.key == Key.DirectionDown && hasNext -> {
                                                turn(1)
                                                true
                                            }
                                            else -> false
                                        }
                                    },
                        ) {
                            Row(
                                Modifier.fillMaxSize().padding(horizontal = UiTokens.CardPadding),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                            ) {
                                SongArt(song.id)
                                Box(
                                    Modifier.weight(1f),
                                ) { TrackText(song.title, "${song.artist ?: "未知歌手"} · ${song.format} · ${song.sourceName}") }
                                Text(
                                    formatDuration(song.durationMs),
                                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                                    color = Palette.InkDim,
                                )
                                Text(
                                    when {
                                        song.id in adding -> "点歌中…"
                                        position != null -> "✓ 第 $position 位"
                                        focused || isTouch -> "＋ 点歌"
                                        else -> "＋"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (position != null) Palette.Cyan else Palette.Ink,
                                )
                            }
                        }
                    }
            }
            if (rows.size in 1 until rowsPerPage) Spacer(Modifier.weight((rowsPerPage - rows.size).toFloat()))
        }
        pendingRepeat?.let { song ->
            val position = positions[song.id]
            ConfirmDialog(
                visible = true,
                title = "再点一次？",
                message = if (position != null) "《${song.title}》已经在第 $position 位。再次点歌会追加到队尾。" else "《${song.title}》的排位已变化，确认追加到队尾？",
                action = "再点一次",
                onDismissRequest = {
                    restoreResultFocus = true
                    pendingRepeat = null
                },
                destructive = false,
            ) {
                pendingRepeat = null
                restoreResultFocus = true
                actions.enqueue(song, null)
            }
        }
    }
}

@Composable
internal fun TrackText(
    title: String,
    detail: String,
    highlight: Boolean = false,
) {
    Column {
        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            detail,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (highlight) Palette.Cyan else Palette.InkDim,
        )
    }
}
