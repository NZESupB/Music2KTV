package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.SongRow
import com.music2ktv.engine.layout.GridLayout
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.Badge
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.EmptyHint
import com.music2ktv.ui.components.GlassPageHeader
import com.music2ktv.ui.components.TouchBackButton
import com.music2ktv.ui.components.formatDuration
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers
import kotlinx.coroutines.flow.Flow

private val KEY_ROWS = listOf("ABCDEF", "GHIJKL", "MNOPQR", "STUVWX", "YZ0123", "456789")

/**
 * 仅在 [active] 为 true 时收集 [Flow]，否则保持最后一次的值。
 * 页面常驻组合后 `WhileSubscribed` 无法靠离开组合停订阅，用它把收集绑到页面激活状态；
 * 值保存在 remember 的持有者中，重新激活继续收集 StateFlow 的最新值，扫描中的曲库更新不会丢。
 */
@Composable
private fun <T> Flow<T>.collectWhileActive(
    active: Boolean,
    initial: T,
): State<T> {
    val holder = remember { mutableStateOf(initial) }
    LaunchedEffect(this, active) {
        if (active) collect { holder.value = it }
    }
    return holder
}

/** 首字母、歌手及源内文件夹浏览；歌曲结果使用自适应多列网格并支持分页。 */
@Composable
fun PickerScreen(
    vm: MainViewModel,
    focusToken: Int,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    val parentActive = LocalPageActive.current
    val firstKey = rememberFocusOn(focusToken)
    val query by vm.query.collectWhileActive(parentActive, "")
    val results by vm.results.collectWhileActive(parentActive, emptyList())
    val queue by vm.queue.collectAsStateWithLifecycle()
    val songCount by vm.songCount.collectWhileActive(parentActive, 0)
    val browse by vm.browse.collectAsStateWithLifecycle()
    val artists by vm.artists.collectWhileActive(parentActive, emptyList())
    val folders by vm.folders.collectWhileActive(parentActive, emptyList())
    val groups = browse.mode != BrowseMode.SEARCH && browse.artist == null && browse.folder == null
    val inSubBrowse = browse.artist != null || browse.folder != null
    val handleBack: () -> Unit = {
        if (inSubBrowse) {
            if (!isTouch) runCatching { firstKey.requestFocus() }
            vm.browseMode(browse.mode)
        }
    }
    // 只在子浏览状态下激活返回处理，避免抢走其他页面的系统返回
    BackHandler(enabled = parentActive && inSubBrowse) { handleBack() }

    val imeOpen = isTouch && WindowInsets.ime.getBottom(LocalDensity.current) > 0

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compactSingleBar = isTouch && browse.mode == BrowseMode.SEARCH && maxWidth >= 560.dp
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (isTouch) 6.dp else UiTokens.sectionSpacing(false)),
        ) {
            if (compactSingleBar) {
                // 触屏搜索单行顶栏：返回 + 搜索框 + 模式标签合在一行，确保横屏弹出 IME 时网格首行仍可见
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 主页不提供显式退出按钮；只有进入歌手/文件夹子浏览时才显示返回分类
                    if (inSubBrowse) TouchBackButton(handleBack, label = "← 返回")
                    TouchSearchField(
                        query = query,
                        onQueryChange = vm::setQuery,
                        onClear = vm::clearQuery,
                        modifier = Modifier.weight(1f),
                    )
                    BrowseMode.entries.forEach { mode ->
                        CapsuleButton(
                            label = mode.label,
                            onClick = { vm.browseMode(mode) },
                            selected = browse.mode == mode,
                        )
                    }
                }
            } else {
                if (isTouch && browse.mode == BrowseMode.SEARCH) {
                    TouchSearchField(query, onQueryChange = vm::setQuery, onClear = vm::clearQuery)
                }
                GlassPageHeader(
                    title = "点歌",
                    onBack = if (inSubBrowse) handleBack else null,
                ) {
                    Text(
                        text = "已点 ${queue.size} 首",
                        style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                        maxLines = 1,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BrowseMode.entries.forEach { mode ->
                        CapsuleButton(
                            label = mode.label,
                            onClick = { vm.browseMode(mode) },
                            modifier = if (mode == BrowseMode.SEARCH) Modifier.focusRequester(firstKey) else Modifier,
                            selected = browse.mode == mode,
                        )
                    }
                    if (!isTouch && inSubBrowse) {
                        CapsuleButton("返回分类", { vm.browseMode(browse.mode) })
                    }
                }
            }

            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (browse.mode == BrowseMode.SEARCH && !isTouch) {
                    Column(Modifier.width(UiTokens.KeyboardWidth), verticalArrangement = Arrangement.spacedBy(UiTokens.KeyCapGap)) {
                        GlassPanel(
                            Modifier.fillMaxWidth().height(UiTokens.textFieldHeight(false)),
                            style = GlassStyles.Card,
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = query.ifEmpty { "输入歌名或歌手首字母" },
                                style = if (query.isEmpty()) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleMedium,
                                letterSpacing = if (query.isEmpty()) 0.sp else 3.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 12.dp),
                            )
                        }
                        KEY_ROWS.forEach { row ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.KeyCapGap),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                row.forEach { ch ->
                                    val m = Modifier.size(width = UiTokens.KeyCapWidth, height = UiTokens.KeyCapHeight)
                                    KeyCap(ch.toString(), m) { vm.typeKey(ch) }
                                }
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(UiTokens.KeyCapGap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            KeyCap("⌫ 删除", Modifier.weight(1f).height(UiTokens.KeyCapHeight), onClick = vm::deleteKey)
                            KeyCap("清空", Modifier.weight(1f).height(UiTokens.KeyCapHeight), onClick = vm::clearQuery)
                        }
                        Text("例：「城市晚风」输入 CSWF", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    Column(
                        Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(if (isTouch) 6.dp else UiTokens.SpacingTight),
                    ) {
                        if (!(isTouch && browse.mode == BrowseMode.SEARCH)) {
                            Text(
                                text =
                                    when {
                                        browse.artist != null -> "歌手：${browse.artist?.ifEmpty { "未知歌手" }}"
                                        browse.folder != null -> "${browse.folder?.sourceName} / ${browse.folder?.path?.ifEmpty { "根目录" }}"
                                        browse.mode == BrowseMode.ARTIST -> "选择歌手 · ${artists.size} 位"
                                        browse.mode == BrowseMode.FOLDER -> "选择文件夹 · ${folders.size} 个"
                                        else -> "首字母搜索"
                                    },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (songCount == 0) {
                            EmptyHint("曲库为空", "先到「数据源」添加并扫描歌曲", Modifier.weight(1f))
                        } else {
                            // 仅在分类列表与歌曲网格切换时轻淡入淡出，翻页不做整页重入动效；IME 打开时跳过动画保首行稳定
                            Crossfade(
                                targetState = groups,
                                animationSpec = MotionTokens.tweenSpec(160, MotionTokens.Decelerate, motionEnabled && !imeOpen),
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                label = "pickerSubBrowse",
                            ) { showingGroups ->
                                val branchActive = parentActive && showingGroups == groups
                                CompositionLocalProvider(LocalPageActive provides branchActive) {
                                    Box(Modifier.fillMaxSize().blockFocusWhen(!branchActive)) {
                                        if (showingGroups) {
                                            // 歌手和目录名（含长相对路径）在单列下更易辨识，不强制切窄网格
                                            LazyColumn(
                                                Modifier.fillMaxSize(),
                                                verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                                contentPadding = UiTokens.ListContentPadding,
                                            ) {
                                                if (browse.mode == BrowseMode.ARTIST) {
                                                    items(artists, key = { it.name }) { artist ->
                                                        BrowseRow(artist.name.ifEmpty { "未知歌手" }, "${artist.count} 首") {
                                                            if (!isTouch) runCatching { firstKey.requestFocus() }
                                                            vm.browseArtist(artist.name)
                                                        }
                                                    }
                                                } else {
                                                    items(folders, key = { "${it.sourceId}/${it.path}" }) { folder ->
                                                        BrowseRow(
                                                            "${folder.sourceName} / ${folder.path.ifEmpty { "根目录" }}",
                                                            "${folder.count} 首",
                                                        ) {
                                                            if (!isTouch) runCatching { firstKey.requestFocus() }
                                                            vm.browseFolder(folder)
                                                        }
                                                    }
                                                }
                                            }
                                        } else if (results.isEmpty()) {
                                            EmptyHint("本页没有歌曲", "减少搜索字母，或返回上一页", Modifier.fillMaxSize())
                                        } else {
                                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                                val gridPaddingDp = 6f
                                                val columns =
                                                    GridLayout.columnCount(
                                                        availableWidthDp = maxWidth.value,
                                                        minColumnWidthDp = 280f,
                                                        spacingDp = 8f,
                                                        horizontalPaddingDp = gridPaddingDp * 2f,
                                                    )
                                                LazyVerticalGrid(
                                                    columns = GridCells.Fixed(columns),
                                                    modifier = Modifier.fillMaxSize(),
                                                    verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                                    horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                                    contentPadding = UiTokens.ListContentPadding,
                                                ) {
                                                    items(results, key = { it.id }) { song ->
                                                        SongListRow(song) { vm.enqueue(song) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!groups && !imeOpen && songCount > 0) {
                            val hasPrev = browse.page > 0
                            val hasNext = results.size == MainViewModel.PAGE_SIZE
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CapsuleButton(
                                    label = "上一页",
                                    onClick = { vm.browsePage(-1) },
                                    enabled = hasPrev,
                                    size = ButtonSize.Compact,
                                )
                                Text(
                                    text = "第 ${browse.page + 1} 页",
                                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    modifier = Modifier.widthIn(min = 64.dp),
                                )
                                CapsuleButton(
                                    label = "下一页",
                                    onClick = { vm.browsePage(1) },
                                    enabled = hasNext,
                                    size = ButtonSize.Compact,
                                )
                            }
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
    modifier: Modifier = Modifier,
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
        modifier,
        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassPanel(
            Modifier
                .weight(1f)
                .height(UiTokens.textFieldHeight(true))
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            focusRequester.requestFocus()
                            keyboardController?.show()
                        },
                    )
                },
            style = GlassStyles.Card,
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
                                text = "输入歌名或歌手首字母（如 CSWF）",
                                style = MaterialTheme.typography.labelMedium,
                                color = Palette.InkDim.copy(alpha = 0.7f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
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
    val isTouch = LocalIsTouch.current
    GlassSurface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(UiTokens.listRowSingleHeight(isTouch)),
        style = GlassStyles.Card,
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(detail, style = MaterialTheme.typography.bodyMedium.tabularNumbers(), maxLines = 1, softWrap = false)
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
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.align(Alignment.Center),
        )
    }
}

@Composable
private fun SongListRow(
    song: SongRow,
    onClick: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    GlassSurface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(UiTokens.listRowDoubleHeight(isTouch)),
        style = GlassStyles.Card,
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(song.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "${song.artist ?: "未知歌手"} · ${song.sourceName}",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (song.hasLyrics) Badge("歌词", accent = true)
            Badge(song.format)
            Text(
                text = formatDuration(song.durationMs),
                style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                color = Palette.InkDim,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
