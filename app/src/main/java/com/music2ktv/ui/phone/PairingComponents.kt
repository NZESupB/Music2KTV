package com.music2ktv.ui.phone

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassModalOverlay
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
    state: PhoneUiState,
    actions: PhoneActions,
    onDismiss: () -> Unit,
    onSettings: () -> Unit,
) {
    val lan = state.lan
    val url = lan.urls.firstOrNull()?.takeIf { lan.running }
    val description = lan.describeUi(LocalIsTouch.current, state.autoStart)
    GlassModalOverlay(true, onDismiss, maxWidth = 660.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            GlassPanel(Modifier.size(234.dp), contentAlignment = Alignment.Center) {
                if (url == null) PhoneSymbol() else PairingQr(url, Modifier.padding(12.dp).fillMaxSize().clip(GlassStyles.Key.shape))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(UiTokens.CardPadding)) {
                val first = rememberFocusOn(lan.running)
                Text(description.title, style = MaterialTheme.typography.titleLarge)
                Text(
                    description.message,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (lan.error == null) Palette.Ink else Palette.Danger,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
                    if (lan.running) {
                        CapsuleButton("返回", onDismiss, Modifier.focusRequester(first), tone = ButtonTone.Accent)
                        CapsuleButton("配对设置", onSettings)
                    } else {
                        CapsuleButton(
                            description.startLabel,
                            actions.start,
                            Modifier.focusRequester(first),
                            enabled = !lan.starting,
                            tone = ButtonTone.Accent,
                        )
                        CapsuleButton("返回", onDismiss)
                    }
                }
                Text(
                    if (lan.running) "收起二维码后，已配对的手机仍可操作。" else "自动启动 · ${if (state.autoStart) "开" else "关"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.InkDim,
                )
            }
        }
    }
}
