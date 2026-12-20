package com.music2ktv.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.ConfirmDialog
import com.music2ktv.ui.components.GlassModalOverlay
import com.music2ktv.ui.components.GlassPageHeader
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun PhoneSymbol() {
    val ink = Palette.Cyan
    Canvas(Modifier.size(64.dp)) {
        val unit = size.width / 24
        drawRoundRect(ink, Offset(6 * unit, 2 * unit), Size(12 * unit, 20 * unit), CornerRadius(2 * unit), style = Stroke(unit))
        drawLine(ink, Offset(10 * unit, 19 * unit), Offset(14 * unit, 19 * unit), unit)
        drawLine(ink, Offset(3 * unit, 10 * unit), Offset(21 * unit, 10 * unit), unit)
    }
}

@Composable
internal fun PairingSheet(
    vm: MainViewModel,
    onDismiss: () -> Unit,
    onSettings: () -> Unit,
) {
    val state by vm.lan.state.collectAsStateWithLifecycle()
    val url = state.urls.firstOrNull()?.takeIf { state.running }
    val settings by vm.settings.collectAsStateWithLifecycle()
    GlassModalOverlay(true, onDismiss, maxWidth = 660.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            GlassPanel(Modifier.size(234.dp), contentAlignment = Alignment.Center) {
                if (url == null) {
                    PhoneSymbol()
                } else {
                    PairingQr(url, Modifier.padding(12.dp).fillMaxSize().clip(GlassStyles.Key.shape))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(UiTokens.CardPadding)) {
                val first = rememberFocusOn(state.running)
                Text(
                    when {
                        url != null -> "扫码点歌"
                        state.running -> "等待局域网连接"
                        state.starting -> "正在开启手机点歌…"
                        state.error != null -> "服务启动失败"
                        else -> "开启手机点歌"
                    },
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    state.error ?: when {
                        url != null -> "手机和电视连接同一局域网。用相机扫描二维码，在浏览器中打开即可搜歌。昵称选填。"
                        state.running -> "请连接 Wi-Fi 或以太网，接通后会自动显示二维码。"
                        else -> "开启后，同一网络中的手机可以扫码点歌、控制播放和管理曲库。请仅在可信的家庭网络中使用。"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (state.error == null) Palette.Ink else Palette.Danger,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
                    if (state.running) {
                        CapsuleButton("返回", onDismiss, Modifier.focusRequester(first), tone = ButtonTone.Accent)
                        CapsuleButton("配对设置", onSettings)
                    } else {
                        CapsuleButton(
                            if (state.error == null) "开启并显示二维码" else "重试",
                            vm.lan::start,
                            Modifier.focusRequester(first),
                            enabled = !state.starting,
                            tone = ButtonTone.Accent,
                        )
                        CapsuleButton("返回", onDismiss)
                    }
                }
                Text(
                    if (state.running) "收起二维码后，已配对的手机仍可操作。" else "自动启动 · ${if (settings.lanAutoStart) "开" else "关"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.InkDim,
                )
            }
        }
    }
}

@Composable
fun PhoneScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val state by vm.lan.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val first = rememberFocusOn(focusToken)
    var addressIndex by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val url = state.urls.getOrNull(addressIndex % state.urls.size.coerceAtLeast(1))
    val active = state.running || state.starting
    val qrSize = if (isTouch) 156.dp else 208.dp

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch)),
    ) {
        GlassPageHeader(title = "手机点歌", onBack = onBack)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CapsuleButton(
                label = if (active) "关闭手机点歌" else "开启手机点歌",
                onClick = { if (active) confirm = "关闭手机点歌" else vm.lan.start() },
                enabled = !state.starting,
                modifier = Modifier.focusRequester(first),
                tone = if (!active) ButtonTone.Accent else ButtonTone.Default,
            )
            CapsuleButton(
                label = "自动启动 · ${if (settings.lanAutoStart) "开" else "关"}",
                onClick = { vm.setLanAutoStart(!settings.lanAutoStart) },
                selected = settings.lanAutoStart,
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
                        if (state.urls.size > 1) {
                            CapsuleButton("切换网络地址", { addressIndex++ })
                        }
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
            val statusText =
                state.error
                    ?: if (state.starting) {
                        "正在启动服务…"
                    } else if (state.running) {
                        "请连接 Wi-Fi 或以太网，网络接通后会自动显示二维码。"
                    } else if (settings.lanAutoStart) {
                        "已开启自动启动；服务尚未运行时，打开或回到应用前台会自动开启并生成新配对码。关闭自动启动不停止当前会话，需另按「关闭手机点歌」。"
                    } else {
                        "开启后会显示配对二维码。退出应用进程后需重新开启。"
                    }
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyLarge,
                color = if (state.error != null) Palette.Danger else Palette.Ink,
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
            if (stop) vm.lan.stop() else vm.lan.resetPairing()
        }
    }
}
