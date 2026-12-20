package com.music2ktv.data.lyrics

import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.SongQuery

interface LyricProvider {
    val id: String

    fun search(query: SongQuery): List<LyricCandidate>

    fun fetch(candidate: LyricCandidate): LyricDocument?
}
