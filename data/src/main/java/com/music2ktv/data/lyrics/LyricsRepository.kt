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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    private val lock = Any()
    private val songMutexes = HashMap<Long, Mutex>()
    private val songWriteJobs = HashMap<Long, Job>()
    private val pendingOffsets = HashMap<Long, MutableList<Long>>()
    private var job: Job? = null
    private var activeSongId: Long? = null
    private var activeGeneration = 0L
    private var inFlightGeneration: Long? = null

    init {
        scope.launch {
            songFlow.distinctUntilChanged().collect { song ->
                scheduleResolve(song, refresh = false, all = false)
            }
        }
    }

    private fun songMutex(songId: Long): Mutex = synchronized(lock) { songMutexes.getOrPut(songId) { Mutex() } }

    fun refresh() {
        val song = currentSong() ?: return
        scheduleResolve(song, refresh = true, all = false)
    }

    fun nextCandidate() {
        val action =
            synchronized(lock) {
                val song = currentSong() ?: return
                if (inFlightGeneration != null || _state.value.loading) return
                val current = _state.value
                if (current.songId == song.id && current.documents.size > 1) {
                    val index = (current.selected + 1) % current.documents.size
                    _state.value = current.copy(selected = index)
                    song to index
                } else {
                    song to null
                }
            }
        val (song, nextIndex) = action
        if (nextIndex != null) {
            enqueueSongWrite(song.id) {
                songMutex(song.id).withLock {
                    withContext(NonCancellable) {
                        dao.select(song.id, nextIndex)
                    }
                }
            }
        } else {
            scheduleResolve(song, refresh = true, all = true)
        }
    }

    fun offsetBy(deltaMs: Long) {
        val targetSongId =
            synchronized(lock) {
                val songId = activeSongId ?: _state.value.songId ?: currentSong()?.id ?: return
                pendingOffsets.getOrPut(songId) { ArrayList() }.add(deltaMs)
                if (_state.value.songId == songId) {
                    val next = (_state.value.offsetMs + deltaMs).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
                    _state.value = _state.value.copy(offsetMs = next)
                }
                songId
            }
        enqueuePersistOffsets(targetSongId)
    }

    private fun scheduleResolve(
        song: SongEntity?,
        refresh: Boolean,
        all: Boolean,
    ) {
        val previousJob: Job?
        val newJob: Job? =
            synchronized(lock) {
                previousJob = job
                if (song == null) {
                    activeSongId = null
                    activeGeneration += 1L
                    inFlightGeneration = null
                    _state.value = LyricState()
                    job = null
                    null
                } else {
                    activeSongId = song.id
                    activeGeneration += 1L
                    val gen = activeGeneration
                    inFlightGeneration = gen
                    val tentativeOffset =
                        if (_state.value.songId == song.id) {
                            _state.value.offsetMs
                        } else {
                            applyDeltas(0L, pendingOffsets[song.id].orEmpty())
                        }
                    _state.value = LyricState(songId = song.id, offsetMs = tentativeOffset, loading = true)
                    val awaitWrite = songWriteJobs[song.id]
                    scope
                        .launch(ioDispatcher, start = CoroutineStart.LAZY) {
                            resolve(song, refresh = refresh, all = all, generation = gen, awaitWrite = awaitWrite)
                        }.also { job = it }
                }
            }
        previousJob?.cancel()
        newJob?.start()
    }

    private fun enqueuePersistOffsets(songId: Long) {
        enqueueSongWrite(songId) {
            songMutex(songId).withLock {
                withContext(NonCancellable) {
                    flushPendingOffsetsLocked(songId)
                }
            }
        }
    }

    private fun enqueueSongWrite(
        songId: Long,
        block: suspend () -> Unit,
    ) {
        val created =
            synchronized(lock) {
                val previous = songWriteJobs[songId]
                scope
                    .launch(ioDispatcher, start = CoroutineStart.LAZY) {
                        previous?.join()
                        try {
                            block()
                        } catch (e: Throwable) {
                            if (e !is CancellationException) {
                                warnLog("Lyrics", "db write failed for song=$songId: ${e.javaClass.simpleName}")
                            }
                            throw e
                        } finally {
                            val self = currentCoroutineContext()[Job]
                            synchronized(lock) {
                                if (songWriteJobs[songId] === self) {
                                    songWriteJobs.remove(songId)
                                }
                            }
                        }
                    }.also { songWriteJobs[songId] = it }
            }
        created.start()
    }

    private suspend fun flushPendingOffsetsLocked(songId: Long): Long? {
        val deltas =
            synchronized(lock) {
                pendingOffsets.remove(songId)?.toList().orEmpty()
            }
        if (deltas.isEmpty()) return dao.getOffset(songId)
        try {
            val existing = dao.getOffset(songId)
            val committed = applyDeltas(existing ?: 0L, deltas)
            if (existing == null) {
                // 首次无缓存行时先建有界失效占位行，保证后续 dao.offset UPDATE 与重启恢复不丢偏移。
                dao.save(omittedCacheEntity(songId, selected = 0, offset = committed))
            } else {
                dao.offset(songId, committed)
            }
            synchronized(lock) {
                if (activeSongId == songId && _state.value.songId == songId) {
                    _state.value = _state.value.copy(offsetMs = applyDeltas(committed, pendingOffsets[songId].orEmpty()))
                }
            }
            return committed
        } catch (e: Throwable) {
            if (e !is CancellationException) {
                synchronized(lock) {
                    pendingOffsets.getOrPut(songId) { ArrayList() }.addAll(0, deltas)
                    if (activeSongId == songId && _state.value.songId == songId) {
                        _state.value = _state.value.copy(message = "歌词偏移保存失败")
                    }
                }
            }
            throw e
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
            synchronized(lock) {
                if (activeGeneration != generation || activeSongId != song.id) return@withContext
            }
            awaitWrite?.join()
            currentCoroutineContext().ensureActive()
            val fingerprint = "${song.size}:${song.modifiedMs}"
            val (cached, preservedOffset) =
                songMutex(song.id).withLock {
                    withContext(NonCancellable) {
                        flushPendingOffsetsLocked(song.id)
                    }
                    currentCoroutineContext().ensureActive()
                    readCachedSafely(song.id)
                }
            val loadedOffset = cached?.offsetMs ?: preservedOffset
            synchronized(lock) {
                if (activeGeneration == generation && activeSongId == song.id) {
                    val previewOffset = applyDeltas(loadedOffset, pendingOffsets[song.id].orEmpty())
                    _state.value = _state.value.copy(offsetMs = previewOffset)
                }
            }
            val settings = currentSettings()
            if (!refresh && cached != null && isUsableCacheEntry(cached, fingerprint)) {
                val documents = LyricDocumentCodec.decode(cached.documents)
                val chosen = documents.getOrNull(cached.selected)
                if (chosen == null || chosen.candidate.provider == "embedded" || chosen.candidate.provider in settings.enabledProviders) {
                    val selected = cached.selected.coerceIn(0, (documents.size - 1).coerceAtLeast(0))
                    songMutex(song.id).withLock {
                        withContext(NonCancellable) {
                            flushPendingOffsetsLocked(song.id)
                        }
                        currentCoroutineContext().ensureActive()
                        val latestDbOffset = dao.getOffset(song.id) ?: cached.offsetMs
                        synchronized(lock) {
                            if (activeGeneration == generation && activeSongId == song.id) {
                                if (inFlightGeneration == generation) inFlightGeneration = null
                                val finalUiOffset = applyDeltas(latestDbOffset, pendingOffsets[song.id].orEmpty())
                                _state.value = LyricState(song.id, documents, selected, finalUiOffset)
                            }
                        }
                    }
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
            val hasPrimaryMatch = found.isNotEmpty()
            plainEmbedded?.let { found += it }
            currentCoroutineContext().ensureActive()
            val unique = found.distinctBy { it.candidate.provider to it.candidate.id }
            val selected = if (all && unique.size > 1) 1 else 0
            val rawCachedDocs = decodeReusableCachedDocs(cached, fingerprint).orEmpty()
            val cachedAllowedDocs =
                rawCachedDocs.filter {
                    it.candidate.provider == "embedded" || it.candidate.provider in settings.enabledProviders
                }
            // 临时来源失败时若既有同指纹仍启用的同步歌词缓存可用，不得用降级纯文本或空列表覆写成 24h 缓存。
            val preserveValidCache =
                failure != null &&
                    cachedAllowedDocs.isNotEmpty() &&
                    (unique.isEmpty() || (unique.none { it.lyrics.synced } && cachedAllowedDocs.any { it.lyrics.synced }))
            val skipCacheSaveDueToFailure = failure != null && !hasPrimaryMatch && !preserveValidCache
            val preservedSelected =
                if (preserveValidCache) {
                    val previousChosen = cached?.let { rawCachedDocs.getOrNull(it.selected) }
                    previousChosen?.let { chosen -> cachedAllowedDocs.indexOf(chosen).takeIf { it >= 0 } }
                        ?: cached!!.selected.coerceIn(0, cachedAllowedDocs.lastIndex)
                } else {
                    0
                }
            songMutex(song.id).withLock {
                withContext(NonCancellable) {
                    flushPendingOffsetsLocked(song.id)
                }
                currentCoroutineContext().ensureActive()
                val persistedOffset = dao.getOffset(song.id) ?: loadedOffset
                when {
                    preserveValidCache -> {
                        if (cachedAllowedDocs.size < rawCachedDocs.size) {
                            saveCacheIfBounded(song.id, fingerprint, cachedAllowedDocs, preservedSelected, persistedOffset)
                        }
                    }
                    // 临时失败且仅获降级纯文本或为空时，不得建立 24h 指纹缓存，维持失效占位行并保住偏移以便网络恢复后重试。
                    skipCacheSaveDueToFailure -> dao.save(omittedCacheEntity(song.id, selected = 0, offset = persistedOffset))
                    else -> saveCacheIfBounded(song.id, fingerprint, unique, selected, persistedOffset)
                }
                val latestDbOffset = dao.getOffset(song.id) ?: persistedOffset
                synchronized(lock) {
                    if (activeGeneration == generation && activeSongId == song.id) {
                        if (inFlightGeneration == generation) inFlightGeneration = null
                        val finalUiOffset = applyDeltas(latestDbOffset, pendingOffsets[song.id].orEmpty())
                        _state.value =
                            if (preserveValidCache) {
                                LyricState(song.id, cachedAllowedDocs, preservedSelected, finalUiOffset, message = failure)
                            } else {
                                LyricState(
                                    song.id,
                                    unique,
                                    selected,
                                    finalUiOffset,
                                    message = if (unique.isEmpty() || failure != null && !hasPrimaryMatch) failure ?: "未找到匹配歌词" else null,
                                )
                            }
                    }
                }
            }
        } catch (e: Throwable) {
            if (e !is CancellationException) {
                synchronized(lock) {
                    if (activeGeneration == generation && activeSongId == song.id) {
                        if (inFlightGeneration == generation) inFlightGeneration = null
                        val errMessage = _state.value.message ?: "歌词加载失败"
                        _state.value = _state.value.copy(loading = false, message = errMessage)
                    }
                }
                warnLog("Lyrics", "resolve failed for song=${song.id}: ${e.javaClass.simpleName}")
            }
            throw e
        } finally {
            synchronized(lock) {
                if (inFlightGeneration == generation) {
                    inFlightGeneration = null
                }
                if (activeGeneration == generation && activeSongId == song.id && _state.value.loading) {
                    _state.value = _state.value.copy(loading = false)
                }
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
