package com.music2ktv.ui.sources

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassTextField
import com.music2ktv.ui.theme.UiTokens

internal class SourcePasswordState(
    val keepPassword: Boolean,
) {
    var password by mutableStateOf("")
        private set
    var clearPassword by mutableStateOf(false)
        private set

    fun updatePassword(value: String) {
        password = value
        if (value.isNotEmpty()) clearPassword = false
    }

    fun toggleClearPassword() {
        clearPassword = !clearPassword
        if (clearPassword) password = ""
    }

    fun passwordChange(): SourceRepository.PasswordChange =
        when {
            clearPassword -> SourceRepository.PasswordChange.Clear
            password.isNotEmpty() || !keepPassword -> SourceRepository.PasswordChange.Set(password)
            else -> SourceRepository.PasswordChange.Keep
        }
}

@Composable
internal fun rememberSourcePassword(editing: SourceInfo?): SourcePasswordState =
    remember(editing?.id) { SourcePasswordState(editing?.hasPassword == true) }

@Composable
internal fun SourcePasswordSection(
    state: SourcePasswordState,
    placeholder: String,
    content: @Composable () -> Unit = {
        GlassTextField(
            state.password,
            state::updatePassword,
            "密码",
            Modifier.fillMaxWidth(),
            password = true,
            placeholder = if (state.keepPassword) "已保存，留空则保持原密码" else placeholder,
        )
    },
) {
    Column(verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard)) {
        content()
        if (state.keepPassword) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CapsuleButton(
                    if (state.clearPassword) "将清除已保存密码" else "保留已保存密码",
                    onClick = state::toggleClearPassword,
                    selected = state.clearPassword,
                    size = ButtonSize.Compact,
                )
                Text("勾选后保存将删除密码", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
