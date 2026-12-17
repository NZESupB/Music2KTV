package com.music2ktv.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import androidx.tv.material3.lightColorScheme

val LocalLightTheme = staticCompositionLocalOf { false }

/** 全局色板。玻璃层本身只用白/黑叠加，品牌色只出现在强调、焦点和歌词染色上。 */
object Palette {
    val BgTop = Color(0xFF1C1046)
    val BgBottom = Color(0xFF0B0820)
    val Violet = Color(0xFF6A3CFF)
    val Magenta = Color(0xFFFF4FD8)
    val NeonCyan = Color(0xFF3FE0FF)
    val NeonAmber = Color(0xFFFFB84F)
    val Cyan @Composable get() = if (LocalLightTheme.current) Color(0xFF005E73) else NeonCyan
    val Amber @Composable get() = if (LocalLightTheme.current) Color(0xFF884516) else NeonAmber

    /** 玻璃上的正文；比纯白略暖，远距离观看不刺眼。 */
    val Paper = Color(0xFFF5F3FF)
    val Ink @Composable get() = if (LocalLightTheme.current) BgTop else Paper
    val InkDim @Composable get() = if (LocalLightTheme.current) Color(0xFF554D74) else Color(0xFFC9C4E6)

    /** 错误与危险操作提示。 */
    val Danger @Composable get() = if (LocalLightTheme.current) Color(0xFFA3253F) else Color(0xFFFF7A8A)
}

private val noFontPadding = PlatformTextStyle(includeFontPadding = false)

private fun typography(
    ink: Color,
    dim: Color,
) = Typography(
    displaySmall =
        TextStyle(
            fontSize = 34.sp,
            lineHeight = 40.sp,
            fontWeight = FontWeight.Bold,
            color = ink,
            platformStyle = noFontPadding,
        ),
    titleLarge =
        TextStyle(
            fontSize = 22.sp,
            lineHeight = 28.sp,
            fontWeight = FontWeight.SemiBold,
            color = ink,
            platformStyle = noFontPadding,
        ),
    titleMedium =
        TextStyle(
            fontSize = 16.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.Medium,
            color = ink,
            platformStyle = noFontPadding,
        ),
    bodyLarge =
        TextStyle(
            fontSize = 16.sp,
            lineHeight = 22.sp,
            color = ink,
            platformStyle = noFontPadding,
        ),
    bodyMedium =
        TextStyle(
            fontSize = 14.sp,
            lineHeight = 20.sp,
            color = ink,
            platformStyle = noFontPadding,
        ),
    labelMedium =
        TextStyle(
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = dim,
            platformStyle = noFontPadding,
        ),
)

/** 动态数值使用等宽数字排版，防止字号、百分比、时长与速度变化时邻近按钮左右抖动。 */
fun TextStyle.tabularNumbers(): TextStyle = copy(fontFeatureSettings = "tnum")

@Composable
fun Music2KtvTheme(
    light: Boolean = false,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalLightTheme provides light) {
        MaterialTheme(
            colorScheme =
                if (light) {
                    lightColorScheme(
                        primary = Color(0xFF9A1D76),
                        secondary = Palette.Cyan,
                        background = Palette.Paper,
                        surface = Palette.Paper,
                        onSurface = Palette.Ink,
                        onBackground = Palette.Ink,
                    )
                } else {
                    darkColorScheme(
                        primary = Palette.Magenta,
                        secondary = Palette.Cyan,
                        background = Palette.BgBottom,
                        surface = Palette.BgTop,
                        onSurface = Palette.Ink,
                        onBackground = Palette.Ink,
                    )
                },
            typography = typography(Palette.Ink, Palette.InkDim),
            content = content,
        )
    }
}
