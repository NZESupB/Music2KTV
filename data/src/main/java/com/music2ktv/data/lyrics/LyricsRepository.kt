package com.music2ktv.data.lyrics

import android.database.sqlite.SQLiteBlobTooBigException
import android.util.Log
import com.music2ktv.data.db.LyricsDao
import com.music2ktv.data.db.LyricsEntity
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.ports.AudioByteCache
import com.music2ktv.data.ports.PlaybackTrackSource
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.settings.SettingsState
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.SourceReadIntent
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.engine.io.RandomAccessSource
import com.music2ktv.engine.io.SongCacheKey
import com.music2ktv.engine.lyrics.LrcParser
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.LyricDocumentCodec
import com.music2ktv.engine.lyrics.LyricMatcher
import com.music2ktv.engine.lyrics.Lyrics
import com.music2ktv.engine.lyrics.LyricsCacheFormatException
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
    private val playbackCache: AudioByteCache? = null,
) {
    constructor(
        scope: CoroutineScope,
        playback: PlaybackTrackSource,
        sources: SourceRepository,
        dao: LyricsDao,
        preferences: Preferences,
        online: OnlineLyrics = OnlineLyrics(),
        playbackCache: AudioByteCache? = null,
    ) : this(
        scope = scope,
        songFlow = playback.tracks,
        currentSong = playback::currentTrack,
        openTagFs = { song -> sources.openFs(sources.config(song.sourceId)) },
        dao = dao,
        currentSettings = { preferences.state.value },
        online = online,
        playbackCache = playbackCache,
    )

    private val _state = MutableStateFlow(LyricState())
    val state = _state.asStateFlow()
    private val lock = Any()
    private val songMutexes = HashMap<Long, SongMutexEntry>()
    private val songWriteJobs = HashMap<Long, Job>()
    private val pendingOffsets = HashMap<Long, MutableList<Long>>()
    private var job: Job? = null
    private var activeSongId: Long? = null
    private var activeGeneration = 0L
    private var inFlightGeneration: Long? = null

    init {
        scope.launch {
            songFlow.distinctUntilChanged().collect { song ->
                try {
                    scheduleResolve(song, refresh = false, all = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 顶层收集器同样不能因可恢复异常终止：记录脱敏类名后继续收集后续换歌
                    warnLog("Lyrics", "schedule resolve failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private class SongMutexEntry {
        val mutex = Mutex()
        var users = 0
    }

    private suspend fun <T> withSongMutex(
        songId: Long,
        block: suspend () -> T,
    ): T {
        val entry =
            synchronized(lock) {
                songMutexes.getOrPut(songId) { SongMutexEntry() }.also { it.users++ }
            }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(lock) {
                entry.users--
                if (entry.users == 0 && songMutexes[songId] === entry) songMutexes.remove(songId)
            }
        }
    }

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
                    val prevSelected = current.selected
                    val index = (prevSelected + 1) % current.documents.size
                    _state.value =
                        current.copy(
                            selected = index,
                            message = if (current.message == SELECT_SAVE_ERROR_MESSAGE) null else current.message,
                        )
                    Triple(song, activeGeneration, prevSelected to index)
                } else {
                    Triple(song, activeGeneration, null)
                }
            }
        val (song, targetGen, selection) = action
        if (selection != null) {
            val (prevSelected, nextIndex) = selection
            enqueueSongWrite(
                songId = song.id,
                onFailure = {
                    synchronized(lock) {
                        if (activeGeneration == targetGen && activeSongId == song.id && _state.value.songId == song.id) {
                            val reverted = if (_state.value.selected == nextIndex) prevSelected else _state.value.selected
                            _state.value = _state.value.copy(selected = reverted, message = SELECT_SAVE_ERROR_MESSAGE)
                        }
                    }
                },
            ) {
                withSongMutex(song.id) {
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
            withSongMutex(songId) {
                withContext(NonCancellable) {
                    flushPendingOffsetsLocked(songId)
                }
            }
        }
    }

    private fun enqueueSongWrite(
        songId: Long,
        onFailure: ((Exception) -> Unit)? = null,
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
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 模块边界吸收可恢复异常：appScope 无 CoroutineExceptionHandler，顶层 launch 泄漏会终止进程。
                            warnLog("Lyrics", "db write failed for song=$songId: ${e.javaClass.simpleName}")
                            onFailure?.invoke(e)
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
                    val clearedError =
                        if (_state.value.message == OFFSET_SAVE_ERROR_MESSAGE) null else _state.value.message
                    _state.value =
                        _state.value.copy(
                            offsetMs = applyDeltas(committed, pendingOffsets[songId].orEmpty()),
                            message = clearedError,
                        )
                }
            }
            return committed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            restorePendingOffsets(songId, deltas)
            throw e
        }
    }

    /** 未落盘增量退回队列并发布失败提示；调用方负责把异常带到模块边界。 */
    private fun restorePendingOffsets(
        songId: Long,
        deltas: List<Long>,
    ) {
        synchronized(lock) {
            pendingOffsets.getOrPut(songId) { ArrayList() }.addAll(0, deltas)
            if (activeSongId == songId && _state.value.songId == songId) {
                _state.value = _state.value.copy(message = OFFSET_SAVE_ERROR_MESSAGE)
            }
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
            val (initialCached, preservedOffset) =
                withSongMutex(song.id) {
                    withContext(NonCancellable) {
                        flushPendingOffsetsLocked(song.id)
                    }
                    currentCoroutineContext().ensureActive()
                    readCachedSafely(song.id)
                }
            var currentCached = initialCached
            var loadedOffset = currentCached?.offsetMs ?: preservedOffset
            synchronized(lock) {
                if (activeGeneration == generation && activeSongId == song.id) {
                    val previewOffset = applyDeltas(loadedOffset, pendingOffsets[song.id].orEmpty())
                    _state.value = _state.value.copy(offsetMs = previewOffset)
                }
            }
            val settings = currentSettings()
            // 仅用于失败缓存复用的快照；损坏后仍保留，供内部解码而不用作定位回退。
            var reusableCacheSource = currentCached
            // 本曲缓存正文格式损坏但未取回可用歌词时，保留位置与偏移并以真实原因提示重试。
            var cacheCorrupted = false
            if (!refresh && currentCached != null && isUsableCacheEntry(currentCached, fingerprint)) {
                val documents = decodeCachedDocumentsSafely(song.id, currentCached)
                if (documents == null) {
                    // 只原地失效正文（保留 offsetMs），随后重解析来源。
                    cacheCorrupted = true
                    reusableCacheSource = null
                } else {
                    val chosen = documents.getOrNull(currentCached.selected)
                    if (chosen == null ||
                        chosen.candidate.provider == "embedded" ||
                        chosen.candidate.provider in settings.enabledProviders
                    ) {
                        val selected = currentCached.selected.coerceIn(0, (documents.size - 1).coerceAtLeast(0))
                        withSongMutex(song.id) {
                            withContext(NonCancellable) {
                                flushPendingOffsetsLocked(song.id)
                            }
                            currentCoroutineContext().ensureActive()
                            val latestDbOffset = dao.getOffset(song.id)
                            synchronized(lock) {
                                if (activeGeneration == generation && activeSongId == song.id) {
                                    if (inFlightGeneration == generation) inFlightGeneration = null
                                    // 事务内最新值优先；不得回退到旧快照，否则已落库偏移会被旧值覆盖。
                                    val resolvedOffset = latestDbOffset ?: currentCached.offsetMs
                                    val finalUiOffset = applyDeltas(resolvedOffset, pendingOffsets[song.id].orEmpty())
                                    _state.value = LyricState(song.id, documents, selected, finalUiOffset)
                                }
                            }
                        }
                        return@withContext
                    }
                }
            }
            val found = ArrayList<LyricDocument>()
            var plainEmbedded: LyricDocument? = null
            var failure: String? = null
            try {
                if (song.hasLyrics) {
                    val tags = readEmbeddedTags(song)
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
            val rawCachedDocs =
                if (failure != null) {
                    decodeReusableCachedDocsSafely(song.id, reusableCacheSource, fingerprint).orEmpty()
                } else {
                    emptyList()
                }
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
                    val cachedRow = reusableCacheSource!!
                    val previousChosen = rawCachedDocs.getOrNull(cachedRow.selected)
                    previousChosen?.let { chosen -> cachedAllowedDocs.indexOf(chosen).takeIf { it >= 0 } }
                        ?: cachedRow.selected.coerceIn(0, cachedAllowedDocs.lastIndex)
                } else {
                    0
                }
            withSongMutex(song.id) {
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
                    skipCacheSaveDueToFailure ->
                        if (cacheCorrupted) {
                            // 正文已被 clearDocuments 原地失效，无需再写占位行；保留偏移即保留重试入口。
                            Unit
                        } else {
                            dao.save(omittedCacheEntity(song.id, selected = 0, offset = persistedOffset))
                        }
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
                                    message =
                                        when {
                                            unique.isEmpty() || failure != null && !hasPrimaryMatch ->
                                                // 来源失败的真实原因优先于缓存损坏提示。
                                                failure ?: if (cacheCorrupted) CACHE_CORRUPT_MESSAGE else "未找到匹配歌词"
                                            else -> null
                                        },
                                )
                            }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 顶层任务边界终止失败并发布明确状态，避免无 CoroutineExceptionHandler 的 appScope 崩溃；Error 仍正常传播。
            synchronized(lock) {
                if (activeGeneration == generation && activeSongId == song.id) {
                    if (inFlightGeneration == generation) inFlightGeneration = null
                    val errMessage = _state.value.message ?: RESOLVE_ERROR_MESSAGE
                    _state.value = _state.value.copy(loading = false, message = errMessage)
                }
            }
            warnLog("Lyrics", "resolve failed for song=${song.id}: ${e.javaClass.simpleName}")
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

    private class CacheMissException : RuntimeException()

    /**
     * 读取内嵌标签：若播放磁盘缓存已有目标字节范围，优先直接读盘复用（0 额外网络请求）；
     * 未命中时才按需打开远程源，减少切歌瞬间与首播流的带宽争抢，且不使用 runBlocking。
     */
    private suspend fun readEmbeddedTags(song: SongEntity): com.music2ktv.engine.tags.AudioTags {
        val fileName = song.path.substringAfterLast('/')
        val cache = playbackCache
        if (cache != null && song.size > 0L) {
            val cacheKey = SongCacheKey.keyFor(song.id, song.size, song.modifiedMs)
            val cacheOnly =
                object : RandomAccessSource {
                    override val length: Long get() = song.size

                    override fun read(
                        position: Long,
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        if (length == 0) return 0
                        if (position >= song.size) return -1
                        val want = minOf(length.toLong(), song.size - position).toInt()
                        val bytes = cache.readCachedRange(cacheKey, position, want) ?: throw CacheMissException()
                        bytes.copyInto(buffer, offset)
                        return bytes.size
                    }
                }
            val cachedTags =
                try {
                    cacheOnly.use { TagReader.read(it, fileName) }
                } catch (_: CacheMissException) {
                    null
                }
            if (cachedTags != null) return cachedTags
        }
        return openTagFs(song).use { fs ->
            fs.openRandomAccess(song.path, song.size, SourceReadIntent.METADATA).use {
                TagReader.read(it, fileName)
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

    private suspend fun decodeCachedDocumentsSafely(
        songId: Long,
        cached: LyricsEntity,
    ): List<LyricDocument>? {
        if (cached.documents.isBlank()) return emptyList()
        return try {
            LyricDocumentCodec.decode(cached.documents)
        } catch (e: LyricsCacheFormatException) {
            // 仅针对可识别的缓存正文格式异常原地失效正文并保住 offsetMs，无关 DB 错误绝不清空。
            warnLog("Lyrics", "corrupt cache json for song=$songId: ${e.javaClass.simpleName}")
            withSongMutex(songId) {
                withContext(NonCancellable) {
                    dao.clearDocuments(songId)
                }
            }
            null
        }
    }

    private suspend fun decodeReusableCachedDocsSafely(
        songId: Long,
        cached: LyricsEntity?,
        fingerprint: String,
    ): List<LyricDocument>? {
        if (cached == null || cached.fingerprint != fingerprint || cached.documents.isBlank() || cached.documents == "[]") {
            return null
        }
        val decoded = decodeCachedDocumentsSafely(songId, cached) ?: return null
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
        private const val OFFSET_SAVE_ERROR_MESSAGE = "歌词偏移保存失败"
        private const val SELECT_SAVE_ERROR_MESSAGE = "歌词切换保存失败"
        private const val RESOLVE_ERROR_MESSAGE = "歌词加载失败"
        private const val CACHE_CORRUPT_MESSAGE = "歌词缓存已损坏，暂时无法恢复歌词"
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
