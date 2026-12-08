package com.music2ktv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.PairingQr
import com.music2ktv.ui.components.TouchBackButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.theme.Palette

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
    val url = state.urls.getOrNull(addressIndex % state.urls.size.coerceAtLeast(1))
    Column(
        Modifier.fillMaxSize().let { if (isTouch) it.verticalScroll(rememberScrollState()) else it },
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TouchBackButton(onBack)
            Text("手机点歌", style = MaterialTheme.typography.titleLarge)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CapsuleButton(if (state.running || state.starting) "关闭手机点歌" else "开启手机点歌", {
                if (state.running || state.starting) vm.lan.stop() else vm.lan.start()
            }, Modifier.focusRequester(first))
            CapsuleButton(
                "自动启动 · ${if (settings.lanAutoStart) "开" else "关"}",
                { vm.setLanAutoStart(!settings.lanAutoStart) },
                selected = settings.lanAutoStart,
            )
        }
        if (url != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                GlassPanel { PairingQr(url, Modifier.padding(12.dp).size(208.dp)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("1. 手机与电视连接同一 Wi-Fi / 局域网\n2. 扫描二维码，在浏览器中打开\n3. 填写昵称，即可搜索与点歌", style = MaterialTheme.typography.bodyLarge)
                    Text(url.substringBefore('#'), style = MaterialTheme.typography.bodyMedium)
                    Text("还可在手机上配置 WebDAV / SMB 数据源与控制演唱播放。", style = MaterialTheme.typography.bodyMedium)
                    if (state.urls.size > 1) CapsuleButton("切换网络地址", { addressIndex++ })
                    CapsuleButton("重置配对", vm.lan::resetPairing)
                }
            }
            Text(
                "重置后，已连接手机需重新扫码。关闭「自动启动」不停止当前会话，需另按「关闭手机点歌」。仅在可信局域网内使用；请勿将端口映射到公网。",
                style = MaterialTheme.typography.bodyMedium,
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
                statusText,
                style = MaterialTheme.typography.bodyLarge,
                color = if (state.error != null) Palette.Danger else Palette.Ink,
            )
        }
    }
}
