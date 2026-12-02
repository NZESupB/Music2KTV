package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.SongRow
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.Badge
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.EmptyHint
import com.music2ktv.ui.components.formatDuration
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.theme.Palette

private val KEY_ROWS = listOf("ABCDEF", "GHIJKL", "MNOPQR", "STUVWX", "YZ0123", "456789")

/** 首字母、歌手及源内文件夹浏览；所有歌曲列表支持分页。 */
@Composable
fun PickerScreen(
    vm: MainViewModel,
    focusToken: Int,
) {
    val isTouch = LocalIsTouch.current
    val firstKey = rememberFocusOn(focusToken)
    val query by vm.query.collectAsStateWithLifecycle()
    val results by vm.results.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val songCount by vm.songCount.collectAsStateWithLifecycle()
    val browse by vm.browse.collectAsStateWithLifecycle()
    val artists by vm.artists.collectAsStateWithLifecycle()
    val folders by vm.folders.collectAsStateWithLifecycle()
    val groups = browse.mode != BrowseMode.SEARCH && browse.artist == null && browse.folder == null
    BackHandler(browse.artist != null || browse.folder != null) {
        if (!isTouch) firstKey.requestFocus()
        vm.browseMode(browse.mode)
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (isTouch) 8.dp else 12.dp)) {
        // 触屏搜索框置顶，避免横屏打开输入法时被标题和模式行压缩到可视区域之外
        if (isTouch && browse.mode == BrowseMode.SEARCH) {
            TouchSearchField(query, onQueryChange = vm::setQuery, onClear = vm::clearQuery)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text("点歌", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            Text("已点 ${queue.size} 首", style = MaterialTheme.typography.labelMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BrowseMode.entries.forEach { mode ->
                CapsuleButton(
                    mode.label,
                    { vm.browseMode(mode) },
                    if (mode == BrowseMode.SEARCH) Modifier.focusRequester(firstKey) else Modifier,
                    selected = browse.mode == mode,
                )
            }
            if (!groups && browse.mode != BrowseMode.SEARCH) {
                CapsuleButton("返回分类", { vm.browseMode(browse.mode) })
            }
        }
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (browse.mode == BrowseMode.SEARCH && !isTouch) {
                Column(Modifier.width(236.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GlassPanel(Modifier.fillMaxWidth().height(40.dp), style = GlassStyles.Panel) {
                        Text(
                            query.ifEmpty { "输入歌名或歌手首字母" },
                            style = if (query.isEmpty()) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleMedium,
                            letterSpacing = if (query.isEmpty()) 0.sp else 3.sp,
                            modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 12.dp),
                        )
                    }
                    KEY_ROWS.forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { ch ->
                                val m = Modifier.size(width = 34.dp, height = 30.dp)
                                KeyCap(ch.toString(), m) { vm.typeKey(ch) }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        KeyCap("⌫ 删除", Modifier.weight(1f).height(30.dp), onClick = vm::deleteKey)
                        KeyCap("清空", Modifier.weight(1f).height(30.dp), onClick = vm::clearQuery)
                    }
                    Text("例：「城市晚风」输入 CSWF", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
                }
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!(isTouch && browse.mode == BrowseMode.SEARCH)) {
                        Text(
                            when {
                                browse.artist != null -> "歌手：${browse.artist?.ifEmpty { "未知歌手" }}"
                                browse.folder != null -> "${browse.folder?.sourceName} / ${browse.folder?.path?.ifEmpty { "根目录" }}"
                                browse.mode == BrowseMode.ARTIST -> "选择歌手 · ${artists.size} 位"
                                browse.mode == BrowseMode.FOLDER -> "选择文件夹 · ${folders.size} 个"
                                else -> "首字母搜索"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    when {
                        songCount == 0 -> EmptyHint("曲库为空", "先到「数据源」添加并扫描歌曲", Modifier.weight(1f))
                        groups ->
                            LazyColumn(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                contentPadding = PaddingValues(8.dp),
                            ) {
                                if (browse.mode == BrowseMode.ARTIST) {
                                    items(artists, key = { it.name }) { artist ->
                                        BrowseRow(artist.name.ifEmpty { "未知歌手" }, "${artist.count} 首") {
                                            if (!isTouch) firstKey.requestFocus()
                                            vm.browseArtist(artist.name)
                                        }
                                    }
                                } else {
                                    items(folders, key = { "${it.sourceId}/${it.path}" }) { folder ->
                                        BrowseRow("${folder.sourceName} / ${folder.path.ifEmpty { "根目录" }}", "${folder.count} 首") {
                                            if (!isTouch) firstKey.requestFocus()
                                            vm.browseFolder(folder)
                                        }
                                    }
                                }
                            }
                        results.isEmpty() -> EmptyHint("本页没有歌曲", "减少搜索字母，或返回上一页", Modifier.weight(1f))
                        else ->
                            LazyColumn(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                contentPadding = PaddingValues(8.dp),
                            ) {
                                items(results, key = { it.id }) { song -> SongListRow(song) { vm.enqueue(song) } }
                            }
                    }
                    if (!groups) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CapsuleButton("上一页", { vm.browsePage(-1) })
                            Text("第 ${browse.page + 1} 页", style = MaterialTheme.typography.bodyMedium)
                            CapsuleButton("下一页", { if (results.size == MainViewModel.PAGE_SIZE) vm.browsePage(1) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TouchSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    var field by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    LaunchedEffect(query) {
        if (field.text != query) {
            field = TextFieldValue(query, TextRange(query.length))
        }
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassPanel(
            Modifier
                .weight(1f)
                .height(44.dp)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            focusRequester.requestFocus()
                            keyboardController?.show()
                        },
                    )
                },
            style = GlassStyles.Panel,
        ) {
            BasicTextField(
                value = field,
                onValueChange = { next ->
                    val mapped =
                        MainViewModel.normalizeQueryWithSelection(
                            next.text,
                            next.selection.start,
                            next.selection.end,
                        )
                    field =
                        TextFieldValue(
                            text = mapped.text,
                            selection = TextRange(mapped.selectionStart, mapped.selectionEnd),
                            composition = null,
                        )
                    if (mapped.text != query) {
                        onQueryChange(mapped.text)
                    }
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleMedium.copy(color = Palette.Ink, letterSpacing = 2.sp),
                cursorBrush = SolidColor(Palette.Magenta),
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                    ),
                keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
                decorationBox = { innerTextField ->
                    Box(Modifier.fillMaxSize().padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                        if (field.text.isEmpty()) {
                            Text(
                                "输入歌名或歌手首字母（如 CSWF）",
                                style = MaterialTheme.typography.labelMedium,
                                color = Palette.InkDim.copy(alpha = 0.7f),
                            )
                        }
                        innerTextField()
                    }
                },
                modifier = Modifier.fillMaxSize().focusRequester(focusRequester),
            )
        }
        if (field.text.isNotEmpty()) {
            CapsuleButton("清空", onClick = onClear)
        }
    }
}

@Composable
private fun BrowseRow(
    label: String,
    detail: String,
    onClick: () -> Unit,
) {
    GlassSurface(onClick = onClick, modifier = Modifier.fillMaxWidth().height(46.dp)) {
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f))
            Text(detail, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun KeyCap(
    label: String,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    GlassSurface(onClick = onClick, modifier = modifier, style = GlassStyles.Key) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.align(Alignment.Center))
    }
}

@Composable
private fun SongListRow(
    song: SongRow,
    onClick: () -> Unit,
) {
    GlassSurface(onClick = onClick, modifier = Modifier.fillMaxWidth().height(46.dp)) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(song.title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text("${song.artist ?: "未知歌手"} · ${song.sourceName}", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
            if (song.hasLyrics) Badge("歌词", accent = true)
            Badge(song.format)
            Text(formatDuration(song.durationMs), style = MaterialTheme.typography.labelMedium, color = Palette.InkDim)
        }
    }
}
