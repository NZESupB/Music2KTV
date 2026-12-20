package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.focusGroup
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.R
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongRow
import com.music2ktv.data.lan.LanState
import com.music2ktv.data.library.ScanState
import com.music2ktv.ui.AppScreen
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.BrowseSelection
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.ToastMessage
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.GlassModalOverlay
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.SongArt
import com.music2ktv.ui.components.ToastHost
import com.music2ktv.ui.components.formatDuration
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** 离页时保留最后一帧，停止订阅。重新激活时也遵守 Activity 的生命周期。 */
@Composable
internal fun <T> Flow<T>.collectWhileActive(
    active: Boolean,
    initialValue: T,
): State<T> = (if (active) this else emptyFlow()).collectAsStateWithLifecycle(initialValue = initialValue)

internal class TvPickerFocus {
    val home = FocusRequester()
    val queue = FocusRequester()
    val search = FocusRequester()
    val list = FocusRequester()
    val preview = FocusRequester()
    val phone = FocusRequester()
    val player = FocusRequester()
    var songId by mutableStateOf<Long?>(null)
    var groupIndex by mutableIntStateOf(0)
    var searchOpen by mutableStateOf(false)
    var pendingResultFocus = false
}

@Composable
internal fun TvHeader(
    current: AppScreen,
    queueSize: Int,
    hasUpdate: Boolean,
    focus: TvPickerFocus,
    toast: ToastMessage?,
    navigate: (AppScreen) -> Unit,
) {
    val isTouch = LocalIsTouch.current
    var more by remember { mutableStateOf(false) }
    val picker = current == AppScreen.PICKER
    Row(
        Modifier.fillMaxWidth().height(UiTokens.pageHeaderMinHeight(isTouch)),
        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(R.mipmap.ic_launcher_foreground), null, Modifier.size(36.dp))
        Text("Music2KTV", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (!picker || !focus.searchOpen) ToastHost(toast)
        }
        CapsuleButton(
            "点歌",
            { navigate(AppScreen.PICKER) },
            Modifier.focusRequester(focus.home).focusProperties { if (picker) down = focus.list },
            selected = picker,
        )
        CapsuleButton(
            "已点 $queueSize",
            { navigate(AppScreen.QUEUE) },
            Modifier.focusRequester(focus.queue).focusProperties { if (picker) down = focus.preview },
            selected = current == AppScreen.QUEUE,
        )
        CapsuleButton(if (hasUpdate) "更多  •" else "更多", { more = true }, selected = !picker && current != AppScreen.QUEUE)
    }
    if (more) {
        GlassModalOverlay(true, { more = false }, maxWidth = 340.dp) {
            Text("更多功能", style = MaterialTheme.typography.titleLarge)
            val first = rememberFocusOn(Unit)
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch)),
            ) {
                listOf(AppScreen.PHONE, AppScreen.SOURCES, AppScreen.MICROPHONE, AppScreen.SETTINGS).forEach { item ->
                    CapsuleButton(
                        if (hasUpdate && item == AppScreen.SETTINGS) "设置 · 有新版本" else item.label,
                        {
                            more = false
                            navigate(item)
                        },
                        Modifier.fillMaxWidth().then(if (!isTouch && item == AppScreen.PHONE) Modifier.focusRequester(first) else Modifier),
                        selected = item == current,
                    )
                }
                CapsuleButton("返回", { more = false }, Modifier.fillMaxWidth())
            }
        }
    }
}

private const val ROWS = 5

