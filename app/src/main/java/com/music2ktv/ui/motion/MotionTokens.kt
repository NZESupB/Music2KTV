package com.music2ktv.ui.motion

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * 全局动效开关：由应用设置（settings.animations）与系统动画缩放（ANIMATOR_DURATION_SCALE > 0）共同门控。
 * 任一层关闭时全站过渡自动退化为零时长直切，保障低端 TV 与无障碍减少动画偏好。
 */
val LocalMotionEnabled = staticCompositionLocalOf { true }

/**
 * 标记当前页面/浮层分支是否处于激活目标态（非退场过渡中）。
 * [com.music2ktv.ui.components.rememberFocusOn] 仅在此为 true 时请求焦点，防止退场页抢焦点。
 */
val LocalPageActive = compositionLocalOf { true }

/** 全站克制、短时长的合成层动效令牌。 */
object MotionTokens {
    /** 入场、聚焦、弹层展开、按压回弹（起步快、收尾柔）。 */
    val Decelerate: Easing = CubicBezierEasing(0.0f, 0.0f, 0.2f, 1.0f)

    /** 退场、弹层关闭、旧页淡出（干脆利落不留尾）。 */
    val Accelerate: Easing = CubicBezierEasing(0.4f, 0.0f, 1.0f, 1.0f)

    /** 页面切换位移、KTV 全屏过渡、侧抽屉滑入、队列重排。 */
    val Emphasized: Easing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)

    const val MICRO_MS = 110
    const val FAST_MS = 150
    const val MEDIUM_MS = 200
    const val EMPHASIZED_MS = 240

    fun duration(
        baseMs: Int,
        enabled: Boolean,
    ): Int = if (enabled) baseMs else 0

    fun <T> tweenSpec(
        baseMs: Int,
        easing: Easing = Decelerate,
        enabled: Boolean,
    ): FiniteAnimationSpec<T> = if (enabled) tween(durationMillis = baseMs, easing = easing) else snap()
}

/** 读取系统全局动画时长缩放；异常或不可读时按 1f（允许动画）处理。 */
fun readSystemAnimatorScale(context: Context): Float =
    runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }.getOrDefault(1f)

/** 跟踪系统是否允许动画，在 Activity 回到前台时自动刷新。 */
@Composable
fun rememberSystemMotionAllowed(): Boolean {
    val context = LocalContext.current
    var allowed by remember(context) { mutableStateOf(readSystemAnimatorScale(context) > 0f) }
    LifecycleResumeEffect(context) {
        allowed = readSystemAnimatorScale(context) > 0f
        onPauseOrDispose { }
    }
    return allowed
}

/**
 * 仅在 [blocked] 为 true 时阻断整棵子树的遥控器焦点进入（用于退场页与弹窗底层防穿透）。
 * 注意：绝不对激活态容器写入 `canFocus = true`，否则会覆盖 `LazyColumn` 等 `focusGroup` 默认的
 * `canFocus = false`，导致容器本身吃掉 D-pad 焦点。
 */
fun Modifier.blockFocusWhen(blocked: Boolean): Modifier =
    if (blocked) {
        this
            .focusProperties {
                canFocus = false
                onEnter = { cancelFocusChange() }
            }.focusGroup()
    } else {
        this
    }
