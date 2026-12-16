package com.music2ktv.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.update.UpdateState
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassPageHeader
import com.music2ktv.ui.components.GlassSectionCard
import com.music2ktv.ui.components.GlassSettingRow
import com.music2ktv.ui.components.GlassTextField
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CACHE_LIMITS_MB = listOf(200L, 500L, 1024L, 2048L)

@Composable
fun SettingsScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
    onMicrophone: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val lanState by vm.lan.state.collectAsStateWithLifecycle()
    val cacheUsage by vm.cacheUsage.collectAsStateWithLifecycle()
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    var customMirrorDraft by remember(settings.updateCustomMirror) { mutableStateOf(settings.updateCustomMirror) }
    var customMirrorError by remember { mutableStateOf<String?>(null) }

    // 设置变更时右上「更改即时生效并自动保存」微亮脉冲反馈（受双层动效门控）
    val savedHintAlpha = remember { Animatable(0.85f) }
    var seenInitialSettings by remember { mutableStateOf(false) }
    LaunchedEffect(settings, motionEnabled) {
        if (!seenInitialSettings) {
            seenInitialSettings = true
            return@LaunchedEffect
        }
        if (motionEnabled) {
            savedHintAlpha.snapTo(0.70f)
            savedHintAlpha.animateTo(1f, MotionTokens.tweenSpec(120, MotionTokens.Decelerate, enabled = true))
            savedHintAlpha.animateTo(0.85f, MotionTokens.tweenSpec(160, MotionTokens.Accelerate, enabled = true))
        } else {
            savedHintAlpha.snapTo(0.85f)
        }
    }

    // 停在设置页时持续刷新占用：播放/暂停回填过程中占用会增长，只进页刷新会长期滞后
    LaunchedEffect(Unit) {
        while (true) {
            vm.refreshCacheUsage()
            kotlinx.coroutines.delay(1_000)
        }
    }

    val first = rememberFocusOn(focusToken)
    val stepperWidth = UiTokens.stepperButtonWidth(isTouch)
    val priorityBtnWidth = if (isTouch) 88.dp else 80.dp

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch)),
    ) {
        GlassPageHeader(title = "设置", onBack = onBack) {
            Text(
                text = "更改即时生效并自动保存",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.Cyan,
                maxLines = 1,
                modifier = Modifier.graphicsLayer { alpha = savedHintAlpha.value },
            )
        }

        // ① 通用与交互
        GlassSectionCard(title = "通用与交互") {
            GlassSettingRow(
                label = "界面与背景动画",
                subtitle = "关闭后所有过渡动效退回零时长直切，适合低端盒子或减少动效需求",
            ) {
                CapsuleButton(
                    label = if (settings.animations) "已开启" else "已关闭",
                    onClick = { vm.setAnimations(!settings.animations) },
                    modifier = Modifier.focusRequester(first),
                    selected = settings.animations,
                    size = ButtonSize.Compact,
                )
            }
            if (!isTouch) {
                GlassSettingRow(label = "点歌界面主题", subtitle = "演唱时保留专辑氛围背景") {
                    CapsuleButton(
                        label = if (settings.lightTheme) "浅色" else "深色",
                        onClick = { vm.preferences.lightTheme(!settings.lightTheme) },
                        size = ButtonSize.Compact,
                    )
                }
            }
            GlassSettingRow(
                label = "手机点歌自动启动",
                subtitle = "仅在服务未运行时于进入前台自动开启并生成配对码；关闭不停止当前会话，仅建议可信家庭局域网开启",
            ) {
                CapsuleButton(
                    label = if (settings.lanAutoStart) "已开启" else "已关闭",
                    onClick = { vm.setLanAutoStart(!settings.lanAutoStart) },
                    selected = settings.lanAutoStart,
                    size = ButtonSize.Compact,
                )
            }
            lanState.error?.let { err ->
                Text(
                    text = "手机点歌启动失败：$err",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Danger,
                )
            }
            GlassSettingRow(
                label = "外接麦克风",
                subtitle = "接线推荐与实验性 USB 软件返听设置",
            ) {
                CapsuleButton(
                    label = "进入设置",
                    onClick = onMicrophone,
                    size = ButtonSize.Compact,
                )
            }
        }

        // ② 演唱歌词显示
        GlassSectionCard(title = "演唱歌词显示") {
            GlassSettingRow(label = "歌词字号") {
                CapsuleButton(
                    label = "−",
                    onClick = { vm.setLyricFontSize(settings.lyricFontSizeSp - LyricLayoutMetrics.FONT_SIZE_STEP_SP) },
                    modifier = Modifier.width(stepperWidth),
                    size = ButtonSize.Compact,
                )
                Text(
                    text = "${settings.lyricFontSizeSp}sp",
                    style = MaterialTheme.typography.titleMedium.tabularNumbers(),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 54.dp),
                )
                CapsuleButton(
                    label = "+",
                    onClick = { vm.setLyricFontSize(settings.lyricFontSizeSp + LyricLayoutMetrics.FONT_SIZE_STEP_SP) },
                    modifier = Modifier.width(stepperWidth),
                    size = ButtonSize.Compact,
                )
            }
            GlassSettingRow(label = "字体家族") {
                CapsuleButton(
                    "黑体",
                    { vm.setLyricFont(LyricFont.SANS) },
                    selected = settings.lyricFont == LyricFont.SANS,
                    size = ButtonSize.Compact,
                )
                CapsuleButton(
                    "衬线",
                    { vm.setLyricFont(LyricFont.SERIF) },
                    selected = settings.lyricFont == LyricFont.SERIF,
                    size = ButtonSize.Compact,
                )
                CapsuleButton(
                    "等宽",
                    { vm.setLyricFont(LyricFont.MONOSPACE) },
                    selected = settings.lyricFont == LyricFont.MONOSPACE,
                    size = ButtonSize.Compact,
                )
            }
            GlassSettingRow(label = "歌词翻译") {
                CapsuleButton(
                    label = if (settings.showTranslation) "已开启" else "已关闭",
                    onClick = { vm.setShowTranslation(!settings.showTranslation) },
                    selected = settings.showTranslation,
                    size = ButtonSize.Compact,
                )
            }
        }

        // ③ 播放磁盘缓存
        GlassSectionCard(title = "播放磁盘缓存") {
            GlassSettingRow(
                label = "当前占用",
                subtitle = "${DiskCachePolicy.formatBytes(cacheUsage)} / ${DiskCachePolicy.formatBytes(settings.playbackCacheMaxBytes)}",
            ) {
                CapsuleButton("清理缓存", vm::clearPlaybackCache, size = ButtonSize.Compact)
            }
            GlassSettingRow(label = "缓存上限") {
                CACHE_LIMITS_MB.forEach { mb ->
                    CapsuleButton(
                        label = if (mb >= 1024) "${mb / 1024} GB" else "$mb MB",
                        onClick = { vm.setCacheMaxBytes(mb * 1024L * 1024L) },
                        selected = settings.playbackCacheMaxBytes == mb * 1024L * 1024L,
                        size = ButtonSize.Compact,
                    )
                }
            }
            Text(
                text = "暂停后会继续缓存当前歌曲；达到上限自动清理最久未使用的缓存，正在播放的歌曲不参与自动清理。单曲大于上限时不进入缓存。",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
        }

        // ④ 在线歌词来源（合并为单张分组卡片，首项禁用「最高优先」）
        GlassSectionCard(title = "在线歌词来源 · 从上到下优先") {
            settings.providerOrder.forEachIndexed { index, id ->
                val enabled = id in settings.enabledProviders
                val isFirst = index == 0
                val providerName =
                    when (id) {
                        "netease" -> "网易云音乐"
                        "qq" -> "QQ 音乐"
                        else -> "LRCLIB"
                    }
                GlassSettingRow(label = providerName) {
                    CapsuleButton(
                        label = if (enabled) "已启用" else "已关闭",
                        onClick = { vm.setProviderEnabled(id, !enabled) },
                        selected = enabled,
                        size = ButtonSize.Compact,
                    )
                    CapsuleButton(
                        label = if (isFirst) "最高优先" else "优先使用",
                        onClick = { if (!isFirst) vm.setProviderFirst(id) },
                        modifier = Modifier.widthIn(min = priorityBtnWidth),
                        enabled = !isFirst,
                        size = ButtonSize.Compact,
                    )
                }
            }
        }

        // ⑤ 应用更新与关于
        GlassSectionCard(title = "应用更新与关于") {
            val primaryAbi = vm.updates.supportedAbis.firstOrNull() ?: "未知"
            val checkedHint = formatCheckedTime(settings.lastUpdateCheckAtMs)
            GlassSettingRow(
                label = "当前版本 v${vm.updates.currentVersionName} (code ${vm.updates.currentVersionCode}) · $primaryAbi",
                subtitle = "上次检查：$checkedHint",
            ) {
                when (val u = updateState) {
                    is UpdateState.Checking -> CapsuleButton("检查中…", {}, enabled = false, size = ButtonSize.Compact)
                    is UpdateState.Available ->
                        CapsuleButton(
                            "查看新版本 ${u.release.tagName}",
                            vm::openUpdateDialog,
                            size = ButtonSize.Compact,
                            tone = ButtonTone.Accent,
                        )
                    is UpdateState.Downloading -> {
                        val pct = if (u.totalBytes > 0L) (u.downloadedBytes * 100 / u.totalBytes).toInt() else 0
                        CapsuleButton("下载中 $pct%", vm::openUpdateDialog, size = ButtonSize.Compact, tone = ButtonTone.Accent)
                    }
                    is UpdateState.Verifying ->
                        CapsuleButton("校验中…", vm::openUpdateDialog, size = ButtonSize.Compact, tone = ButtonTone.Accent)
                    is UpdateState.NeedsInstallPermission ->
                        CapsuleButton("前往授权安装", vm::openUpdateDialog, size = ButtonSize.Compact, tone = ButtonTone.Accent)
                    is UpdateState.ReadyToInstall ->
                        CapsuleButton("立即安装 ${u.release.tagName}", vm::installReadyApk, size = ButtonSize.Compact, tone = ButtonTone.Accent)
                    else -> CapsuleButton("检查更新", { vm.checkForUpdates(manual = true) }, size = ButtonSize.Compact)
                }
            }
            if (updateState is UpdateState.Failed) {
                val fail = updateState as UpdateState.Failed
                Text(fail.message, style = MaterialTheme.typography.labelMedium, color = Palette.Danger)
            }
            GlassSettingRow(label = "启动自动检查更新") {
                CapsuleButton(
                    label = if (settings.autoCheckUpdate) "已开启" else "已关闭",
                    onClick = { vm.setAutoCheckUpdate(!settings.autoCheckUpdate) },
                    selected = settings.autoCheckUpdate,
                    size = ButtonSize.Compact,
                )
            }
            GlassSettingRow(label = "更新加速线路") {
                CapsuleButton(
                    label = "自动加速",
                    onClick = { vm.setUpdateMirrorMode(MirrorMode.AUTO) },
                    selected = settings.updateMirrorMode == MirrorMode.AUTO,
                    size = ButtonSize.Compact,
                )
                CapsuleButton(
                    label = "仅直连",
                    onClick = { vm.setUpdateMirrorMode(MirrorMode.DIRECT_ONLY) },
                    selected = settings.updateMirrorMode == MirrorMode.DIRECT_ONLY,
                    size = ButtonSize.Compact,
                )
                CapsuleButton(
                    label = "自定义镜像",
                    onClick = { vm.setUpdateMirrorMode(MirrorMode.CUSTOM) },
                    selected = settings.updateMirrorMode == MirrorMode.CUSTOM,
                    size = ButtonSize.Compact,
                )
            }
            val customEnter =
                if (motionEnabled) {
                    fadeIn(MotionTokens.tweenSpec(150, MotionTokens.Decelerate, true)) +
                        expandVertically(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, true))
                } else {
                    EnterTransition.None
                }
            val customExit =
                if (motionEnabled) {
                    fadeOut(MotionTokens.tweenSpec(120, MotionTokens.Accelerate, true)) +
                        shrinkVertically(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, true))
                } else {
                    ExitTransition.None
                }
            AnimatedVisibility(
                visible = settings.updateMirrorMode == MirrorMode.CUSTOM,
                enter = customEnter,
                exit = customExit,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlassTextField(
                            value = customMirrorDraft,
                            onValueChange = {
                                customMirrorDraft = it
                                customMirrorError = null
                            },
                            label = "镜像前缀",
                            placeholder = "https://your-mirror.example.com/",
                            keyboardType = KeyboardType.Uri,
                            modifier = Modifier.weight(1f),
                        )
                        CapsuleButton(
                            label = "保存镜像",
                            onClick = { customMirrorError = vm.saveCustomUpdateMirror(customMirrorDraft) },
                            size = ButtonSize.Compact,
                            tone = ButtonTone.Accent,
                        )
                    }
                    customMirrorError?.let { err ->
                        Text(err, style = MaterialTheme.typography.labelMedium, color = Palette.Danger)
                    } ?: Text(
                        text = "仅支持可信 HTTPS 镜像前缀；安装前仍会强校验官方 SHA-256 摘要与应用签名指纹。",
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.InkDim,
                    )
                }
            }
            Text(
                text = "内嵌同步歌词优先；消人声使用中置声道抵消。Music2KTV · FFmpeg 解码扩展以 GPLv3 分发；第三方许可与源码链接见随附说明。",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
        }
    }
}

private fun formatCheckedTime(timestampMs: Long): String {
    if (timestampMs <= 0L) return "尚未检查"
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestampMs))
}
