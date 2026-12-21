package com.music2ktv.ui.ktv

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.LyricWord
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.ui.theme.Music2KtvTheme

@Preview(name = "演唱场景 · 同步歌词", widthDp = 1280, heightDp = 720)
@Composable
private fun SyncedKtvScenePreview() {
    Music2KtvTheme {
        KtvScene(
            songTitle = "夜空中最亮的星",
            songArtist = "逃跑计划",
            lyrics =
                Lyrics(
                    lines =
                        listOf(
                            LyricLine(0, 4_000, "夜空中最亮的星"),
                            LyricLine(
                                4_000,
                                8_000,
                                "能否听清",
                                words = listOf(LyricWord(4_000, 6_000, "能否"), LyricWord(6_000, 8_000, "听清")),
                                translation = "Can you hear me?",
                            ),
                            LyricLine(8_000, 12_000, "那仰望的人心底的孤独和叹息"),
                        ),
                    synced = true,
                ),
            positionMs = { 6_000L },
            levels = List(32) { 0f },
            lyricFontSizeSp = 36,
            lyricFont = LyricFont.SANS,
            showTranslation = true,
            animate = false,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Preview(name = "演唱场景 · 纯文本分页", widthDp = 960, heightDp = 540)
@Composable
private fun PlainKtvScenePreview() {
    Music2KtvTheme {
        KtvScene(
            songTitle = "纯文本歌词",
            songArtist = "本地曲库",
            lyrics =
                Lyrics(
                    listOf(
                        LyricLine(0, 0, "沿着熟悉的街道走过每一处风景\n把心里的故事唱给你听"),
                        LyricLine(0, 0, "让旋律记录这一刻的心情"),
                    ),
                    synced = false,
                ),
            positionMs = { 0L },
            levels = List(32) { 0f },
            lyricFontSizeSp = 36,
            lyricFont = LyricFont.SANS,
            showTranslation = true,
            animate = false,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
