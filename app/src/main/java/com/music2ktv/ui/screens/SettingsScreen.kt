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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.TouchBackButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.theme.Palette

private val CACHE_LIMITS_MB = listOf(200L, 500L, 1024L, 2048L)

@Composable
fun SettingsScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
    onMicrophone: () -> Unit,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val lanState by vm.lan.state.collectAsStateWithLifecycle()
    val cacheUsage by vm.cacheUsage.collectAsStateWithLifecycle()
    // 停在设置页时持续刷新占用：播放/暂停回填过程中占用会增长，只进页刷新会长期滞后
    LaunchedEffect(Unit) {
        while (true) {
            vm.refreshCacheUsage()
            kotlinx.coroutines.delay(1_000)
        }
    }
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
        Text("演唱歌词显示", style = MaterialTheme.typography.titleMedium)
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("歌词字号", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    CapsuleButton("−", { vm.setLyricFontSize(settings.lyricFontSizeSp - LyricLayoutMetrics.FONT_SIZE_STEP_SP) })
                    Text("${settings.lyricFontSizeSp}sp", style = MaterialTheme.typography.titleMedium)
                    CapsuleButton("+", { vm.setLyricFontSize(settings.lyricFontSizeSp + LyricLayoutMetrics.FONT_SIZE_STEP_SP) })
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("字体家族", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    CapsuleButton("黑体", { vm.setLyricFont(LyricFont.SANS) }, selected = settings.lyricFont == LyricFont.SANS)
                    CapsuleButton("衬线", { vm.setLyricFont(LyricFont.SERIF) }, selected = settings.lyricFont == LyricFont.SERIF)
                    CapsuleButton("等宽", { vm.setLyricFont(LyricFont.MONOSPACE) }, selected = settings.lyricFont == LyricFont.MONOSPACE)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("歌词翻译", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    CapsuleButton(
                        if (settings.showTranslation) "已开启" else "已关闭",
                        { vm.setShowTranslation(!settings.showTranslation) },
                        selected = settings.showTranslation,
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CapsuleButton("麦克风接线与实验返听", onMicrophone)
        }
        Text("播放磁盘缓存", style = MaterialTheme.typography.titleMedium)
        GlassPanel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "占用 ${DiskCachePolicy.formatBytes(cacheUsage)} / ${DiskCachePolicy.formatBytes(settings.playbackCacheMaxBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    CapsuleButton("清理缓存", vm::clearPlaybackCache)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("上限", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    CACHE_LIMITS_MB.forEach { mb ->
                        CapsuleButton(
                            if (mb >= 1024) "${mb / 1024} GB" else "$mb MB",
                            { vm.setCacheMaxBytes(mb * 1024L * 1024L) },
                            selected = settings.playbackCacheMaxBytes == mb * 1024L * 1024L,
                        )
                    }
                }
                Text(
                    "暂停后会继续缓存当前歌曲；达到上限自动清理最久未使用的缓存，正在播放的歌曲不参与自动清理。单曲大于上限时不进入缓存。",
                    style = MaterialTheme.typography.labelMedium,
                    color = Palette.InkDim,
                )
            }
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
        Text("内嵌同步歌词优先；更改来源后，在演唱快捷设置中选择「重新查找」。在线接口不可用时会继续尝试其他来源。", style = MaterialTheme.typography.bodyMedium)
        Text("消人声使用中置声道抵消，效果取决于歌曲混音；单声道保持原样。", style = MaterialTheme.typography.bodyMedium)
        Text("Music2KTV · FFmpeg 解码扩展以 GPLv3 分发；第三方许可与源码链接见随附说明。", style = MaterialTheme.typography.bodyMedium)
    }
}
