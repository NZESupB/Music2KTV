package com.music2ktv.ui.motion

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

@Composable
fun MotionAnimatedVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enter: EnterTransition =
        fadeIn(MotionTokens.tweenSpec(150, MotionTokens.Decelerate, true)) +
            expandVertically(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, true)),
    exit: ExitTransition =
        fadeOut(MotionTokens.tweenSpec(120, MotionTokens.Accelerate, true)) +
            shrinkVertically(MotionTokens.tweenSpec(140, MotionTokens.Accelerate, true)),
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    val motion = LocalMotionEnabled.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (motion) enter else EnterTransition.None,
        exit = if (motion) exit else ExitTransition.None,
        content = content,
    )
}

@Composable
fun <T : Any> rememberLastNonNull(value: T?): T? {
    var lastValue by remember { mutableStateOf<T?>(null) }
    if (value != null) lastValue = value
    return value ?: lastValue
}
