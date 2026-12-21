package com.music2ktv.ui.ktv

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics

internal fun LyricFont.fontFamily(): FontFamily =
    when (this) {
        LyricFont.SANS -> FontFamily.SansSerif
        LyricFont.SERIF -> FontFamily.Serif
        LyricFont.MONOSPACE -> FontFamily.Monospace
    }

internal fun lyricTextStyle(
    fontSizeSp: Float,
    fontFamily: FontFamily,
    fontWeight: FontWeight,
): TextStyle =
    TextStyle(
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * LyricLayoutMetrics.LINE_HEIGHT_FACTOR).sp,
        fontWeight = fontWeight,
        fontFamily = fontFamily,
    )

internal fun translationTextStyle(
    fontSizeSp: Float,
    fontFamily: FontFamily,
): TextStyle =
    TextStyle(
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * 1.28f).sp,
        fontFamily = fontFamily,
    )
