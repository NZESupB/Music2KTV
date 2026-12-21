package com.music2ktv.ui.sources

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.SourceFormState
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassTextField
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun LocalSourceForm(
    state: SourcesUiState,
    actions: SourcesActions,
    editing: SourceInfo?,
    nameFocus: FocusRequester,
) {
    val isTouch = LocalIsTouch.current
    val permission = rememberStoragePermission()
    var settingsMissing by remember { mutableStateOf(false) }
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    LaunchedEffect(permission.granted) { actions.onRefreshStorage() }
    if (editing != null) {
        Column(verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
            GlassTextField(name, { name = it }, "名称", Modifier.fillMaxWidth().focusRequester(nameFocus), placeholder = "如：U 盘音乐")
            Text("存储位置：${editing.location}", style = MaterialTheme.typography.labelMedium)
            Text(
                "要换存储卷或目录，请返回列表删除后重新添加；修改名称不会清空曲库。",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
            SourceSubmitSection(state.formState) {
                actions.onSubmitEdit(
                    name.ifBlank { editing.name },
                    SourceConfig.Local(editing.location),
                    SourceRepository.PasswordChange.Keep,
                )
            }
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
        if (!permission.granted) {
            GlassPanel(Modifier.fillMaxWidth(), style = GlassStyles.Card) {
                Row(
                    Modifier.fillMaxWidth().padding(UiTokens.CardPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("需要「所有文件访问」权限才能读取 U 盘和本地音乐", style = MaterialTheme.typography.bodyMedium)
                        if (settingsMissing) {
                            Text(
                                "此电视系统没有该设置页，请用电脑执行：adb shell appops set com.music2ktv MANAGE_EXTERNAL_STORAGE allow",
                                style = MaterialTheme.typography.labelMedium,
                                color = Palette.Danger,
                            )
                        }
                    }
                    CapsuleButton("去授权", onClick = { settingsMissing = !permission.request() }, tone = ButtonTone.Accent)
                }
            }
        }
        if (permission.granted && state.volumes.isEmpty()) {
            Text("未检测到可用存储卷；插入 U 盘后会自动刷新", style = MaterialTheme.typography.labelMedium)
        }
        if (permission.granted) {
            state.volumes.forEach { volume ->
                GlassSurface(
                    onClick = { actions.onSubmitNew(volume.label, SourceConfig.Local(volume.path)) },
                    modifier = Modifier.fillMaxWidth().height(UiTokens.listRowDoubleHeight(isTouch)),
                    style = GlassStyles.Card,
                ) {
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(volume.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(volume.path, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(
                            text = if (isTouch) "点按添加并扫描" else "按 OK 添加并扫描",
                            style = MaterialTheme.typography.labelMedium,
                            color = Palette.Cyan,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
        SourceErrorText((state.formState as? SourceFormState.Error)?.message)
    }
}
