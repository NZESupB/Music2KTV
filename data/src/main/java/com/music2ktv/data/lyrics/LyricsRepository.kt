package com.music2ktv.data.lyrics

import android.database.sqlite.SQLiteBlobTooBigException
import android.util.Log
import com.music2ktv.data.db.LyricsDao
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.ports.AudioByteCache
import com.music2ktv.data.ports.PlaybackTrackSource
import com.music2ktv.data.settings.SettingsState
import com.music2ktv.data.settings.SettingsStore
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.SourceRepository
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
import kotlinx.coroutines.withContext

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
        preferences: SettingsStore,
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
    private val cache = LyricCacheStore(dao, isBlobTooBig, warnLog)
    private val resolver = LyricDocumentResolver(EmbeddedLyricReader(openTagFs, playbackCache), online, warnLog)
    private val offsets =
        LyricOffsetPersister(
            scope,
            ioDispatcher,
            lock,
            dao,
            cache,
            warnLog,
            onCommitted = { songId, offset ->
                if (activeSongId == songId && _state.value.songId == songId) {
                    val message = _state.value.message.takeUnless { it == OFFSET_SAVE_ERROR_MESSAGE }
                    _state.value = _state.value.copy(offsetMs = offset, message = message)
                }
            },
            onFailure = { songId ->
                if (activeSongId == songId && _state.value.songId == songId) {
                    _state.value = _state.value.copy(message = OFFSET_SAVE_ERROR_MESSAGE)
                }
            },
        )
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

    private suspend fun <T> withSongMutex(
        songId: Long,
        block: suspend () -> T,
    ): T = offsets.withSongMutex(songId, block)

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
            offsets.enqueueSongWrite(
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
                offsets.addDelta(songId, deltaMs)
                if (_state.value.songId == songId) {
                    val next = LyricOffsetPersister.applyDeltas(_state.value.offsetMs, listOf(deltaMs))
                    _state.value = _state.value.copy(offsetMs = next)
                }
                songId
            }
        offsets.enqueueOffsets(targetSongId)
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
                            offsets.previewOffset(song.id, 0L)
                        }
                    _state.value = LyricState(songId = song.id, offsetMs = tentativeOffset, loading = true)
                    val awaitWrite = offsets.pendingWrite(song.id)
                    scope
                        .launch(ioDispatcher, start = CoroutineStart.LAZY) {
                            resolve(song, refresh = refresh, all = all, generation = gen, awaitWrite = awaitWrite)
                        }.also { job = it }
                }
            }
        previousJob?.cancel()
        newJob?.start()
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
                        offsets.flushPendingOffsetsLocked(song.id)
                    }
                    currentCoroutineContext().ensureActive()
                    cache.readSafely(song.id)
                }
            var currentCached = initialCached
            var loadedOffset = currentCached?.offsetMs ?: preservedOffset
            synchronized(lock) {
                if (activeGeneration == generation && activeSongId == song.id) {
                    val previewOffset = offsets.previewOffset(song.id, loadedOffset)
                    _state.value = _state.value.copy(offsetMs = previewOffset)
                }
            }
            val settings = currentSettings()
            // 仅用于失败缓存复用的快照；损坏后仍保留，供内部解码而不用作定位回退。
            var reusableCacheSource = currentCached
            // 本曲缓存正文格式损坏但未取回可用歌词时，保留位置与偏移并以真实原因提示重试。
            var cacheCorrupted = false
            if (!refresh && currentCached != null && cache.isUsable(currentCached, fingerprint)) {
                val documents = cache.decodeSafely(song.id, currentCached) { block -> withSongMutex(song.id, block) }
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
                                offsets.flushPendingOffsetsLocked(song.id)
                            }
                            currentCoroutineContext().ensureActive()
                            val latestDbOffset = dao.getOffset(song.id)
                            synchronized(lock) {
                                if (activeGeneration == generation && activeSongId == song.id) {
                                    if (inFlightGeneration == generation) inFlightGeneration = null
                                    // 事务内最新值优先；不得回退到旧快照，否则已落库偏移会被旧值覆盖。
                                    val resolvedOffset = latestDbOffset ?: currentCached.offsetMs
                                    val finalUiOffset = offsets.previewOffset(song.id, resolvedOffset)
                                    _state.value = LyricState(song.id, documents, selected, finalUiOffset)
                                }
                            }
                        }
                        return@withContext
                    }
                }
            }
            val (unique, hasPrimaryMatch, failure) = resolver.resolve(song, settings, all)
            val selected = if (all && unique.size > 1) 1 else 0
            val rawCachedDocs =
                if (failure != null) {
                    cache
                        .decodeReusableSafely(
                            song.id,
                            reusableCacheSource,
                            fingerprint,
                        ) { block -> withSongMutex(song.id, block) }
                        .orEmpty()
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
                    offsets.flushPendingOffsetsLocked(song.id)
                }
                currentCoroutineContext().ensureActive()
                val persistedOffset = dao.getOffset(song.id) ?: loadedOffset
                when {
                    preserveValidCache -> {
                        if (cachedAllowedDocs.size < rawCachedDocs.size) {
                            cache.saveIfBounded(song.id, fingerprint, cachedAllowedDocs, preservedSelected, persistedOffset)
                        }
                    }
                    // 临时失败且仅获降级纯文本或为空时，不得建立 24h 指纹缓存，维持失效占位行并保住偏移以便网络恢复后重试。
                    skipCacheSaveDueToFailure ->
                        if (cacheCorrupted) {
                            // 正文已被 clearDocuments 原地失效，无需再写占位行；保留偏移即保留重试入口。
                            Unit
                        } else {
                            dao.save(cache.omittedEntity(song.id, selected = 0, offset = persistedOffset))
                        }
                    else -> cache.saveIfBounded(song.id, fingerprint, unique, selected, persistedOffset)
                }
                val latestDbOffset = dao.getOffset(song.id) ?: persistedOffset
                synchronized(lock) {
                    if (activeGeneration == generation && activeSongId == song.id) {
                        if (inFlightGeneration == generation) inFlightGeneration = null
                        val finalUiOffset = offsets.previewOffset(song.id, latestDbOffset)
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

    companion object {
        internal const val MAX_CACHE_JSON_BYTES = LyricCacheStore.MAX_CACHE_JSON_BYTES
        private const val OFFSET_SAVE_ERROR_MESSAGE = "歌词偏移保存失败"
        private const val SELECT_SAVE_ERROR_MESSAGE = "歌词切换保存失败"
        private const val RESOLVE_ERROR_MESSAGE = "歌词加载失败"
        private const val CACHE_CORRUPT_MESSAGE = "歌词缓存已损坏，暂时无法恢复歌词"
    }
}
