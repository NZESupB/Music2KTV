package com.music2ktv.ui.ktv

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.engine.io.PlaybackControlDefaults
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.components.ButtonSize
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassStepper
import com.music2ktv.ui.components.ToggleCapsuleButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.displayName
import com.music2ktv.ui.formatOffsetMs
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionAnimatedVisibility
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.theme.tabularNumbers

@Composable
internal fun KtvQuickSettingsPanel(
    visible: Boolean,
    active: Boolean,
    state: KtvUiState,
    actions: KtvActions,
    onClose: () -> Unit,
    onPhone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val playback = state.playback
    val settings = state.settings
    val lyric = state.lyric
    val isTouch = LocalIsTouch.current
    MotionAnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter =
            fadeIn(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, true)) +
                slideInHorizontally(MotionTokens.tweenSpec(220, MotionTokens.Emphasized, true)) { it / 2 },
        exit =
            fadeOut(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, true)) +
                slideOutHorizontally(MotionTokens.tweenSpec(MotionTokens.FAST_MS, MotionTokens.Accelerate, true)) { it / 2 },
    ) {
        val quickActive = active && visible
        val offsetWidth = if (isTouch) 76.dp else 68.dp
        CompositionLocalProvider(LocalPageActive provides quickActive) {
            val focus = rememberFocusOn(visible)
            GlassPanel(Modifier.width(332.dp).blockFocusWhen(!quickActive), style = GlassStyles.Sheet) {
                Column(
                    Modifier.padding(horizontal = UiTokens.SheetPadding, vertical = 14.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("快捷设置", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        CapsuleButton("关闭", onClose, size = ButtonSize.Compact)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ToggleCapsuleButton(
                            checked = playback.vocalCut,
                            onCheckedChange = actions.setVocalCut,
                            modifier = Modifier.weight(1f).focusRequester(focus),
                            enabledLabel = "消人声 · 开",
                            disabledLabel = "原唱",
                            size = ButtonSize.Regular,
                        )
                        ToggleCapsuleButton(
                            checked = settings.showTranslation,
                            onCheckedChange = actions.setShowTranslation,
                            modifier = Modifier.weight(1f),
                            enabledLabel = "翻译 · 开",
                            disabledLabel = "翻译 · 关",
                            size = ButtonSize.Regular,
                        )
                    }
                    Text(
                        playback.vocalStatus,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.InkDim,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CapsuleButton(
                            "轻度 · 75%",
                            { actions.setVocalCutStrength(PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH) },
                            Modifier.weight(1f),
                            selected = playback.vocalStrength == PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH,
                        )
                        CapsuleButton(
                            "标准 · 100%",
                            { actions.setVocalCutStrength(PlaybackControlDefaults.VOCAL_CUT_FULL_STRENGTH) },
                            Modifier.weight(1f),
                            selected = playback.vocalStrength == PlaybackControlDefaults.VOCAL_CUT_FULL_STRENGTH,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "字号",
                            style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                            modifier = Modifier.weight(1f),
                        )
                        GlassStepper(
                            value = "${settings.lyricFontSizeSp}sp",
                            onDecrease = { actions.setLyricFontSize(settings.lyricFontSizeSp - LyricLayoutMetrics.FONT_SIZE_STEP_SP) },
                            onIncrease = { actions.setLyricFontSize(settings.lyricFontSizeSp + LyricLayoutMetrics.FONT_SIZE_STEP_SP) },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CapsuleButton("字体 · ${settings.lyricFont.displayName()}", actions.cycleLyricFont, Modifier.weight(1f))
                        CapsuleButton("换一个歌词", actions.nextLyricCandidate, Modifier.weight(1f))
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "偏移 ${formatOffsetMs(lyric.offsetMs)}",
                            style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                            modifier = Modifier.weight(1f),
                        )
                        GlassStepper(
                            value = "",
                            onDecrease = { actions.offsetLyricsBy(-PlaybackControlDefaults.LYRIC_OFFSET_STEP_MS) },
                            onIncrease = { actions.offsetLyricsBy(PlaybackControlDefaults.LYRIC_OFFSET_STEP_MS) },
                            decreaseLabel = "−100ms",
                            increaseLabel = "+100ms",
                            buttonWidth = offsetWidth,
                            valueMinWidth = 0.dp,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CapsuleButton("重新查找歌词", actions.refreshLyrics, Modifier.weight(1f))
                        CapsuleButton("手机点歌", onPhone, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
