package com.music2ktv.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** 是否处于触屏设备（具备触摸屏且非 Android TV leanback）。 */
val LocalIsTouch = staticCompositionLocalOf { false }
