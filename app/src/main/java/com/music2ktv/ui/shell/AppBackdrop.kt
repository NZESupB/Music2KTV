package com.music2ktv.ui.shell

import androidx.compose.ui.graphics.Color
import com.music2ktv.ui.glass.BackdropSource
import com.music2ktv.ui.glass.Blob
import com.music2ktv.ui.theme.Palette

internal val AppBackdrop =
    BackdropSource.Gradient(
        colors = listOf(Palette.BgTop, Palette.BgBottom, Color(0xFF12324A)),
        blobs =
            listOf(
                Blob(0.18f, 0.30f, 0.30f, Palette.Magenta.copy(alpha = 0.50f)),
                Blob(0.82f, 0.72f, 0.34f, Palette.NeonCyan.copy(alpha = 0.36f)),
                Blob(0.56f, 0.12f, 0.22f, Palette.Violet.copy(alpha = 0.50f)),
                Blob(0.10f, 0.88f, 0.16f, Palette.NeonAmber.copy(alpha = 0.40f)),
            ),
    )

internal val LightBackdrop =
    BackdropSource.Gradient(
        colors = listOf(Palette.Paper, Color(0xFFE8E3FF), Palette.Paper),
        blobs =
            listOf(
                Blob(0.04f, 0.05f, 0.52f, Palette.Magenta.copy(alpha = 0.18f)),
                Blob(0.98f, 0.94f, 0.48f, Palette.NeonCyan.copy(alpha = 0.28f)),
            ),
    )
