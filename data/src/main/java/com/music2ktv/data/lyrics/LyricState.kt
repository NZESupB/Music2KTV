package com.music2ktv.data.lyrics

import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.Lyrics

data class LyricState(
    val songId: Long? = null,
    val documents: List<LyricDocument> = emptyList(),
    val selected: Int = 0,
    /** 正值提前显示，负值延后显示。 */
    val offsetMs: Long = 0,
    val loading: Boolean = false,
    val message: String? = null,
) {
    val document: LyricDocument? get() = documents.getOrNull(selected)
    val lyrics: Lyrics get() = document?.lyrics ?: Lyrics.EMPTY
}
