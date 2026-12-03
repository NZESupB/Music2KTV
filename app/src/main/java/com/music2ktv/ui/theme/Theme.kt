package com.music2ktv.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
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

private val typography =
    Typography(
        displaySmall = TextStyle(fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Palette.Ink),
        titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.Ink),
        titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Palette.Ink),
        bodyLarge = TextStyle(fontSize = 16.sp, color = Palette.Ink),
        bodyMedium = TextStyle(fontSize = 14.sp, color = Palette.Ink),
        labelMedium = TextStyle(fontSize = 12.sp, color = Palette.InkDim),
    )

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
