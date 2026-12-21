package com.music2ktv.ui.update

import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.theme.Palette
import kotlinx.coroutines.launch

private const val MAX_NOTES_LENGTH = 2_000

@Composable
internal fun UpdateReleaseNotes(
    body: String,
    notesFocus: FocusRequester,
    primaryFocus: FocusRequester,
) {
    val isTouch = LocalIsTouch.current
    val active = LocalPageActive.current
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GlassPanel(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .focusRequester(notesFocus)
                    .focusProperties {
                        up = FocusRequester.Cancel
                        down = primaryFocus
                        left = primaryFocus
                        right = primaryFocus
                    }.onFocusChanged { focused = it.hasFocus }
                    .onPreviewKeyEvent { event ->
                        if (isTouch || !active || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val step = (scroll.viewportSize * 0.8f).coerceAtLeast(1f)
                        when (event.key) {
                            Key.DirectionUp -> {
                                if (scroll.canScrollBackward) scope.launch { scroll.scrollBy(-step) }
                                true
                            }
                            Key.DirectionDown -> {
                                if (scroll.canScrollForward) {
                                    scope.launch { scroll.scrollBy(step) }
                                    true
                                } else {
                                    false
                                }
                            }
                            else -> false
                        }
                    }.focusable(enabled = !isTouch && active)
                    .then(if (focused && !isTouch) Modifier.border(2.dp, Palette.Ink, GlassStyles.Card.shape) else Modifier),
            style = GlassStyles.Card,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp, max = 160.dp)
                    .verticalScroll(scroll)
                    .padding(8.dp),
            ) {
                Text(formatReleaseNotes(body), style = MaterialTheme.typography.bodyMedium, color = Palette.InkDim)
            }
        }
        if (!isTouch) {
            Text(
                text = if (focused) "↑↓ 滚动说明 · 底部按 ↓ 或按 ←/→ 返回按钮" else "按 ↑ 阅读更新说明",
                style = MaterialTheme.typography.labelMedium,
                color = Palette.InkDim,
            )
        }
    }
}

private fun formatReleaseNotes(raw: String): String {
    val cleaned = raw.replace(Regex("""\[([^]]+)]\([^)]+\)"""), "$1").replace(Regex("""#{1,6}\s*"""), "").trim()
    if (cleaned.isEmpty()) return "本次发布包含体验与稳定性优化，建议升级体验。"
    return if (cleaned.length > MAX_NOTES_LENGTH) cleaned.take(MAX_NOTES_LENGTH).trimEnd() + "…" else cleaned
}
