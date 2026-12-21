package com.music2ktv.ui.ktv

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonTone
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionAnimatedVisibility
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun KtvControlsBar(
    visible: Boolean,
    active: Boolean,
    state: KtvUiState,
    actions: KtvActions,
    onOverlay: (PlaybackOverlay) -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isTouch = LocalIsTouch.current
    val playback = state.playback
    MotionAnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter =
            fadeIn(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, true)) +
                slideInVertically(MotionTokens.tweenSpec(MotionTokens.MEDIUM_MS, MotionTokens.Decelerate, true)) { it / 3 },
        exit =
            fadeOut(MotionTokens.tweenSpec(130, MotionTokens.Accelerate, true)) +
                slideOutVertically(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, true)) { it / 4 },
    ) {
        val controlsActive = active && visible
        CompositionLocalProvider(LocalPageActive provides controlsActive) {
            val focus = rememberFocusOn(visible)
            GlassPanel(Modifier.blockFocusWhen(!controlsActive), style = GlassStyles.Sheet) {
                Row(
                    Modifier
                        .let { if (isTouch) it.horizontalScroll(rememberScrollState()) else it }
                        .padding(horizontal = UiTokens.SheetPadding, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingStandard),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CapsuleButton(
                        label =
                            if (playback.playing) {
                                "暂停"
                            } else if (playback.error != null) {
                                "重试"
                            } else {
                                "播放"
                            },
                        onClick = actions.togglePause,
                        modifier = Modifier.widthIn(min = 68.dp).focusRequester(focus),
                        tone = ButtonTone.Accent,
                    )
                    CapsuleButton("下一首", onSkip, enabled = playback.queueId != null)
                    CapsuleButton(
                        if (playback.vocalCut) "恢复原唱" else "AI 消人声",
                        { actions.setVocalCut(!playback.vocalCut) },
                        Modifier.widthIn(min = 84.dp),
                        selected = playback.vocalCut,
                    )
                    CapsuleButton("重唱", actions.restart)
                    CapsuleButton("更多", { onOverlay(PlaybackOverlay.QUICK) })
                    if (isTouch) CapsuleButton("返回主页", { onOverlay(PlaybackOverlay.HOME) })
                    CapsuleButton("收起", { onOverlay(PlaybackOverlay.NONE) })
                }
            }
        }
    }
}
