package com.music2ktv.ui.sources

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.library.ScanResult
import com.music2ktv.data.library.ScanState
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.Badge
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.EmptyHint
import com.music2ktv.ui.components.GlassPageHeader
import com.music2ktv.ui.components.LocalModalInteractive
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.formatDateTime
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens

internal val SourceType.label get() =
    when (this) {
        SourceType.LOCAL -> "本地"
        SourceType.WEBDAV -> "WebDAV"
        SourceType.SMB -> "SMB"
    }

@Composable
internal fun SourceListSection(
    state: SourcesUiState,
    actions: SourcesActions,
    focusKey: Any,
    onBack: () -> Unit,
    onOpenForm: (SourceInfo?) -> Unit,
) {
    val isTouch = LocalIsTouch.current
    var deleting by remember { mutableStateOf<SourceInfo?>(null) }
    var initialFocusRequested by remember(focusKey) { mutableStateOf(false) }
    val addButton = rememberFocusOn(focusKey, enabled = !initialFocusRequested, onFocused = { initialFocusRequested = true })
    var pendingFocusDelete by remember { mutableStateOf<Pair<Long?, Long?>?>(null) }
    val sourceIds = remember(state.sources) { state.sources.map { it.id } }
    val deleteFocus = remember(sourceIds) { sourceIds.associateWith { FocusRequester() } }
    val modalInteractive = LocalModalInteractive.current
    val pageActive = LocalPageActive.current
    val listState = rememberLazyListState()
    LaunchedEffect(sourceIds, modalInteractive, pageActive, pendingFocusDelete) {
        val pending = pendingFocusDelete ?: return@LaunchedEffect
        if (pending.first in sourceIds || !modalInteractive || !pageActive || isTouch) return@LaunchedEffect
        sourceIds.indexOf(pending.second).takeIf { it >= 0 }?.let { listState.scrollToItem(it) }
        withFrameNanos { }
        val target = pending.second
        if (target == null) {
            runCatching { addButton.requestFocus() }
        } else {
            runCatching { deleteFocus[target]?.requestFocus() ?: addButton.requestFocus() }
        }
        pendingFocusDelete = null
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch))) {
        GlassPageHeader(title = "数据源", onBack = onBack) {
            CapsuleButton(
                label = "+ 添加数据源",
                onClick = { onOpenForm(null) },
                modifier = Modifier.focusRequester(addButton),
                tone = ButtonTone.Accent,
            )
        }
        if (state.sources.isEmpty()) {
            EmptyHint("还没有数据源", "支持 U 盘/本地存储、WebDAV（坚果云、Alist、群晖等）与 SMB 局域网共享", Modifier.fillMaxSize())
        } else {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                contentPadding = UiTokens.ListContentPadding,
            ) {
                items(state.sources, key = { it.id }) { source ->
                    SourceRow(
                        source = source,
                        scan = state.scans[source.id],
                        onEdit = { onOpenForm(source) },
                        onScan = { actions.onScan(source.id) },
                        onDelete = { deleting = source },
                        deleteFocus = deleteFocus.getValue(source.id),
                    )
                }
            }
        }
    }
    deleting?.let { source ->
        ConfirmDialog(
            visible = true,
            title = "删除数据源？",
            message = "将删除“${source.name}”及其扫描记录，歌曲文件不会被删除。",
            action = "删除",
            onDismissRequest = {
                if (!isTouch) pendingFocusDelete = null to source.id
                deleting = null
            },
        ) {
            deleting = null
            if (!isTouch) {
                val index = state.sources.indexOfFirst { it.id == source.id }
                val neighbor =
                    state.sources.getOrNull(if (index in 0 until state.sources.lastIndex) index + 1 else index - 1)?.id
                pendingFocusDelete = source.id to neighbor
            }
            actions.onDelete(source)
        }
    }
}

@Composable
private fun SourceRow(
    source: SourceInfo,
    scan: ScanState?,
    onEdit: () -> Unit,
    onScan: () -> Unit,
    onDelete: () -> Unit,
    deleteFocus: FocusRequester,
) {
    val isTouch = LocalIsTouch.current
    GlassPanel(Modifier.fillMaxWidth().height(UiTokens.listRowTripleHeight(isTouch)), style = GlassStyles.Card) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
        ) {
            Badge(source.type.label, accent = true)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(source.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(source.address, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val (status, level) = statusLine(source, scan)
                val color =
                    when (level) {
                        StatusLevel.OK -> Palette.Cyan
                        StatusLevel.WARN -> Palette.Amber
                        StatusLevel.ERROR -> Palette.Danger
                    }
                Text(status, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            CapsuleButton("编辑", onClick = onEdit, size = ButtonSize.Compact)
            val running = scan is ScanState.Running
            CapsuleButton(
                label = if (running) "扫描中…" else "重新扫描",
                onClick = { if (!running) onScan() },
                modifier = Modifier.widthIn(min = if (isTouch) 92.dp else 84.dp),
                enabled = !running,
                size = ButtonSize.Compact,
            )
            CapsuleButton(
                label = "删除",
                onClick = onDelete,
                modifier = Modifier.widthIn(min = if (isTouch) 88.dp else 80.dp).focusRequester(deleteFocus),
                size = ButtonSize.Compact,
                tone = ButtonTone.Default,
            )
        }
    }
}

private enum class StatusLevel { OK, WARN, ERROR }

private fun statusLine(
    source: SourceInfo,
    scan: ScanState?,
): Pair<String, StatusLevel> =
    when (scan) {
        is ScanState.Running -> "正在扫描… 已检查 ${scan.progress?.scannedFiles ?: 0} 首" to StatusLevel.OK
        is ScanState.Failed -> "扫描失败：${scan.message}" to StatusLevel.ERROR
        is ScanState.Done -> {
            val result = scan.result
            val level = if (result.failedFiles > 0 || result.failedDirs.isNotEmpty()) StatusLevel.WARN else StatusLevel.OK
            "${source.songCount} 首 · ${summary(result)}" to level
        }
        null -> {
            val error = source.lastScanError
            val at = source.lastScanAt
            when {
                error != null -> "${source.songCount} 首 · 上次扫描失败：$error" to StatusLevel.ERROR
                at != null -> "${source.songCount} 首 · 上次扫描 ${formatDateTime(at)}" to StatusLevel.OK
                else -> "${source.songCount} 首 · 尚未扫描" to StatusLevel.OK
            }
        }
    }

private fun summary(result: ScanResult): String =
    buildList {
        add("新增 ${result.added}")
        if (result.updated > 0) add("更新 ${result.updated}")
        if (result.removed > 0) add("移除 ${result.removed}")
        if (result.failedFiles > 0) add("${result.failedFiles} 个文件读取失败")
        if (result.failedDirs.isNotEmpty()) add("${result.failedDirs.size} 个位置无法访问")
    }.joinToString(" · ")
