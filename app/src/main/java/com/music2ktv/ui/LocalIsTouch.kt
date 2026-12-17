package com.music2ktv.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** 是否处于非 TV 的触屏设备；仅控制触摸手势、沉浸栏、返回按钮与交互间距，不再切换老 UI。 */
val LocalIsTouch = staticCompositionLocalOf { false }
