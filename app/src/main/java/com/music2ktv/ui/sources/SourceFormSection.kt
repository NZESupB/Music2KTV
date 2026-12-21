package com.music2ktv.ui.sources

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.tooling.preview.Preview
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.SourceFormState
import com.music2ktv.ui.components.Badge
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassScrollPage
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.theme.Music2KtvTheme
import com.music2ktv.ui.theme.UiTokens

/** 新增与编辑共用表单；编辑时固定类型，密码遮罩且不回显。 */
@Composable
internal fun SourceFormSection(
    state: SourcesUiState,
    actions: SourcesActions,
    focusKey: Any,
    editing: SourceInfo?,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val formFocus = rememberFocusOn(focusKey)
    val firstType = if (editing == null) formFocus else null
    var type by rememberSaveable(editing?.id) { mutableStateOf(editing?.type ?: SourceType.WEBDAV) }
    LaunchedEffect(state.formState) { if (state.formState == SourceFormState.Saved) onDone() }
    GlassScrollPage(
        title = if (editing == null) "添加数据源" else "编辑数据源",
        onBack = onBack,
        headerActions = { if (!isTouch) Text("返回键取消", style = MaterialTheme.typography.labelMedium) },
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (editing != null) {
                Badge(editing.type.label, accent = true)
                Text("类型不可修改", style = MaterialTheme.typography.labelMedium)
            } else {
                CapsuleButton(
                    "WebDAV 网盘",
                    onClick = { type = SourceType.WEBDAV },
                    selected = type == SourceType.WEBDAV,
                    modifier = firstType?.let { Modifier.focusRequester(it) } ?: Modifier,
                )
                CapsuleButton("SMB 局域网共享", onClick = { type = SourceType.SMB }, selected = type == SourceType.SMB)
                CapsuleButton("U 盘 / 本地", onClick = { type = SourceType.LOCAL }, selected = type == SourceType.LOCAL)
            }
        }
        when (type) {
            SourceType.LOCAL -> LocalSourceForm(state, actions, editing, formFocus)
            SourceType.WEBDAV -> WebDavSourceForm(state.formState, actions, editing, formFocus)
            SourceType.SMB -> SmbSourceForm(state.formState, actions, editing, formFocus)
        }
    }
}

@Preview(name = "WebDAV 数据源表单", widthDp = 960, heightDp = 540)
@Composable
private fun SourceFormSectionPreview() {
    Music2KtvTheme {
        SourceFormSection(SourcesUiState(), SourcesActions(), 0, editing = null, onBack = {}, onDone = {})
    }
}
