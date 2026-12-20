package com.music2ktv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.lan.LanState
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.GlassScrollPage
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.phone.PhoneActions
import com.music2ktv.ui.phone.PhoneUiState
import com.music2ktv.ui.phone.describeUi
import com.music2ktv.ui.theme.Music2KtvTheme
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun PhoneScreen(
    state: PhoneUiState,
    actions: PhoneActions,
    focusToken: Int,
    onBack: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val lan = state.lan
    val first = rememberFocusOn(focusToken)
    var addressIndex by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val url = lan.urls.getOrNull(addressIndex % lan.urls.size.coerceAtLeast(1))?.takeIf { lan.running }
    val active = lan.running || lan.starting
    val qrSize = if (isTouch) 156.dp else 208.dp
    val description = lan.describeUi(isTouch, state.autoStart)

    GlassScrollPage(title = "手机点歌", onBack = onBack) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CapsuleButton(
                label = if (active) "关闭手机点歌" else "开启手机点歌",
                onClick = { if (active) confirm = "关闭手机点歌" else actions.start() },
                enabled = !lan.starting,
                modifier = Modifier.focusRequester(first),
                tone = if (!active) ButtonTone.Accent else ButtonTone.Default,
            )
            CapsuleButton(
                label = "自动启动 · ${if (state.autoStart) "开" else "关"}",
                onClick = { actions.setAutoStart(!state.autoStart) },
                selected = state.autoStart,
            )
        }
        if (url != null) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (isTouch) 16.dp else 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassPanel { PairingQr(url, Modifier.padding(12.dp).size(qrSize)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
                    Text(
                        text = "1. 手机与电视连接同一 Wi-Fi / 局域网\n2. 扫描二维码，在浏览器中打开\n3. 直接搜索与点歌，昵称选填",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = url.substringBefore('#'),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Cyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "还可在手机上配置 WebDAV / SMB 数据源与控制演唱播放。",
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.InkDim,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (lan.urls.size > 1) CapsuleButton("切换网络地址", { addressIndex++ })
                        CapsuleButton("重置配对", { confirm = "重置配对" })
                    }
                }
            }
            Text(
                text = "重置后，已连接手机需重新扫码。关闭「自动启动」不停止当前会话，需另按「关闭手机点歌」。仅在可信局域网内使用；请勿将端口映射到公网。",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
        } else {
            Text(
                description.message,
                style = MaterialTheme.typography.bodyLarge,
                color =
                    if (lan.error !=
                        null
                    ) {
                        Palette.Danger
                    } else {
                        Palette.Ink
                    },
            )
        }
    }
    confirm?.let { action ->
        val stop = action == "关闭手机点歌"
        ConfirmDialog(
            visible = true,
            title = "$action？",
            message = if (stop) "所有手机将断开连接，电视播放不受影响。" else "重置后，所有手机都需要重新扫码。",
            action = if (stop) "关闭" else "重置",
            onDismissRequest = { confirm = null },
        ) {
            confirm = null
            if (stop) actions.stop() else actions.resetPairing()
        }
    }
}

@Preview(widthDp = 960, heightDp = 540)
@Composable
private fun PhoneScreenPreview() {
    Music2KtvTheme { PhoneScreen(PhoneUiState(), PhoneActions(), 0, {}) }
}

@Preview(name = "手机点歌 · 已开启", widthDp = 960, heightDp = 540)
@Composable
private fun PhoneScreenConnectedPreview() {
    Music2KtvTheme {
        PhoneScreen(PhoneUiState(LanState(running = true, urls = listOf("http://192.168.1.20:8080")), true), PhoneActions(), 0, {})
    }
}
