package com.music2ktv.ui.picker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.library.ScanState
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.shell.TvPickerFocus
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun CategoryRows(
    state: PickerUiState,
    actions: PickerActions,
    mode: BrowseMode,
    focus: TvPickerFocus,
    focusToken: Int,
    onEmpty: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val byArtist = mode == BrowseMode.ARTIST
    val artists = state.artists
    val folders = state.folders
    val count = if (byArtist) artists.size else folders.size
    val selected = focus.groupIndex.coerceIn(0, (count - 1).coerceAtLeast(0))
    rememberFocusOn(Triple(focusToken, mode, count == 0), focus.list)
    Column {
        Text(if (byArtist) "选择歌手 · $count 位" else "选择文件夹 · $count 个", style = MaterialTheme.typography.titleLarge)
        if (count == 0) {
            EmptyLibrary(state.scans, focus.list, "管理数据源", onEmpty)
        } else {
            key(mode) {
                LazyColumn(
                    state = rememberLazyListState(selected),
                    contentPadding = UiTokens.ListContentPadding,
                    verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                ) {
                    items(count) { index ->
                        val label =
                            if (byArtist) {
                                artists[index].name.ifEmpty { "未知歌手" }
                            } else {
                                folders[index].let {
                                    "${it.sourceName} / ${it.path.ifEmpty { "根目录" }}"
                                }
                            }
                        val total = if (byArtist) artists[index].count else folders[index].count
                        GlassSurface(
                            onClick = {
                                if (!isTouch) focus.search.requestFocus()
                                if (byArtist) actions.browseArtist(artists[index].name) else actions.browseFolder(folders[index])
                            },
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(UiTokens.listRowSingleHeight(isTouch))
                                    .then(if (index == selected) Modifier.focusRequester(focus.list) else Modifier)
                                    .onFocusChanged { if (it.isFocused) focus.groupIndex = index }
                                    .focusProperties {
                                        left = focus.search
                                        right = focus.preview
                                        if (index == 0) up = focus.home
                                    },
                        ) {
                            Row(
                                Modifier.fillMaxSize().padding(horizontal = UiTokens.CardPadding),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    label,
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text("$total 首", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun EmptyLibrary(
    scans: Map<Long, ScanState>,
    focus: FocusRequester,
    action: String,
    onClick: () -> Unit,
) {
    val failure = scans.values.filterIsInstance<ScanState.Failed>().firstOrNull()
    val scanning = scans.values.any { it is ScanState.Running }
    GlassPanel(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(UiTokens.SheetPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
        ) {
            Text(
                when {
                    scanning -> "正在扫描曲库…"
                    failure != null -> "扫描失败 · ${failure.message}"
                    action == "管理数据源" -> "曲库为空，添加数据源后即可点歌"
                    else -> "没有匹配的歌曲"
                },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            CapsuleButton(action, onClick, Modifier.focusRequester(focus), tone = ButtonTone.Accent)
        }
    }
}
