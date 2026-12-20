package com.music2ktv.ui.sources

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.engine.io.PlaybackControlDefaults
import com.music2ktv.ui.SourceFormState
import com.music2ktv.ui.components.GlassTextField
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun WebDavSourceForm(
    state: SourceFormState,
    actions: SourcesActions,
    editing: SourceInfo?,
    nameFocus: FocusRequester,
) {
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    var url by rememberSaveable(editing?.id) { mutableStateOf(editing?.location.orEmpty()) }
    var user by rememberSaveable(editing?.id) { mutableStateOf(editing?.username.orEmpty()) }
    val password = rememberSourcePassword(editing)
    Column(verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassTextField(
                name,
                { name = it },
                "名称",
                if (editing != null) Modifier.weight(1f).focusRequester(nameFocus) else Modifier.weight(1f),
                placeholder = "如：坚果云",
            )
            GlassTextField(user, { user = it }, "用户名", Modifier.weight(1f), placeholder = "可留空")
        }
        GlassTextField(
            url,
            { url = it },
            "地址",
            Modifier.fillMaxWidth(),
            placeholder = "https://dav.example.com/音乐/",
            keyboardType = KeyboardType.Uri,
        )
        SourcePasswordSection(password, placeholder = "坚果云需使用应用密码")
        SourceSubmitSection(state) {
            val config = SourceConfig.WebDav(url.trim(), user.trim().ifEmpty { null }, null)
            val label = name.ifBlank { "WebDAV" }
            if (editing == null) {
                actions.onSubmitNew(label, config.copy(password = password.password.ifEmpty { null }))
            } else {
                actions.onSubmitEdit(label, config, password.passwordChange())
            }
        }
    }
}

@Composable
internal fun SmbSourceForm(
    state: SourceFormState,
    actions: SourcesActions,
    editing: SourceInfo?,
    nameFocus: FocusRequester,
) {
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    var host by rememberSaveable(editing?.id) { mutableStateOf(editing?.location.orEmpty()) }
    var port by rememberSaveable(editing?.id) { mutableStateOf((editing?.port ?: PlaybackControlDefaults.SMB_DEFAULT_PORT).toString()) }
    var share by rememberSaveable(editing?.id) { mutableStateOf(editing?.share.orEmpty()) }
    var path by rememberSaveable(editing?.id) { mutableStateOf(editing?.subPath.orEmpty()) }
    var user by rememberSaveable(editing?.id) { mutableStateOf(editing?.username.orEmpty()) }
    var domain by rememberSaveable(editing?.id) { mutableStateOf(editing?.domain.orEmpty()) }
    val password = rememberSourcePassword(editing)
    Column(verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassTextField(
                name,
                { name = it },
                "名称",
                if (editing != null) Modifier.weight(1f).focusRequester(nameFocus) else Modifier.weight(1f),
                placeholder = "如：客厅 NAS",
            )
            GlassTextField(host, { host = it }, "主机", Modifier.weight(1f), placeholder = "192.168.1.10", keyboardType = KeyboardType.Uri)
            GlassTextField(
                port,
                { port = it.filter(Char::isDigit).take(5) },
                "端口",
                Modifier.width(140.dp),
                keyboardType = KeyboardType.Number,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassTextField(share, { share = it }, "共享名", Modifier.weight(1f), placeholder = "music")
            GlassTextField(path, { path = it }, "子目录", Modifier.weight(1f), placeholder = "可留空，如 华语/KTV")
        }
        SourcePasswordSection(password, placeholder = "") {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassTextField(user, { user = it }, "用户名", Modifier.weight(1f), placeholder = "留空为匿名")
                GlassTextField(domain, { domain = it }, "域", Modifier.width(180.dp), placeholder = "可留空")
                GlassTextField(
                    password.password,
                    password::updatePassword,
                    "密码",
                    Modifier.weight(1f),
                    password = true,
                    placeholder = if (password.keepPassword) "留空则保持原密码" else "",
                )
            }
        }
        SourceSubmitSection(state) {
            val config =
                SourceConfig.Smb(
                    host = host.trim(),
                    port = if (port.isBlank()) PlaybackControlDefaults.SMB_DEFAULT_PORT else port.toIntOrNull() ?: 0,
                    share = share.trim().trim('/', '\\'),
                    path = path.trim(),
                    username = user.trim().ifEmpty { null },
                    password = null,
                    domain = domain.trim().ifEmpty { null },
                )
            val label = name.ifBlank { host.ifBlank { "SMB" } }
            if (editing == null) {
                actions.onSubmitNew(label, config.copy(password = password.password.ifEmpty { null }))
            } else {
                actions.onSubmitEdit(label, config, password.passwordChange())
            }
        }
    }
}
