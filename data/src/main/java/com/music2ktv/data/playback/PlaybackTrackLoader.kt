@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.library.Library
import com.music2ktv.data.settings.SettingsStore
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.vocal.VocalSeparationWorker
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.io.SongCacheKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

internal class PlaybackTrackLoader(
    context: Context,
    private val scope: CoroutineScope,
    private val library: Library,
    private val sources: SourceRepository,
    private val cache: PlaybackCache,
    private val preferences: SettingsStore,
    private val processor: KaraokeAudioProcessor,
    private val bufferingMonitor: PlaybackBufferingMonitor,
    private val host: ExoPlayerHost,
    private val state: MutableStateFlow<PlaybackState>,
    sharedClient: OkHttpClient,
    private val readerCloseTimeoutMs: Long,
) {
    val separation = VocalSeparationWorker(context, scope, sharedClient)
    private var separationSession: PlaybackSession? = null
    private var separationEpoch = -1L
    private var separationSuspended = false
    val prefetcher = SongPrefetcher(cache, upstreamFor = ::upstreamFactoryFor)
    var loading: Job? = null
        private set

    @Volatile
    var mediaEpoch = 0L
        private set

    @Volatile
    var currentSession: PlaybackSession? = null
        private set

    @Volatile
    private var currentUri: String? = null

    @Volatile
    private var currentCacheKey: String? = null

    @Volatile
    private var currentCacheBytes = 0L
    private var currentMediaItem: MediaItem? = null

    @Volatile
    private var currentDemand: PlaybackDemand? = null
    private var prefetchAllowed = false

    @Volatile
    private var currentMode = DataSourceMode.Cached

    @Volatile
    private var currentParallelEligible = false

    init {
        processor.separation = separation
        processor.vocalCut = preferences.state.value.vocalCut
        processor.vocalStrength = preferences.state.value.vocalCutStrength
        state.update { it.copy(vocalCut = processor.vocalCut, vocalStrength = processor.vocalStrength) }
    }

    fun cancelLoading() = loading?.cancel()

    fun teardownCurrentPlayback(
        allPrefetch: Boolean = false,
        clearBinding: Boolean = true,
    ) {
        cancelLoading()
        prefetchAllowed = false
        if (allPrefetch) prefetcher.requestCancel() else prefetcher.requestCancel(currentCacheKey)
        retireSession()
        if (clearBinding) clearCacheBinding()
    }

    fun suspendSeparation() {
        separationSuspended = true
        stopSeparation()
    }

    fun resumeSeparation() {
        separationSuspended = false
        ensureSeparation()
    }

    fun sampleVocal(positionMs: Long): String {
        separation.positionUs = positionMs * 1000L
        ensureSeparation()
        return when {
            !state.value.vocalCut -> "原唱"
            processor.accompanimentActive && separation.window.chunks.isNotEmpty() -> "AI 消人声"
            else -> separation.message
        }
    }

    fun seek(positionMs: Long) {
        stopSeparation()
        separation.positionUs = positionMs.coerceAtLeast(0) * 1000L
    }

    fun setVocalCut(enabled: Boolean) {
        preferences.vocalCut(enabled)
        processor.vocalCut = enabled
        state.update { it.copy(vocalCut = enabled, vocalStatus = if (enabled) "消人声准备中" else "原唱") }
        if (enabled) {
            ensureSeparation()
        } else {
            separationSession?.retire()
            separationSession = null
            separation.stop(keepWindow = true)
            separationEpoch = -1L
        }
    }

    fun setVocalCutStrength(strength: Float) {
        preferences.vocalCutStrength(strength)
        processor.vocalStrength = strength
        state.update { it.copy(vocalStrength = strength) }
    }

    fun cachedBytes(): Long = currentCacheKey?.let { cache.cachedBytes(it, currentCacheBytes) } ?: 0L

    fun affectsCurrent(keys: Collection<String>): Boolean =
        state.value.song?.let { SongCacheKey.keyFor(it.id, it.size, it.modifiedMs) in keys } == true

    fun load(row: QueueRow) {
        teardownCurrentPlayback()
        val loadToken = bufferingMonitor.prepareSongLoad()
        state.update {
            PlaybackState(
                queueId = row.queueId,
                singer = row.singer,
                buffering = true,
                vocalCut = it.vocalCut,
                vocalStrength = it.vocalStrength,
            )
        }
        loading =
            scope.launch {
                val song = library.song(row.songId)
                if (song == null) {
                    bufferingMonitor.clearMedia()
                    library.removeFromQueue(row.queueId)
                    return@launch
                }
                state.update { it.copy(song = song, durationMs = song.durationMs ?: 0) }
                val config = sources.config(song.sourceId)
                val cacheTag = if (config.isRemote) SongCacheKey.version(song.size, song.modifiedMs) else null
                val uri = SourceDataSource.buildSongUri(song.id, loadToken, cacheTag)
                val key = SongCacheKey.describe(uri)?.key
                if (!cache.publishActiveSuspended(key, song.size)) return@launch
                currentUri = uri
                currentCacheKey = key
                currentCacheBytes = song.size
                currentParallelEligible = config.supportsParallelRange
                val media =
                    MediaItem
                        .Builder()
                        .setMediaId(row.queueId.toString())
                        .setUri(uri)
                        .setMimeType(if (song.format == "FLAC") MimeTypes.AUDIO_FLAC else MimeTypes.AUDIO_MPEG)
                        .setMediaMetadata(
                            MediaMetadata
                                .Builder()
                                .setTitle(song.title)
                                .setArtist(song.artist)
                                .build(),
                        ).build()
                bufferingMonitor.activateMedia(loadToken)
                val session = PlaybackSession()
                currentSession = session
                currentMediaItem = media
                currentDemand = PlaybackDemand(song.size)
                currentMode = if (config.isRemote && cacheKeyIsCacheable()) DataSourceMode.Cached else DataSourceMode.Direct
                mediaEpoch += 1L
                prefetchAllowed = true
                host.player.setMediaSource(DefaultMediaSourceFactory(dataSourceFactoryFor(session, currentMode)).createMediaSource(media))
                host.player.prepare()
                ensurePrefetch()
                host.player.play()
            }
    }

    fun ensurePrefetch(): CompletableDeferred<Unit>? {
        if (!prefetchAllowed || host.released || currentMode != DataSourceMode.Cached) return null
        if (host.player.playerError != null || state.value.error != null || state.value.song == null) return null
        val uri = currentUri ?: return null
        val descriptor = SongCacheKey.describe(uri) ?: return null
        var demand = currentDemand ?: return null
        if (demand.isFinished() && !cache.isFullyCached(descriptor.key, descriptor.contentBytes)) {
            val binding = currentBinding(mediaEpoch) ?: return null
            val position = host.instance?.currentPosition?.coerceAtLeast(0) ?: 0L
            val playWhenReady = host.instance?.playWhenReady ?: false
            restoreMedia(binding, position, playWhenReady)
            state.update { it.copy(downloadError = null) }
            demand = currentDemand ?: return null
            if (demand.isFinished()) return null
        }
        if (!DiskCachePolicy.isCacheable(descriptor.contentBytes, cache.maxBytes) || !cache.isActiveCacheable()) return null
        if (prefetcher.isRunning(descriptor.key, demand)) return null
        val ownerDemand = demand
        return prefetcher.start(
            scope = scope,
            uri = uri,
            key = descriptor.key,
            contentBytes = descriptor.contentBytes,
            demand = demand,
            allowParallel = currentParallelEligible,
            onFinished = { key ->
                state.update { if (currentCacheKey == key && currentDemand === ownerDemand) it.copy(downloadError = null) else it }
            },
            onError = { key, message ->
                state.update { if (currentCacheKey == key && currentDemand === ownerDemand) it.copy(downloadError = message) else it }
            },
        )
    }

    fun ensureSeparation() {
        if (separationSuspended || !processor.vocalCut || !prefetchAllowed) return
        val durationUs =
            host.instance
                ?.duration
                ?.takeIf { it > 0 }
                ?.times(1000L) ?: 0L
        if (separationEpoch == mediaEpoch) {
            separation.updateDuration(durationUs)
            return
        }
        val uri = currentUri ?: return
        val song = state.value.song ?: return
        val demand = currentDemand ?: return
        stopSeparation()
        separationEpoch = mediaEpoch
        if (currentMode == DataSourceMode.Direct && currentCacheKey != null) {
            separation.unavailable("消人声不可用：歌曲超过播放缓存上限，请提高上限后重试")
            return
        }
        val session = PlaybackSession()
        separationSession = session
        val factory =
            if (currentMode == DataSourceMode.Cached) {
                cache.playbackDataSourceFactory(
                    session,
                    demand,
                    currentCacheBytes,
                    false,
                    background = true,
                    upstreamForLease = ::upstreamFactoryFor,
                )
            } else {
                directDataSourceFactoryFor(session)
            }
        separation.start(factory, uri, SongCacheKey.keyFor(song.id, song.size, song.modifiedMs), durationUs)
    }

    private fun stopSeparation() {
        separationSession?.retire()
        separationSession = null
        separation.stop()
        separationEpoch = -1L
    }

    private fun clearCacheBinding() {
        currentCacheKey = null
        currentCacheBytes = 0L
        currentMode = DataSourceMode.Direct
        currentParallelEligible = false
        cache.setActive(null, 0L)
    }

    private fun retireSession() {
        stopSeparation()
        val session = currentSession
        currentSession = null
        currentDemand?.close()
        currentDemand = null
        mediaEpoch += 1L
        currentMediaItem = null
        session?.retire()
    }

    fun currentBinding(epoch: Long): MediaBinding? {
        if (mediaEpoch != epoch) return null
        val media = currentMediaItem ?: return null
        val uri = currentUri ?: return null
        return MediaBinding(media, uri, currentCacheKey, currentCacheBytes, currentMode, currentParallelEligible, epoch)
    }

    private fun cacheKeyIsCacheable(): Boolean {
        val key = currentCacheKey ?: return false
        return key.isNotEmpty() && DiskCachePolicy.isCacheable(currentCacheBytes, cache.maxBytes)
    }

    suspend fun switchToCached(
        binding: MediaBinding,
        positionMs: Long,
        playWhenReady: Boolean,
        epoch: Long,
    ): ModeSwitchOutcome {
        val session = currentSession ?: return ModeSwitchOutcome.MediaChanged
        var completed = false
        host.instance?.stop()
        session.retire()
        try {
            val closed = withContext(Dispatchers.IO) { session.awaitAllClosed(readerCloseTimeoutMs) }
            if (mediaEpoch != epoch) {
                completed = true
                return ModeSwitchOutcome.MediaChanged
            }
            if (!closed) {
                restoreMedia(binding.copy(mode = DataSourceMode.Direct), positionMs, playWhenReady)
                completed = true
                return ModeSwitchOutcome.Failed("当前直读读取尚未退出，未更改上限；请稍后重试")
            }
            restoreMedia(binding.copy(mode = DataSourceMode.Cached), positionMs, playWhenReady)
            completed = true
            return ModeSwitchOutcome.Switched
        } finally {
            if (!completed && mediaEpoch == epoch) {
                withContext(NonCancellable) {
                    restoreMedia(binding.copy(mode = DataSourceMode.Direct), positionMs, playWhenReady)
                }
            }
        }
    }

    private fun upstreamFactoryFor(cancellation: SourceCancellation): DataSource.Factory =
        DataSource.Factory { SourceDataSource(library, sources, bufferingMonitor, cancellation) }

    private fun dataSourceFactoryFor(
        session: PlaybackSession?,
        mode: DataSourceMode,
    ): DataSource.Factory {
        val demand = currentDemand
        if (mode == DataSourceMode.Cached && demand != null) {
            return cache.playbackDataSourceFactory(session, demand, currentCacheBytes, false, upstreamForLease = ::upstreamFactoryFor)
        }
        return directDataSourceFactoryFor(session)
    }

    private fun directDataSourceFactoryFor(session: PlaybackSession?): DataSource.Factory =
        cache.playbackDataSourceFactory(session, PlaybackDemand(0L), 0L, true, upstreamForLease = ::upstreamFactoryFor)

    fun restoreMedia(
        binding: MediaBinding,
        positionMs: Long,
        playWhenReady: Boolean,
    ) {
        val player = host.instance ?: return
        retireSession()
        val session = PlaybackSession()
        currentSession = session
        currentMediaItem = binding.media
        currentUri = binding.uri
        currentCacheKey = binding.cacheKey
        currentCacheBytes = binding.contentBytes
        currentMode = binding.mode
        currentParallelEligible = binding.parallelEligible
        cache.setActive(binding.cacheKey, binding.contentBytes)
        currentDemand = PlaybackDemand(binding.contentBytes)
        mediaEpoch += 1L
        player.setMediaSource(DefaultMediaSourceFactory(dataSourceFactoryFor(session, binding.mode)).createMediaSource(binding.media))
        player.prepare()
        player.seekTo(positionMs)
        player.playWhenReady = playWhenReady
    }
}
