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
    private val offsetGuard = Any()
    private var job: Job? = null
    private var trackedSongId: Long? = null
    private var resolveGeneration = 0L
    private var inFlightResolveGen: Long? = null
    private val queuedOffsetDeltas = ArrayList<Long>()

    @Volatile
    private var pendingWrite: Job? = null

    init {
        scope.launch {
            songFlow.distinctUntilChanged().collect { song ->
                scheduleResolve(song, refresh = false, all = false)
            }
        }
    }

    fun refresh() {
        val song = currentSong() ?: return
        scheduleResolve(song, refresh = true, all = false)
    }

    fun nextCandidate() {
        val song = currentSong() ?: return
        val busy = synchronized(offsetGuard) { inFlightResolveGen != null } || _state.value.loading
        if (busy) return
        if (_state.value.documents.size > 1) {
            val index = (_state.value.selected + 1) % _state.value.documents.size
            _state.update { it.copy(selected = index) }
            launchDbWrite { dao.select(song.id, index) }
        } else {
            scheduleResolve(song, refresh = true, all = true)
        }
    }

    fun offsetBy(deltaMs: Long) {
        val queuedSongId: Long?
        val immediateTarget: Pair<Long, Long>?
        synchronized(offsetGuard) {
            val songId = trackedSongId ?: _state.value.songId ?: currentSong()?.id ?: return
            val current = _state.value
            if (inFlightResolveGen != null || current.loading || current.songId != songId) {
                // 加载中或等待调度时将偏移调整入队，由当次 resolve 收尾合并提交，避免静默丢指令或被旧偏移覆盖
                queuedOffsetDeltas += deltaMs
                queuedSongId = songId
                immediateTarget = null
            } else {
                val next = (current.offsetMs + deltaMs).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
                _state.update { if (it.songId == songId) it.copy(offsetMs = next) else it }
                queuedSongId = null
                immediateTarget = songId to next
            }
        }
        if (queuedSongId != null) {
            _state.update { state ->
                if (state.songId == queuedSongId) {
                    state.copy(offsetMs = (state.offsetMs + deltaMs).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS))
                } else {
                    state
                }
            }
            return
        }
        immediateTarget?.let { (id, offset) ->
            launchDbWrite { dao.offset(id, offset) }
        }
    }

    private fun scheduleResolve(
        song: SongEntity?,
        refresh: Boolean,
        all: Boolean,
    ) {
        job?.cancel()
        if (song == null) {
            synchronized(offsetGuard) {
                trackedSongId = null
                resolveGeneration += 1L
                inFlightResolveGen = null
                queuedOffsetDeltas.clear()
            }
            _state.value = LyricState()
            return
        }
        val gen =
            synchronized(offsetGuard) {
                if (trackedSongId != song.id) {
                    queuedOffsetDeltas.clear()
                }
                trackedSongId = song.id
                resolveGeneration += 1L
                inFlightResolveGen = resolveGeneration
                resolveGeneration
            }
        val pending = pendingWrite
        job = scope.launch { resolve(song, refresh = refresh, all = all, generation = gen, awaitWrite = pending) }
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
        generation: Long,
        awaitWrite: Job? = null,
    ) = withContext(ioDispatcher) {
        try {
            synchronized(offsetGuard) {
                if (resolveGeneration != generation || trackedSongId != song.id) return@withContext
                val current = _state.value
                val tentativeOffset = if (current.songId == song.id) current.offsetMs else 0L
                _state.value = LyricState(songId = song.id, offsetMs = tentativeOffset, loading = true)
            }
            awaitWrite?.join()
            val fingerprint = "${song.size}:${song.modifiedMs}"
            val (cached, preservedOffset) = cacheMutex.withLock { readCachedSafely(song.id) }
            synchronized(offsetGuard) {
                if (resolveGeneration == generation && trackedSongId == song.id) {
                    val previewOffset = applyDeltas(cached?.offsetMs ?: preservedOffset, queuedOffsetDeltas)
                    _state.update { if (it.songId == song.id && it.loading) it.copy(offsetMs = previewOffset) else it }
                }
            }
            val settings = currentSettings()
            if (!refresh && cached != null && isUsableCacheEntry(cached, fingerprint)) {
                val documents = LyricDocumentCodec.decode(cached.documents)
                val chosen = documents.getOrNull(cached.selected)
                if (chosen == null || chosen.candidate.provider == "embedded" || chosen.candidate.provider in settings.enabledProviders) {
                    val selected = cached.selected.coerceIn(0, (documents.size - 1).coerceAtLeast(0))
                    commitResolved(
                        songId = song.id,
                        generation = generation,
                        baseOffset = cached.offsetMs,
                        persistInitial = { committed ->
                            if (committed != cached.offsetMs) {
                                dao.offset(song.id, committed)
                            }
                        },
                        buildState = { committed -> LyricState(song.id, documents, selected, committed) },
                    )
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
                                LyricDocument(
                                    LyricCandidate("embedded", song.id.toString(), song.title, song.artist, song.durationMs),
                                    parsed,
                                )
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
            val preservedValidDocs =
                if (unique.isEmpty() && failure != null) {
                    decodeReusableCachedDocs(cached, fingerprint)
                } else {
                    null
                }
            val initialBaseOffset = cached?.offsetMs ?: preservedOffset
            commitResolved(
                songId = song.id,
                generation = generation,
                baseOffset = initialBaseOffset,
                persistInitial = { committed ->
                    when {
                        preservedValidDocs != null -> dao.offset(song.id, committed)
                        // 临时失败且无可用缓存正文时不得写入 "[]"+匹配指纹，维持失效占位行并保住偏移
                        unique.isEmpty() && failure != null -> dao.save(omittedCacheEntity(song.id, selected = 0, offset = committed))
                        else -> saveCacheIfBounded(song.id, fingerprint, unique, selected, committed)
                    }
                },
                buildState = { committed ->
                    if (preservedValidDocs != null) {
                        val clampedSelected = cached!!.selected.coerceIn(0, preservedValidDocs.lastIndex)
                        LyricState(song.id, preservedValidDocs, clampedSelected, committed, message = failure)
                    } else {
                        LyricState(
                            song.id,
                            unique,
                            selected,
                            committed,
                            message = if (unique.isEmpty()) failure ?: "未找到匹配歌词" else null,
                        )
                    }
                },
            )
        } finally {
            synchronized(offsetGuard) {
                if (inFlightResolveGen == generation) {
                    inFlightResolveGen = null
                }
            }
        }
    }

    private suspend fun commitResolved(
        songId: Long,
        generation: Long,
        baseOffset: Long,
        persistInitial: suspend (Long) -> Unit,
        buildState: (Long) -> LyricState,
    ) {
        pendingWrite?.join()
        cacheMutex.withLock {
            val latestDbOffset = dao.getOffset(songId) ?: baseOffset
            val firstDeltas =
                synchronized(offsetGuard) {
                    if (resolveGeneration != generation || trackedSongId != songId) return@withLock
                    val copy = queuedOffsetDeltas.toList()
                    queuedOffsetDeltas.clear()
                    copy
                }
            var committedOffset = applyDeltas(latestDbOffset, firstDeltas)
            persistInitial(committedOffset)
            while (true) {
                val extraDeltas =
                    synchronized(offsetGuard) {
                        if (resolveGeneration != generation || trackedSongId != songId) return@withLock
                        if (queuedOffsetDeltas.isEmpty()) {
                            inFlightResolveGen = null
                            _state.value = buildState(committedOffset)
                            return@withLock
                        }
                        val copy = queuedOffsetDeltas.toList()
                        queuedOffsetDeltas.clear()
                        copy
                    }
                committedOffset = applyDeltas(committedOffset, extraDeltas)
                dao.offset(songId, committedOffset)
            }
        }
    }

    private fun applyDeltas(
        baseOffset: Long,
        deltas: List<Long>,
    ): Long {
        var offset = baseOffset.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        for (delta in deltas) {
            offset = (offset + delta).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        }
        return offset
    }

    private fun decodeReusableCachedDocs(
        cached: LyricsEntity?,
        fingerprint: String,
    ): List<LyricDocument>? {
        if (cached == null || cached.fingerprint != fingerprint || cached.documents.isBlank() || cached.documents == "[]") {
            return null
        }
        val decoded = LyricDocumentCodec.decode(cached.documents)
        return decoded.takeIf { it.isNotEmpty() }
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
                omittedCacheEntity(songId, selected, offset)
            } else {
                LyricsEntity(songId, fingerprint, encoded, selected, offset, System.currentTimeMillis())
            }
        dao.save(entity)
    }

    private fun omittedCacheEntity(
        songId: Long,
        selected: Int,
        offset: Long,
    ) = LyricsEntity(
        songId = songId,
        fingerprint = "",
        documents = CACHE_OMITTED_DOCUMENTS,
        selected = selected,
        offsetMs = offset,
        updatedAt = 0L,
    )

    companion object {
        internal const val MAX_CACHE_JSON_BYTES = 512 * 1024
        private const val CACHE_TTL_MS = 86_400_000L
        private const val CACHE_OMITTED_DOCUMENTS = ""
        private const val MIN_OFFSET_MS = -30_000L
        private const val MAX_OFFSET_MS = 30_000L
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
