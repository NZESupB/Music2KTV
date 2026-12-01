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
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel

@Composable
fun SettingsScreen(
    vm: MainViewModel,
    focusToken: Int,
    onEditor: () -> Unit,
    onMicrophone: () -> Unit,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val first = rememberFocusOn(focusToken)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("设置", style = MaterialTheme.typography.titleLarge)
        CapsuleButton("背景动画 · ${if (settings.animations) "开" else "关"}", {
            vm.preferences.animations(!settings.animations)
        }, Modifier.focusRequester(first))
        CapsuleButton("编辑当前模板", onEditor)
        CapsuleButton("麦克风接线与实验返听", onMicrophone)
        Text("在线歌词来源 · 从上到下优先", style = MaterialTheme.typography.titleMedium)
        settings.providerOrder.forEach { id ->
            val enabled = id in settings.enabledProviders
            GlassPanel(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        when (id) {
                            "netease" -> "网易云音乐"
                            "qq" -> "QQ 音乐"
                            else -> "LRCLIB"
                        },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    CapsuleButton(if (enabled) "已启用" else "已关闭", { vm.preferences.providerEnabled(id, !enabled) }, selected = enabled)
                    CapsuleButton("优先使用", { vm.preferences.providerFirst(id) })
                }
            }
        }
        Text("内嵌同步歌词优先；更改来源后，在演唱快捷设置中选择「重新查找歌词」。在线接口不可用时会继续尝试其他来源。", style = MaterialTheme.typography.bodyMedium)
        Text("消人声使用中置声道抵消，效果取决于歌曲混音；单声道保持原样。", style = MaterialTheme.typography.bodyMedium)
        Text("Music2KTV · FFmpeg 解码扩展以 GPLv3 分发；第三方许可与源码链接见随附说明。", style = MaterialTheme.typography.bodyMedium)
    }
}
