package com.music2ktv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers

@Composable
fun GlassScrollPage(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    headerActions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val isTouch = LocalIsTouch.current
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch)),
    ) {
        GlassPageHeader(title = title, onBack = onBack, actions = headerActions)
        content()
    }
}

@Composable
fun RowScope.GlassStepper(
    value: String,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
    decreaseLabel: String = "−",
    increaseLabel: String = "+",
    enabled: Boolean = true,
    buttonWidth: Dp = UiTokens.stepperButtonWidth(LocalIsTouch.current),
    valueMinWidth: Dp = 54.dp,
) {
    CapsuleButton(decreaseLabel, onDecrease, modifier = Modifier.width(buttonWidth), size = ButtonSize.Compact, enabled = enabled)
    Text(
        value,
        style = MaterialTheme.typography.titleMedium.tabularNumbers(),
        textAlign = TextAlign.Center,
        maxLines = 1,
        modifier = Modifier.widthIn(min = valueMinWidth),
    )
    CapsuleButton(increaseLabel, onIncrease, modifier = Modifier.width(buttonWidth), size = ButtonSize.Compact, enabled = enabled)
}

@Composable
fun ToggleCapsuleButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabledLabel: String = "已开启",
    disabledLabel: String = "已关闭",
    size: ButtonSize = ButtonSize.Compact,
) {
    CapsuleButton(
        label = if (checked) enabledLabel else disabledLabel,
        onClick = { onCheckedChange(!checked) },
        modifier = modifier,
        selected = checked,
        size = size,
    )
}
