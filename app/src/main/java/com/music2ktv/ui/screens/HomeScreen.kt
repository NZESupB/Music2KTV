package com.music2ktv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.db.SongRow
import com.music2ktv.ui.AppScreen
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.Badge
import com.music2ktv.ui.components.EmptyHint
import com.music2ktv.ui.components.coverBrush
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.theme.Palette

@Composable
fun HomeScreen(
    vm: MainViewModel,
    focusToken: Int,
    onNavigate: (AppScreen) -> Unit,
) {
    val songCount by vm.songCount.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val recent by vm.recent.collectAsStateWithLifecycle()
    val sources by vm.sources.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()
    val isTouch = LocalIsTouch.current
    val heroFocus = rememberFocusOn(focusToken)

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("今晚想唱点什么？", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            Text("曲库 $songCount 首 · 数据源 ${sources.size} 个", style = MaterialTheme.typography.labelMedium)
        }

        val (label, title, detail, target) =
            when {
                playback.song != null ->
                    HeroText(
                        "${if (playback.playing) "正在演唱" else "继续演唱"} · 已点 ${queue.size} 首",
                        playback.song?.title.orEmpty(),
                        playback.song?.artist ?: "未知歌手",
                        AppScreen.KTV,
                    )
                songCount == 0 -> HeroText("开始使用", "添加数据源", "从 U 盘、WebDAV 网盘或局域网共享导入 mp3 / flac", AppScreen.SOURCES)
                queue.isEmpty() ->
                    HeroText(
                        "已点为空",
                        "去点歌",
                        if (isTouch) "输入歌名或歌手的拼音首字母" else "用遥控器输入歌名或歌手的拼音首字母",
                        AppScreen.PICKER,
                    )
                else -> {
                    val next = queue.first()
                    HeroText("开始演唱 · 已点 ${queue.size} 首", next.title, next.artist ?: "未知歌手", AppScreen.KTV)
                }
            }
        GlassSurface(onClick = {
            if (target ==
                AppScreen.KTV
            ) {
                vm.startPlayback()
            }
            ; onNavigate(target)
        }, modifier = Modifier.fillMaxWidth().height(128.dp).focusRequester(heroFocus)) {
            Column(Modifier.padding(18.dp)) {
                Text(label, style = MaterialTheme.typography.labelMedium)
                Text(title, style = MaterialTheme.typography.displaySmall, maxLines = 1)
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = Palette.InkDim, maxLines = 1)
            }
        }

        Text("最近添加", style = MaterialTheme.typography.titleMedium)
        if (recent.isEmpty()) {
            EmptyHint("还没有歌曲", "添加数据源后会自动扫描", Modifier.fillMaxWidth().height(140.dp))
        } else {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
            ) {
                items(recent, key = { it.id }) { song -> SongCard(song, onClick = { vm.enqueue(song) }) }
            }
        }
    }
}

private data class HeroText(
    val label: String,
    val title: String,
    val detail: String,
    val target: AppScreen,
)

@Composable
private fun SongCard(
    song: SongRow,
    onClick: () -> Unit,
) {
    GlassSurface(onClick = onClick, modifier = Modifier.size(width = 120.dp, height = 132.dp)) {
        Column(Modifier.padding(8.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(66.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(coverBrush(song.title)),
            )
            Spacer(Modifier.height(6.dp))
            Text(song.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(song.artist ?: "未知歌手", style = MaterialTheme.typography.labelMedium, maxLines = 1, modifier = Modifier.weight(1f))
                Badge(song.format)
            }
        }
    }
}
