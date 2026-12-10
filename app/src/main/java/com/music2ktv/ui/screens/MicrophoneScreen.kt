package com.music2ktv.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassPageHeader
import com.music2ktv.ui.components.GlassSectionCard
import com.music2ktv.ui.components.GlassSettingRow
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers

@Composable
fun MicrophoneScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val context = LocalContext.current
    val monitor = vm.microphone
    val state by monitor.state.collectAsStateWithLifecycle()
    val first = rememberFocusOn(focusToken)
    var permissionDenied by remember { mutableStateOf(false) }
    var settingsError by remember { mutableStateOf(false) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            permissionDenied = !it
            if (it) monitor.start()
        }
    val selected = state.devices.firstOrNull { it.id == state.selectedId }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch)),
    ) {
        GlassPageHeader(title = "外接麦克风", onBack = onBack)

        GlassSectionCard(title = "推荐接法：话筒 → K 歌音箱") {
            Text(
                text = "电视 / 盒子通过 HDMI 或音频线接音箱，由音箱混合伴奏和话筒，延迟更低。应用只需播放音乐。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "HDMI / ARC 不会把音响上的话筒信号回传给应用。USB 麦克风或 USB 声卡才可作为应用输入；蓝牙输入由系统路由，延迟较高。",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
        }

        GlassSectionCard(title = "实验性软件返听") {
            GlassSettingRow(
                label = "返听开关",
                subtitle = selected?.label ?: "未检测到可用输入设备，请连接 USB 麦克风 / 声卡。",
            ) {
                CapsuleButton(
                    label = if (state.running) "关闭实验返听" else "开启实验返听",
                    onClick = {
                        if (state.running) {
                            monitor.stop()
                        } else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            permissionDenied = false
                            monitor.start()
                        } else {
                            permission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    modifier = Modifier.focusRequester(first),
                    selected = state.running,
                    size = ButtonSize.Compact,
                    tone = if (state.running) ButtonTone.Accent else ButtonTone.Default,
                )
            }

            if (state.devices.size > 1) {
                GlassSettingRow(label = "输入设备") {
                    CapsuleButton(
                        label = "切换设备（${state.devices.size} 个）",
                        onClick = {
                            val next = (state.devices.indexOfFirst { it.id == state.selectedId } + 1) % state.devices.size
                            monitor.select(state.devices[next].id)
                        },
                        size = ButtonSize.Compact,
                    )
                }
            }

            GlassSettingRow(label = "返听音量与混响") {
                CapsuleButton("音量 −", { monitor.gain(state.gain - 0.1f) }, size = ButtonSize.Compact)
                Text(
                    text = "返听 ${(state.gain * 100).toInt()}%",
                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 76.dp),
                )
                CapsuleButton("音量 +", { monitor.gain(state.gain + 0.1f) }, size = ButtonSize.Compact)
                CapsuleButton(
                    label = "轻混响 · ${if (state.reverb) "开" else "关"}",
                    onClick = { monitor.reverb(!state.reverb) },
                    selected = state.reverb,
                    size = ButtonSize.Compact,
                )
            }

            Text(
                text = "先调低音箱音量或使用耳机，避免啸叫。软件返听可能有明显延迟；前台演唱时保持开启，切换输入、设备断开或应用进入后台会自动停止。",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )

            state.error?.let { err ->
                Text(err, style = MaterialTheme.typography.bodyMedium, color = Palette.Danger)
            }
            if (permissionDenied) {
                GlassSettingRow(
                    label = "麦克风权限未授予",
                    subtitle = "可重新开启返听请求；如已永久拒绝，请到应用设置中允许麦克风。",
                ) {
                    CapsuleButton(
                        label = "打开应用权限设置",
                        onClick = {
                            settingsError =
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
                                    )
                                }.isFailure
                        },
                        size = ButtonSize.Compact,
                        tone = ButtonTone.Accent,
                    )
                }
            }
            if (settingsError) {
                Text(
                    text = "此电视未提供应用设置入口，请从系统设置 → 应用 → Music2KTV 手动授权。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Danger,
                )
            }
        }
    }
}
