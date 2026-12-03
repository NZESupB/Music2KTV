package com.music2ktv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.EmptyHint
import com.music2ktv.ui.components.TouchBackButton
import com.music2ktv.ui.components.formatDuration
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.theme.Palette

/** 已点队列：首行为下一首；每行可置顶、移除。 */
@Composable
fun QueueScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
    onPickSongs: () -> Unit,
    onPlay: () -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val primary = rememberFocusOn(focusToken)
    val focusManager = LocalFocusManager.current
    val queue by vm.queue.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TouchBackButton(onBack)
            Text("已点 ${queue.size} 首", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (queue.isNotEmpty()) CapsuleButton("开始演唱", onPlay)
            CapsuleButton("+ 继续点歌", onClick = onPickSongs, modifier = Modifier.focusRequester(primary))
        }
        if (queue.isEmpty()) {
            EmptyHint(
                "还没有点歌",
                if (isTouch) "到「点歌」页搜索歌曲并点按加入队列" else "到「点歌」页用首字母找歌，按 OK 加入队列",
                Modifier.fillMaxSize(),
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                itemsIndexed(queue, key = { _, item -> item.queueId }) { index, item ->
                    GlassPanel(Modifier.fillMaxWidth().height(if (isTouch) 56.dp else 48.dp), style = GlassStyles.Card) {
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                if (item.queueId ==
                                    playback.queueId
                                ) {
                                    "当前"
                                } else if (queue.firstOrNull { it.queueId != playback.queueId }?.queueId ==
                                    item.queueId
                                ) {
                                    "下一首"
                                } else {
                                    "${index + 1}"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (index == 0) Palette.Cyan else Palette.InkDim,
                                modifier = Modifier.width(40.dp),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                                val by = item.singer?.let { " · $it 点" }.orEmpty()
                                Text("${item.artist ?: "未知歌手"}$by", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }
                            Text(formatDuration(item.durationMs), style = MaterialTheme.typography.labelMedium)
                            if (index > 0) {
                                CapsuleButton("置顶", onClick = {
                                    // 首行没有「置顶」：先把焦点移到本行「移除」，随该行一起移到顶部
                                    if (!isTouch) focusManager.moveFocus(FocusDirection.Right)
                                    vm.moveToTop(item)
                                })
                            }
                            CapsuleButton("移除", onClick = {
                                // 先把焦点交给相邻行，否则节点移除后焦点会落到侧栏
                                if (!isTouch && !focusManager.moveFocus(FocusDirection.Down)) focusManager.moveFocus(FocusDirection.Up)
                                vm.removeFromQueue(item)
                            })
                        }
                    }
                }
            }
        }
    }
}
