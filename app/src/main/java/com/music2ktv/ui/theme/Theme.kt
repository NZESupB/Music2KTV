package com.music2ktv.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme

/** 全局色板。玻璃层本身只用白/黑叠加，品牌色只出现在强调、焦点和歌词染色上。 */
object Palette {
    val BgTop = Color(0xFF1C1046)
    val BgBottom = Color(0xFF0B0820)
    val Violet = Color(0xFF6A3CFF)
    val Magenta = Color(0xFFFF4FD8)
    val Cyan = Color(0xFF3FE0FF)
    val Amber = Color(0xFFFFB84F)

    /** 玻璃上的正文；比纯白略暖，远距离观看不刺眼。 */
    val Ink = Color(0xFFF5F3FF)
    val InkDim = Color(0xFFC9C4E6)

    /** 错误与危险操作提示。 */
    val Danger = Color(0xFFFF7A8A)
}

private val noFontPadding = PlatformTextStyle(includeFontPadding = false)

private val typography =
    Typography(
        displaySmall =
            TextStyle(
                fontSize = 34.sp,
                lineHeight = 40.sp,
                fontWeight = FontWeight.Bold,
                color = Palette.Ink,
                platformStyle = noFontPadding,
            ),
        titleLarge =
            TextStyle(
                fontSize = 22.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.SemiBold,
                color = Palette.Ink,
                platformStyle = noFontPadding,
            ),
        titleMedium =
            TextStyle(
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium,
                color = Palette.Ink,
                platformStyle = noFontPadding,
            ),
        bodyLarge =
            TextStyle(
                fontSize = 16.sp,
                lineHeight = 22.sp,
                color = Palette.Ink,
                platformStyle = noFontPadding,
            ),
        bodyMedium =
            TextStyle(
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = Palette.Ink,
                platformStyle = noFontPadding,
            ),
        labelMedium =
            TextStyle(
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = Palette.InkDim,
                platformStyle = noFontPadding,
            ),
    )

/** 动态数值使用等宽数字排版，防止字号、百分比、时长与速度变化时邻近按钮左右抖动。 */
fun TextStyle.tabularNumbers(): TextStyle = copy(fontFeatureSettings = "tnum")

@Composable
fun Music2KtvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme =
            darkColorScheme(
                primary = Palette.Magenta,
                secondary = Palette.Cyan,
                background = Palette.BgBottom,
                surface = Palette.BgTop,
                onSurface = Palette.Ink,
                onBackground = Palette.Ink,
            ),
        typography = typography,
        content = content,
    )
}
