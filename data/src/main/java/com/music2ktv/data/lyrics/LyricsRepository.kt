package com.music2ktv.data.lyrics

import android.util.Log
import com.music2ktv.data.db.LyricsDao
import com.music2ktv.data.db.LyricsEntity
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.playback.PlaybackEngine
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.engine.lyrics.LrcParser
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.LyricDocumentCodec
import com.music2ktv.engine.lyrics.LyricMatcher
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.engine.lyrics.SongQuery
import com.music2ktv.engine.tags.TagReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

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

class LyricsRepository(
    private val scope: CoroutineScope,
    private val playback: PlaybackEngine,
    private val sources: SourceRepository,
    private val dao: LyricsDao,
    private val preferences: Preferences,
    private val online: OnlineLyrics = OnlineLyrics(),
) {
    private val _state = MutableStateFlow(LyricState())
    val state = _state.asStateFlow()
    private var job: Job? = null

    init {
        scope.launch {
            playback.state.map { it.song }.distinctUntilChanged().collect { song ->
                job?.cancel()
                if (song == null) {
                    _state.value = LyricState()
                } else {
                    job = scope.launch { resolve(song, refresh = false, all = false) }
                }
            }
        }
    }

    fun refresh() {
        val song = playback.state.value.song ?: return
        job?.cancel()
        job = scope.launch { resolve(song, refresh = true, all = false) }
    }

    fun nextCandidate() {
        val song = playback.state.value.song ?: return
        if (_state.value.loading) return
        if (_state.value.documents.size > 1) {
            val index = (_state.value.selected + 1) % _state.value.documents.size
            _state.update { it.copy(selected = index) }
            scope.launch { dao.select(song.id, index) }
        } else {
            job?.cancel()
            job = scope.launch { resolve(song, refresh = true, all = true) }
        }
    }

    fun offsetBy(deltaMs: Long) {
        val id = _state.value.songId ?: return
        if (_state.value.loading) return
        val offset = (_state.value.offsetMs + deltaMs).coerceIn(-30_000, 30_000)
        _state.update { it.copy(offsetMs = offset) }
        scope.launch { dao.offset(id, offset) }
    }

    private suspend fun resolve(
        song: SongEntity,
        refresh: Boolean,
        all: Boolean,
    ) = withContext(Dispatchers.IO) {
        _state.value = LyricState(songId = song.id, loading = true)
        val fingerprint = "${song.size}:${song.modifiedMs}"
        val cached = dao.get(song.id)
        val settings = preferences.state.value
        if (!refresh && cached?.fingerprint == fingerprint && System.currentTimeMillis() - cached.updatedAt < 86_400_000) {
            val documents = LyricDocumentCodec.decode(cached.documents)
            val chosen = documents.getOrNull(cached.selected)
            if (chosen == null || chosen.candidate.provider == "embedded" || chosen.candidate.provider in settings.enabledProviders) {
                _state.value =
                    LyricState(song.id, documents, cached.selected.coerceIn(0, (documents.size - 1).coerceAtLeast(0)), cached.offsetMs)
                return@withContext
            }
        }
        val found = ArrayList<LyricDocument>()
        var plainEmbedded: LyricDocument? = null
        var failure: String? = null
        try {
            if (song.hasLyrics) {
                val config = sources.config(song.sourceId)
                sources.openFs(config).use { fs ->
                    val tags = TagReader.read(fs.openRandomAccess(song.path, song.size), song.path.substringAfterLast('/'))
                    val parsed = tags.syncedLyrics ?: tags.lyricsText?.let(LrcParser::parse)
                    if (parsed != null && parsed.lines.isNotEmpty()) {
                        val document =
                            LyricDocument(LyricCandidate("embedded", song.id.toString(), song.title, song.artist, song.durationMs), parsed)
                        if (parsed.synced) found += document else plainEmbedded = document
                    }
                }
            }
        } catch (e: IOException) {
            failure = "内嵌歌词读取失败"
            Log.w("Lyrics", "embedded: ${e.javaClass.simpleName}")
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
                        } catch (e: IOException) {
                            Log.w("Lyrics", "$provider fetch: ${e.javaClass.simpleName}")
                            failure = "部分在线来源暂不可用"
                        }
                        if (!all && found.isNotEmpty()) break
                    }
                } catch (e: IOException) {
                    failure = "部分在线来源暂不可用"
                    Log.w("Lyrics", "$provider search: ${e.javaClass.simpleName}")
                } catch (e: IllegalArgumentException) {
                    failure = "在线歌词响应格式已变化"
                    Log.w("Lyrics", "$provider format: ${e.javaClass.simpleName}")
                }
                if (!all && found.isNotEmpty()) break
            }
        }
        plainEmbedded?.let { found += it }
        currentCoroutineContext().ensureActive()
        val unique = found.distinctBy { it.candidate.provider to it.candidate.id }
        val selected = if (all && unique.size > 1) 1 else 0
        val offset = cached?.offsetMs ?: 0
        dao.save(LyricsEntity(song.id, fingerprint, LyricDocumentCodec.encode(unique), selected, offset, System.currentTimeMillis()))
        _state.value = LyricState(song.id, unique, selected, offset, message = if (unique.isEmpty()) failure ?: "未找到匹配歌词" else null)
    }
}
