package com.music2ktv.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music2ktv.ui.glass.GlassStyles

// 六组占位色板与 assets/phone/style.css 同步维护。
private val skies =
    listOf(
        listOf(Color(0xFF182565), Color(0xFFC05990), Color(0xFFFFB890)),
        listOf(Color(0xFF2363A0), Color(0xFF7DCADA), Color(0xFFFFECBC)),
        listOf(Color(0xFF143E45), Color(0xFF43847B), Color(0xFFFFBD67)),
        listOf(Color(0xFF563681), Color(0xFFE4629E), Color(0xFFFFD09A)),
        listOf(Color(0xFF3C0D32), Color(0xFFB42B4F), Color(0xFFFF9961)),
        listOf(Color(0xFFC85D38), Color(0xFFFFA451), Color(0xFFFFFABB)),
    )

@Composable
fun SongArt(
    songId: Long,
    side: Dp = 40.dp,
) {
    androidx.compose.foundation.layout.Spacer(
        Modifier.size(side).clip(GlassStyles.Key.shape).drawWithCache {
            val variant = (songId % skies.size).toInt()
            val colors = skies[variant]
            val sky = Brush.verticalGradient(colors, endY = size.height * 0.8f)
            val sun = Offset(size.width * (if (variant % 2 == 0) 0.35f else 0.7f), size.height * 0.33f)
            val hills =
                Path().apply {
                    moveTo(0f, size.height * 0.6f)
                    lineTo(size.width * 0.3f, size.height * 0.73f)
                    lineTo(size.width * 0.7f, size.height * 0.5f)
                    lineTo(size.width, size.height * 0.65f)
                    lineTo(size.width, size.height)
                    lineTo(0f, size.height)
                    close()
                }
            onDrawBehind {
                drawRect(sky)
                drawCircle(Color(0xFFFFF5D9), size.width * 0.12f, sun)
                drawPath(hills, colors.first(), alpha = 0.66f)
                drawCircle(colors.first(), size.width, Offset(0f, size.height * 1.64f))
            }
        },
    )
}
