package com.music2ktv.engine.ktv

import com.music2ktv.engine.lyrics.Lyrics

/** 纯文本歌词切源重置、页数变化夹紧与翻页状态。 */
data class PlainLyricPagingState(
    val songId: Long? = null,
    val selectedCandidate: Int = 0,
    val lyrics: Lyrics = Lyrics.EMPTY,
    val pageCount: Int = 0,
    val pageIndex: Int = 0,
) {
    val active: Boolean get() = !lyrics.synced && pageCount > 0

    val shownPageNumber: Int get() = if (pageCount <= 0) 0 else (pageIndex + 1).coerceIn(1, pageCount)

    fun syncSource(
        songId: Long?,
        selectedCandidate: Int,
        lyrics: Lyrics,
    ): PlainLyricPagingState {
        if (this.songId == songId && this.selectedCandidate == selectedCandidate && this.lyrics == lyrics) {
            return this
        }
        return PlainLyricPagingState(songId = songId, selectedCandidate = selectedCandidate, lyrics = lyrics)
    }

    fun updatePageCount(reportedCount: Int): PlainLyricPagingState {
        val safeCount = if (lyrics.synced || lyrics.lines.isEmpty()) 0 else reportedCount.coerceAtLeast(0)
        val clampedIndex = if (safeCount <= 0) 0 else pageIndex.coerceIn(0, safeCount - 1)
        if (safeCount == pageCount && clampedIndex == pageIndex) return this
        return copy(pageCount = safeCount, pageIndex = clampedIndex)
    }

    fun step(delta: Int): PlainLyricPagingState {
        if (!active || delta == 0) return this
        val next = (pageIndex + delta).coerceIn(0, pageCount - 1)
        return if (next == pageIndex) this else copy(pageIndex = next)
    }
}