@Composable
internal fun TvPickerScreen(
    vm: MainViewModel,
    focusToken: Int,
    focus: TvPickerFocus,
    queue: List<QueueRow>,
    currentId: Long?,
    navigate: (AppScreen) -> Unit,
) {
    val active = LocalPageActive.current
    val isTouch = LocalIsTouch.current
    val browse by vm.browse.collectAsStateWithLifecycle()
    val inGroup = browse.artist != null || browse.folder != null
    val groups = browse.mode != BrowseMode.SEARCH && !inGroup
    var pairing by remember { mutableStateOf(false) }
    val positions = remember(queue) { buildMap { queue.forEachIndexed { index, item -> putIfAbsent(item.songId, index + 1) } } }
    val choose: (BrowseMode) -> Unit = { mode ->
        if (mode != browse.mode) focus.groupIndex = 0
        focus.songId = null
        vm.browseMode(mode)
    }
    BackHandler(enabled = active && browse.mode != BrowseMode.SEARCH) {
        choose(if (inGroup) browse.mode else BrowseMode.SEARCH)
    }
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
                    CategoryRows(vm, browse.mode, focus, focusToken) { navigate(AppScreen.SOURCES) }
                } else {
                    val title =
                        browse.artist?.let { "歌手：${it.ifBlank { "未知歌手" }}" }
                            ?: browse.folder?.let { "${it.sourceName} / ${it.path.ifEmpty { "根目录" }}" } ?: "全部歌曲"
                    TvSongPage(
                        vm,
                        browse,
                        title,
                        positions,
                        focus,
                        focusToken,
                        onPage = vm::browsePage,
                        onEmpty = { if (inGroup) choose(browse.mode) else navigate(AppScreen.SOURCES) },
                    )
                }
            }
            Column(
                Modifier.width(rightWidth),
                verticalArrangement = Arrangement.spacedBy(if (compactHeight) 8.dp else UiTokens.sectionSpacing(false)),
            ) {
                val pending = remember(queue, currentId) { queue.filterNot { it.queueId == currentId } }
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
                val lan by vm.lan.state.collectWhileActive(active, LanState())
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
                        Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = if (compactHeight) 8.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (compactHeight) 10.dp else 12.dp),
                    ) {
                        val qrSize = if (compactHeight) 52.dp else 68.dp
                        if (url != null) {
                            PairingQr(url, Modifier.size(qrSize))
                        } else {
                            Box(Modifier.size(qrSize), contentAlignment = Alignment.Center) { PhoneSymbol() }
                        }
                        val hint =
                            when {
                                url != null -> if (isTouch) "点按放大\n连接同一网络" else "按 OK 放大\n连接同一网络"
                                lan.error != null -> if (isTouch) "启动失败\n点按查看" else "启动失败\n按 OK 查看"
                                lan.starting -> "正在启动…"
                                lan.running -> "等待网络连接"
                                else -> if (isTouch) "点按开启\n服务未开启" else "按 OK 开启\n服务未开启"
                            }
                        Column {
                            Text("手机点歌", style = MaterialTheme.typography.titleMedium)
                            Text(hint, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
    if (focus.searchOpen && active) SearchSheet(vm, positions) { focus.searchOpen = false }
    if (pairing && active) {
        PairingSheet(vm, { pairing = false }) {
            pairing = false
            navigate(AppScreen.PHONE)
        }
    }
}

@Composable
private fun CategoryRows(
    vm: MainViewModel,
    mode: BrowseMode,
    focus: TvPickerFocus,
    focusToken: Int,
    onEmpty: () -> Unit,
) {
    val active = LocalPageActive.current
    val isTouch = LocalIsTouch.current
    val byArtist = mode == BrowseMode.ARTIST
    val artists by vm.artists.collectWhileActive(active && byArtist, emptyList())
    val folders by vm.folders.collectWhileActive(active && !byArtist, emptyList())
    val count = if (byArtist) artists.size else folders.size
    val selected = focus.groupIndex.coerceIn(0, (count - 1).coerceAtLeast(0))
    rememberFocusOn(Triple(focusToken, mode, count == 0), focus.list)
    Column {
        Text(if (byArtist) "选择歌手 · $count 位" else "选择文件夹 · $count 个", style = MaterialTheme.typography.titleLarge)
        if (count == 0) {
            EmptyLibrary(vm, focus.list, "管理数据源", onEmpty)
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
                                if (byArtist) vm.browseArtist(artists[index].name) else vm.browseFolder(folders[index])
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
private fun EmptyLibrary(
    vm: MainViewModel,
    focus: FocusRequester,
    action: String,
    onClick: () -> Unit,
) {
    val scans by vm.scans.collectWhileActive(LocalPageActive.current, emptyMap())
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

private data class SongPage(
    val rows: List<SongRow> = emptyList(),
    val error: String? = null,
)

@Composable
private fun TvSongPage(
    vm: MainViewModel,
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
        val rowsPerPage =
            ((maxHeight - headerHeight) / (minRowHeight + UiTokens.SpacingTight))
                .toInt()
                .coerceIn(3, ROWS)
        val offset = browse.page * rowsPerPage
        val batch = browse.copy(page = offset / MainViewModel.PAGE_SIZE)
        val start = offset % MainViewModel.PAGE_SIZE
        val page =
            key(batch, query, retry) {
                val source =
                    remember {
                        vm
                            .tvSongs(query.orEmpty(), batch)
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
        val total by vm.songCount.collectWhileActive(active && !keyboard && !grouped, 0)
        var pendingRepeat by remember { mutableStateOf<SongRow?>(null) }
        val adding by vm.addingSongs.collectAsStateWithLifecycle()
        var enterLast by remember(query) { mutableStateOf(false) }
        val turn: (Int) -> Unit = { step ->
            focus.pendingResultFocus = true
            enterLast = step < 0
            focus.songId = null
            onPage(step)
        }
        val selected = rows.indexOfFirst { it.id == focus.songId }.takeIf { it >= 0 } ?: if (enterLast) rows.lastIndex else 0
        val window = LocalWindowInfo.current
        LaunchedEffect(focusToken, browse, query, page == null, rows.isEmpty(), active, isTouch) {
            if (!isTouch && active && page != null && (!keyboard || focus.pendingResultFocus)) {
                snapshotFlow { window.isWindowFocused }.first { it }
                withFrameNanos { }
                if (!keyboard || focus.pendingResultFocus) focus.list.requestFocus()
                focus.pendingResultFocus = false
            }
        }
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
                    EmptyLibrary(vm, focus.list, action) { if (hasPrevious) turn(-1) else onEmpty() }
                }
                else ->
                    rows.forEachIndexed { index, song ->
                        val position = positions[song.id]
                        val selectedRow = index == selected
                        var focused by remember(song.id) { mutableStateOf(false) }
                        GlassSurface(
                            onClick = {
                                if (position != null) {
                                    pendingRepeat = song
                                } else {
                                    vm.enqueue(song) { pendingRepeat = song }
                                }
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
                                Box(Modifier.weight(1f)) {
                                    TrackText(song.title, "${song.artist ?: "未知歌手"} · ${song.format} · ${song.sourceName}")
                                }
                                Text(
                                    formatDuration(song.durationMs),
                                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                                    color = Palette.InkDim,
                                )
                                val action =
                                    when {
                                        song.id in adding -> "点歌中…"
                                        position != null -> "✓ 第 $position 位"
                                        focused || isTouch -> "＋ 点歌"
                                        else -> "＋"
                                    }
                                Text(
                                    action,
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
                onDismissRequest = { pendingRepeat = null },
                destructive = false,
            ) {
                pendingRepeat = null
                vm.enqueue(song)
            }
        }
    }
}

@Composable
private fun TrackText(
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

@Composable
private fun SearchSheet(
    vm: MainViewModel,
    positions: Map<Long, Int>,
    onDismiss: () -> Unit,
) {
    GlassModalOverlay(true, onDismiss, maxWidth = 812.dp) {
        val isTouch = LocalIsTouch.current
        val focus = remember { TvPickerFocus() }
        var query by remember { mutableStateOf("") }
        var page by remember { mutableIntStateOf(0) }
        var letter by remember { mutableStateOf('A') }
        val edit: (String) -> Unit = {
            focus.pendingResultFocus = false
            query = it
            page = 0
            focus.songId = null
        }
        rememberFocusOn(Unit, focus.search)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val defaultHeight = 356.dp + UiTokens.buttonRegularHeight(false)
            val sheetHeight = maxHeight.coerceAtMost(defaultHeight)
            val compactHeight = sheetHeight < defaultHeight
            val compactWidth = maxWidth < 720.dp
            val keyGap = if (compactHeight) 4.dp else UiTokens.KeyCapGap
            val keyWidth = if (compactWidth) 30.dp else UiTokens.KeyCapWidth
            val keyboardWidth = if (!compactWidth && !compactHeight) UiTokens.KeyboardWidth else keyWidth * 6 + keyGap * 5
            val fieldHeight = if (compactHeight) 36.dp else UiTokens.textFieldHeight(false)
            val actionHeight = UiTokens.buttonCompactHeight(isTouch)
            val keyHeight =
                if (compactHeight) {
                    ((sheetHeight - fieldHeight - actionHeight - 16.dp - keyGap * 8) / 6).coerceIn(22.dp, UiTokens.KeyCapHeight)
                } else {
                    UiTokens.KeyCapHeight
                }
            Row(
                Modifier.fillMaxWidth().height(sheetHeight),
                horizontalArrangement = Arrangement.spacedBy(if (compactWidth) 16.dp else 28.dp),
            ) {
                Column(
                    Modifier.width(keyboardWidth).onFocusChanged { if (it.hasFocus) focus.pendingResultFocus = false }.focusGroup(),
                    verticalArrangement = Arrangement.spacedBy(keyGap),
                ) {
                    GlassPanel(
                        Modifier.fillMaxWidth().height(fieldHeight),
                        style = GlassStyles.Card,
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            query.ifEmpty { "输入歌名或歌手首字母" },
                            Modifier.padding(horizontal = 12.dp),
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                        )
                    }
                    "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".chunked(6).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(keyGap)) {
                            row.forEach { char ->
                                GlassSurface(
                                    onClick = { edit(query + char) },
                                    style = GlassStyles.Key,
                                    enabled = query.length < MainViewModel.MAX_QUERY,
                                    modifier =
                                        Modifier
                                            .size(keyWidth, keyHeight)
                                            .then(if (char == letter) Modifier.focusRequester(focus.search) else Modifier)
                                            .onFocusChanged { if (it.isFocused) letter = char }
                                            .focusProperties {
                                                if (char == row.last()) right = focus.list
                                                if (char == row.first()) left = FocusRequester.Cancel
                                            },
                                ) {
                                    Text(
                                        char.toString(),
                                        Modifier.align(Alignment.Center),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(keyGap)) {
                        CapsuleButton(
                            "退格",
                            { edit(query.dropLast(1)) },
                            Modifier.weight(1f),
                            enabled = query.isNotEmpty(),
                            size = ButtonSize.Compact,
                        )
                        CapsuleButton(
                            "清空",
                            { edit("") },
                            Modifier.weight(1f).focusProperties { right = focus.list },
                            enabled = query.isNotEmpty(),
                            size = ButtonSize.Compact,
                        )
                    }
                    val toast by vm.toast.collectAsStateWithLifecycle()
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                        if (toast == null) {
                            Text("例：「城市晚风」输入 CSWF", style = MaterialTheme.typography.labelMedium)
                        }
                        ToastHost(toast)
                    }
                }
                TvSongPage(
                    vm,
                    BrowseSelection(page = page),
                    "搜索结果",
                    positions,
                    focus,
                    0,
                    onPage = { page += it },
                    onEmpty = {
                        if (query.isEmpty()) {
                            onDismiss()
                        } else {
                            if (!isTouch) focus.search.requestFocus()
                            edit("")
                        }
                    },
                    query = query,
                    onClose = onDismiss,
                )
            }
        }
    }
}
