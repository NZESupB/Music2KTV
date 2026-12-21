package com.music2ktv.ui.picker

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.BrowseSelection
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassModalOverlay
import com.music2ktv.ui.components.ToastHost
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.shell.TvPickerFocus
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun SearchSheet(
    state: PickerUiState,
    actions: PickerActions,
    positions: Map<Long, Int>,
    onDismiss: () -> Unit,
) {
    GlassModalOverlay(true, onDismiss, maxWidth = 812.dp) {
        val isTouch = LocalIsTouch.current
        val focus = remember { TvPickerFocus() }
        var initialFocusRequested by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }
        var page by remember { mutableIntStateOf(0) }
        var letter by remember { mutableStateOf('A') }
        val edit: (String) -> Unit = {
            focus.pendingResultFocus = false
            query = it
            page = 0
            focus.songId = null
        }
        rememberFocusOn(
            Unit,
            focus.search,
            enabled = !initialFocusRequested,
            onFocused = { initialFocusRequested = true },
        )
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
                                    enabled = query.length < PICKER_MAX_QUERY,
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
                                    Text(char.toString(), Modifier.align(Alignment.Center), style = MaterialTheme.typography.bodyMedium)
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
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                        if (state.toast == null) Text("例：「城市晚风」输入 CSWF", style = MaterialTheme.typography.labelMedium)
                        ToastHost(state.toast)
                    }
                }
                TvSongPage(
                    state,
                    actions,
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
