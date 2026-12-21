package com.music2ktv.data.lyrics

import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.settings.SettingsState
import com.music2ktv.engine.lyrics.LrcParser
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.LyricMatcher
import com.music2ktv.engine.lyrics.SongQuery
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal class LyricDocumentResolver(
    private val embedded: EmbeddedLyricReader,
    private val online: OnlineLyrics,
    private val warnLog: (String, String) -> Unit,
) {
    data class Result(
        val documents: List<LyricDocument>,
        val hasPrimaryMatch: Boolean,
        val failure: String?,
    )

    suspend fun resolve(
        song: SongEntity,
        settings: SettingsState,
        all: Boolean,
    ): Result {
        val found = ArrayList<LyricDocument>()
        var plainEmbedded: LyricDocument? = null
        var failure: String? = null
        try {
            if (song.hasLyrics) {
                val tags = embedded.read(song)
                val parsed = tags.syncedLyrics ?: tags.lyricsText?.let(LrcParser::parse)
                if (parsed != null && parsed.lines.isNotEmpty()) {
                    val document =
                        LyricDocument(LyricCandidate("embedded", song.id.toString(), song.title, song.artist, song.durationMs), parsed)
                    if (parsed.synced) found += document else plainEmbedded = document
                }
            }
        } catch (exception: IOException) {
            failure = "内嵌歌词读取失败"
            warnLog("Lyrics", "embedded: ${exception.javaClass.simpleName}")
        }
        val query = SongQuery(song.title, song.artist, song.durationMs)
        if (found.isEmpty() || all) {
            for (provider in settings.providerOrder.filter { it in settings.enabledProviders }) {
                currentCoroutineContext().ensureActive()
                try {
                    val candidates = LyricMatcher.rank(query, online.search(provider, query)).filter { it.id.isNotBlank() }.take(3)
                    for (candidate in candidates) {
                        currentCoroutineContext().ensureActive()
                        try {
                            online.fetch(candidate)?.let { found += it }
                        } catch (exception: IOException) {
                            warnLog("Lyrics", "$provider fetch: ${exception.javaClass.simpleName}")
                            failure = "部分在线来源暂不可用"
                        }
                        if (!all && found.isNotEmpty()) break
                    }
                } catch (exception: IOException) {
                    failure = "部分在线来源暂不可用"
                    warnLog("Lyrics", "$provider search: ${exception.javaClass.simpleName}")
                } catch (exception: IllegalArgumentException) {
                    failure = "在线歌词响应格式已变化"
                    warnLog("Lyrics", "$provider format: ${exception.javaClass.simpleName}")
                }
                if (!all && found.isNotEmpty()) break
            }
        }
        val hasPrimaryMatch = found.isNotEmpty()
        plainEmbedded?.let { found += it }
        currentCoroutineContext().ensureActive()
        return Result(found.distinctBy { it.candidate.provider to it.candidate.id }, hasPrimaryMatch, failure)
    }
}
