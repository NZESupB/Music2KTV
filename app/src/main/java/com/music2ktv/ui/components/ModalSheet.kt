package com.music2ktv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.AppBackdrop
import com.music2ktv.ui.LightBackdrop
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.glass.GlassBackdrop
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.theme.LocalLightTheme
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun ModalSheet(
    onDismiss: () -> Unit,
    width: Dp = 420.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val light = LocalLightTheme.current
    val isTouch = LocalIsTouch.current
    Dialog(onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassBackdrop(
            if (light) LightBackdrop else AppBackdrop,
            Modifier
                .padding(if (isTouch) 10.dp else 20.dp)
                .widthIn(max = width)
                .fillMaxWidth()
                .clip(GlassStyles.Sheet.shape),
        ) {
            GlassPanel(style = GlassStyles.Sheet) {
                Column(
                    Modifier.fillMaxWidth().padding(UiTokens.dialogPadding(isTouch)),
                    verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch)),
                    content = content,
                )
            }
        }
    }
}

@Composable
internal fun ConfirmAction(
    title: String,
    message: String,
    action: String,
    onDismiss: () -> Unit,
    destructive: Boolean = true,
    onConfirm: () -> Unit,
) {
    ModalSheet(onDismiss) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text(message, style = MaterialTheme.typography.bodyLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
            val first = rememberFocusOn(Unit)
            CapsuleButton("取消", onDismiss, Modifier.weight(1f).focusRequester(first))
            CapsuleButton(action, onConfirm, Modifier.weight(1f), tone = if (destructive) ButtonTone.Danger else ButtonTone.Accent)
        }
    }
}
