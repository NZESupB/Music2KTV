package com.music2ktv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.TouchBackButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.theme.Palette

@Composable
fun SettingsScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
    onEditor: () -> Unit,
    onMicrophone: () -> Unit,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val lanState by vm.lan.state.collectAsStateWithLifecycle()
    val first = rememberFocusOn(focusToken)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TouchBackButton(onBack)
            Text("设置", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            Text("更改即时生效并自动保存", style = MaterialTheme.typography.labelMedium, color = Palette.Cyan)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CapsuleButton("背景动画 · ${if (settings.animations) "开" else "关"}", {
                vm.setAnimations(!settings.animations)
            }, Modifier.focusRequester(first), selected = settings.animations)
            CapsuleButton("手机点歌 · 自动启动 · ${if (settings.lanAutoStart) "开" else "关"}", {
                vm.setLanAutoStart(!settings.lanAutoStart)
            }, selected = settings.lanAutoStart)
        }
        Text(
            "开启自动启动后，仅在服务尚未运行时于进入前台自动开启手机点歌并生成新配对码（服务已在运行时保持当前会话，不重置旧配对）。关闭自动启动不停止当前会话，需另在「手机点歌」按「关闭手机点歌」；仅建议在可信家庭局域网开启。",
            style = MaterialTheme.typography.labelMedium,
            color = Palette.InkDim,
        )
        lanState.error?.let { err ->
            Text(
                "手机点歌启动失败：$err",
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.Danger,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CapsuleButton("编辑当前模板", onEditor)
            CapsuleButton("麦克风接线与实验返听", onMicrophone)
        }
        Text("在线歌词来源 · 从上到下优先", style = MaterialTheme.typography.titleMedium)
        settings.providerOrder.forEach { id ->
            val enabled = id in settings.enabledProviders
            GlassPanel(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        when (id) {
                            "netease" -> "网易云音乐"
                            "qq" -> "QQ 音乐"
                            else -> "LRCLIB"
                        },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    CapsuleButton(if (enabled) "已启用" else "已关闭", { vm.setProviderEnabled(id, !enabled) }, selected = enabled)
                    CapsuleButton("优先使用", { vm.setProviderFirst(id) })
                }
            }
        }
        Text("内嵌同步歌词优先；更改来源后，在演唱快捷设置中选择「重新查找歌词」。在线接口不可用时会继续尝试其他来源。", style = MaterialTheme.typography.bodyMedium)
        Text("消人声使用中置声道抵消，效果取决于歌曲混音；单声道保持原样。", style = MaterialTheme.typography.bodyMedium)
        Text("Music2KTV · FFmpeg 解码扩展以 GPLv3 分发；第三方许可与源码链接见随附说明。", style = MaterialTheme.typography.bodyMedium)
    }
}
