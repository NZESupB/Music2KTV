package com.music2ktv.ui.queue

import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.playback.PlaybackState

data class QueueUiState(
    val queue: List<QueueRow> = emptyList(),
    val playback: PlaybackState = PlaybackState(),
) {
    val nextSong: QueueRow? get() = playback.nextSong(queue)
}

data class QueueActions(
    val moveToTop: (QueueRow) -> Unit = {},
    val removeFromQueue: (QueueRow) -> Unit = {},
)
