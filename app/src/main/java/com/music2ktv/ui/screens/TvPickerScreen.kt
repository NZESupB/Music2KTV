package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongRow
import com.music2ktv.data.db.SourceType
import com.music2ktv.ui.AppScreen
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.SongArt
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.phone.PairingSheet
import com.music2ktv.ui.phone.PhoneActions
import com.music2ktv.ui.phone.PhoneSymbol
import com.music2ktv.ui.phone.PhoneUiState
import com.music2ktv.ui.phone.describeUi
import com.music2ktv.ui.picker.CategoryRows
import com.music2ktv.ui.picker.PickerActions
import com.music2ktv.ui.picker.PickerUiState
import com.music2ktv.ui.picker.SearchSheet
import com.music2ktv.ui.picker.TrackText
import com.music2ktv.ui.picker.TvSongPage
import com.music2ktv.ui.shell.TvPickerFocus
import com.music2ktv.ui.theme.Music2KtvTheme
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import kotlinx.coroutines.flow.flowOf

@Composable
internal fun TvPickerScreen(
    state: PickerUiState,
    actions: PickerActions,
    focusToken: Int,
    focus: TvPickerFocus,
    navigate: (AppScreen) -> Unit,
) {
    val active = LocalPageActive.current
    val isTouch = LocalIsTouch.current
    val browse = state.browse
    val queue = state.queue
    val inGroup = browse.artist != null || browse.folder != null
    val groups = browse.mode != BrowseMode.SEARCH && !inGroup
    var pairing by remember { mutableStateOf(false) }
    val positions = remember(queue) { buildMap { queue.forEachIndexed { index, item -> putIfAbsent(item.songId, index + 1) } } }
    val choose: (BrowseMode) -> Unit = { mode ->
        if (mode != browse.mode) focus.groupIndex = 0
        focus.songId = null
        actions.browseMode(mode)
    }
    BackHandler(enabled = active && browse.mode != BrowseMode.SEARCH) { choose(if (inGroup) browse.mode else BrowseMode.SEARCH) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compactWidth = maxWidth < 760.dp
        val compactHeight = maxHeight < 320.dp
        val sideGap = if (compactWidth) 12.dp else 24.dp
        val leftWidth = if (compactWidth) 128.dp else 160.dp
        val rightWidth = if (compactWidth) 176.dp else 211.dp
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(sideGap)) {
            Column(
                Modifier.width(leftWidth).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(if (compactHeight) 6.dp else UiTokens.SpacingTight),
            ) {
                CapsuleButton(
                    "首字母搜索",
                    { focus.searchOpen = true },
                    Modifier.fillMaxWidth().focusRequester(focus.search).focusProperties {
                        right = focus.list
                        up = focus.home
                    },
                )
                BrowseMode.entries.forEach { mode ->
                    val selected = browse.mode == mode
                    GlassSurface(
                        onClick = {
                            choose(mode)
                            if (!isTouch && selected && !inGroup && browse.page == 0) focus.list.requestFocus()
                        },
                        style = GlassStyles.Capsule,
                        selected = selected,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(if (compactHeight) 38.dp else 42.dp)
                                .focusProperties {
                                    right = focus.list
                                    if (mode == BrowseMode.FOLDER) down = focus.player
                                },
                    ) {
                        Row(Modifier.align(Alignment.CenterStart).padding(start = UiTokens.CardPadding)) {
                            Text(if (selected) "▎ " else "    ", color = MaterialTheme.colorScheme.primary)
                            Text(if (mode == BrowseMode.SEARCH) "全部歌曲" else mode.label, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                if (!compactHeight) Spacer(Modifier.height(UiTokens.SpacingStandard))
                Text(
                    if (isTouch) "点按点歌\n当前演唱不会中断" else "按 OK 点歌\n当前演唱不会中断",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.InkDim,
                    modifier = Modifier.padding(start = UiTokens.CardPadding),
                )
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (groups) {
                    CategoryRows(state, actions, browse.mode, focus, focusToken) { navigate(AppScreen.SOURCES) }
                } else {
                    val title =
                        browse.artist?.let { "歌手：${it.ifBlank { "未知歌手" }}" }
                            ?: browse.folder?.let { "${it.sourceName} / ${it.path.ifEmpty { "根目录" }}" } ?: "全部歌曲"
                    TvSongPage(
                        state,
                        actions,
                        browse,
                        title,
                        positions,
                        focus,
                        focusToken,
                        onPage = actions.browsePage,
                        onEmpty = { if (inGroup) choose(browse.mode) else navigate(AppScreen.SOURCES) },
                    )
                }
            }
            Column(
                Modifier.width(rightWidth),
                verticalArrangement = Arrangement.spacedBy(if (compactHeight) 8.dp else UiTokens.sectionSpacing(false)),
            ) {
                val pending = remember(queue, state.currentId) { queue.filterNot { it.queueId == state.currentId } }
                GlassPanel(Modifier.fillMaxWidth().weight(1f)) {
                    Column(
                        Modifier.fillMaxSize().padding(if (compactHeight) UiTokens.CardPadding else UiTokens.SheetPadding),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("待唱", style = MaterialTheme.typography.titleMedium)
                            Text("${pending.size} 首", style = MaterialTheme.typography.bodyMedium, color = Palette.InkDim)
                        }
                        if (pending.isEmpty()) Text("暂无待唱歌曲", style = MaterialTheme.typography.bodyMedium, color = Palette.InkDim)
                        pending.take(if (compactHeight) 1 else 2).forEachIndexed { index, item ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                            ) {
                                SongArt(item.songId, if (compactHeight) 32.dp else 36.dp)
                                val requester = item.singer?.let { "$it 点" } ?: item.artist.orEmpty()
                                TrackText(item.title, if (index == 0) "下一首 · $requester" else requester, highlight = index == 0)
                            }
                        }
                        CapsuleButton(
                            "查看已点  ›",
                            { navigate(AppScreen.QUEUE) },
                            Modifier.fillMaxWidth().focusRequester(focus.preview).focusProperties {
                                left = focus.list
                                down = focus.phone
                                up = focus.queue
                            },
                            size = if (compactHeight) ButtonSize.Compact else ButtonSize.Regular,
                        )
                    }
                }
                val lan = state.lan
                val url = lan.urls.firstOrNull()?.takeIf { lan.running }
                GlassSurface(
                    onClick = { pairing = true },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(if (compactHeight) 82.dp else 95.dp)
                            .focusRequester(focus.phone)
                            .focusProperties {
                                left = focus.list
                                up = focus.preview
                                down = focus.player
                            },
                    style = GlassStyles.Panel,
                ) {
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = if (compactHeight) 8.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (compactHeight) 10.dp else 12.dp),
                    ) {
                        val qrSize = if (compactHeight) 52.dp else 68.dp
                        if (url !=
                            null
                        ) {
                            PairingQr(url, Modifier.size(qrSize))
                        } else {
                            Box(Modifier.size(qrSize), contentAlignment = Alignment.Center) { PhoneSymbol() }
                        }
                        Column {
                            Text("手机点歌", style = MaterialTheme.typography.titleMedium)
                            Text(lan.describeUi(isTouch, state.lanAutoStart).compactHint, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
    if (focus.searchOpen && active) SearchSheet(state, actions, positions) { focus.searchOpen = false }
    if (pairing && active) {
        PairingSheet(PhoneUiState(state.lan, state.lanAutoStart), PhoneActions(start = actions.startLan), { pairing = false }) {
            pairing = false
            navigate(AppScreen.PHONE)
        }
    }
}

@Preview(widthDp = 960, heightDp = 540)
@Composable
private fun TvPickerScreenPreview() {
    val songs =
        listOf(
            SongRow(1, "城市晚风", "示例歌手", 215_000, "FLAC", true, "本地曲库", SourceType.LOCAL),
            SongRow(2, "星光", "示例歌手", 186_000, "MP3", true, "本地曲库", SourceType.LOCAL),
        )
    Music2KtvTheme {
        TvPickerScreen(
            PickerUiState(queue = listOf(QueueRow(1, 1, "城市晚风", "示例歌手", 215_000, null)), songCount = songs.size),
            PickerActions(songs = { _, _ -> flowOf(songs) }),
            0,
            remember { TvPickerFocus() },
            {},
        )
    }
}
