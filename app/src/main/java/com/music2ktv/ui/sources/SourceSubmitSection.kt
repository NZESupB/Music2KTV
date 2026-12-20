package com.music2ktv.ui.sources

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.SourceFormState
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.motion.MotionAnimatedVisibility
import com.music2ktv.ui.motion.rememberLastNonNull
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun SourceSubmitSection(
    state: SourceFormState,
    onSubmit: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CapsuleButton(
                label = if (state == SourceFormState.Testing) "正在连接…" else "测试连接并保存",
                onClick = onSubmit,
                enabled = state != SourceFormState.Testing,
                tone = ButtonTone.Accent,
            )
            when (state) {
                SourceFormState.Testing ->
                    Text("正在列出目录以确认可访问", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                is SourceFormState.Error -> Unit
                else -> Text("保存后自动扫描 mp3 / flac", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            }
        }
        SourceErrorText((state as? SourceFormState.Error)?.message)
    }
}

@Composable
internal fun SourceErrorText(message: String?) {
    val cached = rememberLastNonNull(message)
    MotionAnimatedVisibility(visible = message != null) {
        Text(
            text = cached.orEmpty(),
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.Danger,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
