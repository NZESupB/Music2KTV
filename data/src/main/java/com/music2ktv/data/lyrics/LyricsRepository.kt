package com.music2ktv.data.lyrics

import android.database.sqlite.SQLiteBlobTooBigException
import android.util.Log
import com.music2ktv.data.db.LyricsDao
import com.music2ktv.data.db.LyricsEntity
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.playback.PlaybackEngine
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.settings.SettingsState
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.engine.lyrics.LrcParser
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.LyricDocumentCodec
import com.music2ktv.engine.lyrics.LyricMatcher
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.engine.lyrics.SongQuery
import com.music2ktv.engine.tags.TagReader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

class LyricsRepository internal constructor(
    private val scope: CoroutineScope,
    private val songFlow: Flow<SongEntity?>,
    private val currentSong: () -> SongEntity?,
    private val openTagFs: suspend (SongEntity) -> SourceFs,
    private val dao: LyricsDao,
    private val currentSettings: () -> SettingsState,
    private val online: OnlineLyrics = OnlineLyrics(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isBlobTooBig: (Throwable) -> Boolean = { it is SQLiteBlobTooBigException },
    private val warnLog: (String, String) -> Unit = { tag, msg -> Log.w(tag, msg) },
) {
    constructor(
        scope: CoroutineScope,
        playback: PlaybackEngine,
        sources: SourceRepository,
        dao: LyricsDao,
        preferences: Preferences,
        online: OnlineLyrics = OnlineLyrics(),
    ) : this(
        scope = scope,
        songFlow = playback.state.map { it.song }.distinctUntilChanged(),
        currentSong = { playback.state.value.song },
        openTagFs = { song -> sources.openFs(sources.config(song.sourceId)) },
        dao = dao,
        currentSettings = { preferences.state.value },
        online = online,
    )

    private val _state = MutableStateFlow(LyricState())
    val state = _state.asStateFlow()
    private val cacheMutex = Mutex()
    private var job: Job? = null

    @Volatile
    private var pendingWrite: Job? = null

    init {
        scope.launch {
            songFlow.distinctUntilChanged().collect { song ->
                job?.cancel()
                if (song == null) {
                    _state.value = LyricState()
                } else {
                    val pending = pendingWrite
                    job = scope.launch { resolve(song, refresh = false, all = false, awaitWrite = pending) }
                }
            }
        }
    }

    fun refresh() {
        val song = currentSong() ?: return
        job?.cancel()
        val pending = pendingWrite
        job = scope.launch { resolve(song, refresh = true, all = false, awaitWrite = pending) }
    }

    fun nextCandidate() {
        val song = currentSong() ?: return
        if (_state.value.loading) return
        if (_state.value.documents.size > 1) {
            val index = (_state.value.selected + 1) % _state.value.documents.size
            _state.update { it.copy(selected = index) }
            launchDbWrite { dao.select(song.id, index) }
        } else {
            job?.cancel()
            val pending = pendingWrite
            job = scope.launch { resolve(song, refresh = true, all = true, awaitWrite = pending) }
        }
    }

    fun offsetBy(deltaMs: Long) {
        val id = _state.value.songId ?: return
        if (_state.value.loading) return
        val offset = (_state.value.offsetMs + deltaMs).coerceIn(-30_000, 30_000)
        _state.update { it.copy(offsetMs = offset) }
        launchDbWrite { dao.offset(id, offset) }
    }

    private fun launchDbWrite(block: suspend () -> Unit) {
        val previous = pendingWrite
        pendingWrite =
            scope.launch {
                previous?.join()
                cacheMutex.withLock { block() }
            }
    }

    private suspend fun resolve(
        song: SongEntity,
        refresh: Boolean,
        all: Boolean,
        awaitWrite: Job? = null,
    ) = withContext(ioDispatcher) {
        _state.value = LyricState(songId = song.id, loading = true)
        awaitWrite?.join()
        val fingerprint = "${song.size}:${song.modifiedMs}"
        val (cached, preservedOffset) = cacheMutex.withLock { readCachedSafely(song.id) }
        val settings = currentSettings()
        if (!refresh && cached != null && isUsableCacheEntry(cached, fingerprint)) {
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
                openTagFs(song).use { fs ->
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
            warnLog("Lyrics", "embedded: ${e.javaClass.simpleName}")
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
                            warnLog("Lyrics", "$provider fetch: ${e.javaClass.simpleName}")
                            failure = "部分在线来源暂不可用"
                        }
                        if (!all && found.isNotEmpty()) break
                    }
                } catch (e: IOException) {
                    failure = "部分在线来源暂不可用"
                    warnLog("Lyrics", "$provider search: ${e.javaClass.simpleName}")
                } catch (e: IllegalArgumentException) {
                    failure = "在线歌词响应格式已变化"
                    warnLog("Lyrics", "$provider format: ${e.javaClass.simpleName}")
                }
                if (!all && found.isNotEmpty()) break
            }
        }
        plainEmbedded?.let { found += it }
        currentCoroutineContext().ensureActive()
        val unique = found.distinctBy { it.candidate.provider to it.candidate.id }
        val selected = if (all && unique.size > 1) 1 else 0
        val offset = cached?.offsetMs ?: preservedOffset
        cacheMutex.withLock { saveCacheIfBounded(song.id, fingerprint, unique, selected, offset) }
        _state.value = LyricState(song.id, unique, selected, offset, message = if (unique.isEmpty()) failure ?: "未找到匹配歌词" else null)
    }

    private fun isUsableCacheEntry(
        cached: LyricsEntity,
        fingerprint: String,
    ): Boolean =
        cached.documents.isNotBlank() &&
            cached.fingerprint == fingerprint &&
            System.currentTimeMillis() - cached.updatedAt < CACHE_TTL_MS

    private suspend fun readCachedSafely(songId: Long): Pair<LyricsEntity?, Long> =
        try {
            val cached = dao.get(songId)
            cached to (cached?.offsetMs ?: 0L)
        } catch (e: RuntimeException) {
            if (!isBlobTooBig(e)) throw e
            // Android SQLite CursorWindow 上限约 2 MB；原子清空超限正文并置失效标记，原地保留 offsetMs 避免取消或失败丢偏移。
            warnLog("Lyrics", "cache row exceeds CursorWindow for song=$songId; clearing documents")
            dao.clearDocuments(songId)
            val preservedOffset = dao.getOffset(songId) ?: 0L
            null to preservedOffset
        }

    private suspend fun saveCacheIfBounded(
        songId: Long,
        fingerprint: String,
        documents: List<LyricDocument>,
        selected: Int,
        offset: Long,
    ) {
        val encoded = LyricDocumentCodec.encode(documents)
        val entity =
            if (utf8ExceedsLimit(encoded, MAX_CACHE_JSON_BYTES)) {
                warnLog("Lyrics", "cache skipped for song=$songId: json exceeds $MAX_CACHE_JSON_BYTES bytes")
                // 保留仅含元信息的有界占位行，确保后续 offsetBy / nextCandidate 可持久化且下次 resolve 必重读原文。
                LyricsEntity(
                    songId = songId,
                    fingerprint = "",
                    documents = CACHE_OMITTED_DOCUMENTS,
                    selected = selected,
                    offsetMs = offset,
                    updatedAt = 0L,
                )
            } else {
                LyricsEntity(songId, fingerprint, encoded, selected, offset, System.currentTimeMillis())
            }
        dao.save(entity)
    }

    companion object {
        internal const val MAX_CACHE_JSON_BYTES = 512 * 1024
        private const val CACHE_TTL_MS = 86_400_000L
        private const val CACHE_OMITTED_DOCUMENTS = ""
    }
}

internal fun utf8ExceedsLimit(
    text: String,
    maxBytes: Int,
): Boolean {
    if (text.length > maxBytes) return true
    if (text.length * 3L <= maxBytes.toLong()) return false
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c.code < 0x80 -> bytes += 1
            c.code < 0x800 -> bytes += 2
            Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                bytes += 4
                i++
            }
            else -> bytes += 3
        }
        if (bytes > maxBytes) return true
        i++
    }
    return false
}
