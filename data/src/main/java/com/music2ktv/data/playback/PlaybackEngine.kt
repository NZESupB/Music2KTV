@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import com.music2ktv.data.core.HttpClients
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.library.Library
import com.music2ktv.data.ports.PlaybackTrackSource
import com.music2ktv.data.settings.SettingsStore
import com.music2ktv.data.source.SourceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

class PlaybackEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: Library,
    sources: SourceRepository,
    private val cache: PlaybackCache,
    preferences: SettingsStore,
    sharedClient: okhttp3.OkHttpClient = HttpClients.shared(),
    readerCloseTimeoutMs: Long = READER_CLOSE_TIMEOUT_MS,
) : PlaybackTrackSource {
    private val processor = KaraokeAudioProcessor()
    private val bufferingMonitor = PlaybackBufferingMonitor()
    private val mutableState = MutableStateFlow(PlaybackState())
    val state = mutableState.asStateFlow()
    val levels = processor.levels
    override val tracks: Flow<SongEntity?> = state.map { it.song }.distinctUntilChanged()

    override fun currentTrack(): SongEntity? = state.value.song

    val queue = library.queue().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private var started = false
    private var startRequest: Job? = null
    private val host: ExoPlayerHost =
        ExoPlayerHost(
            context,
            scope,
            processor,
            bufferingMonitor,
            mutableState,
            isLoading = { trackLoader.loading?.isActive == true },
            cachedBytes = { trackLoader.cachedBytes() },
            sampleVocal = { trackLoader.sampleVocal(it) },
            onPlaybackEnded = ::next,
            onPlayWhenReady = { started = it },
            onExternalSeek = ::onExternalSeek,
            onError = ::onPlayerError,
        )
    private val trackLoader: PlaybackTrackLoader =
        PlaybackTrackLoader(
            context,
            scope,
            library,
            sources,
            cache,
            preferences,
            processor,
            bufferingMonitor,
            host,
            mutableState,
            sharedClient,
            readerCloseTimeoutMs,
        )
    private val quotaController = CacheQuotaController(cache, trackLoader, host, readerCloseTimeoutMs)
    val player: ExoPlayer get() = host.player

    init {
        scope.launch {
            queue.collect { rows ->
                val id = state.value.queueId
                if (id != null && rows.none { it.queueId == id }) {
                    trackLoader.teardownCurrentPlayback()
                    bufferingMonitor.clearMedia()
                    host.instance?.stop()
                    host.instance?.clearMediaItems()
                    mutableState.update { PlaybackState(vocalCut = it.vocalCut, vocalStrength = it.vocalStrength) }
                }
                if (started && startRequest?.isActive != true && state.value.queueId == null) {
                    rows.firstOrNull()?.let(trackLoader::load) ?: run { started = false }
                }
            }
        }
    }

    fun start() {
        startRequest?.cancel()
        started = true
        startRequest =
            scope.launch {
                val rows = library.queue().first()
                val row = rows.firstOrNull { it.queueId == state.value.queueId } ?: rows.firstOrNull()
                if (row == null) {
                    started = false
                    mutableState.update { it.copy(error = "已点为空，请先点歌") }
                    return@launch
                }
                startPlaybackService()
                if (state.value.queueId == row.queueId &&
                    state.value.song != null &&
                    state.value.error == null &&
                    host.instance?.playerError == null
                ) {
                    player.play()
                    trackLoader.ensurePrefetch()
                } else {
                    trackLoader.load(row)
                }
            }
    }

    fun togglePause() {
        if (started &&
            (startRequest?.isActive == true || host.instance?.playWhenReady == true || trackLoader.loading?.isActive == true)
        ) {
            stop()
        } else {
            start()
        }
    }

    fun seekBy(deltaMs: Long) {
        val instance = host.instance ?: return
        seekTo(instance.currentPosition + deltaMs)
    }

    fun seekTo(positionMs: Long) {
        val instance = host.instance ?: return
        bufferingMonitor.onSeek()
        mutableState.update { it.copy(downloadBytesPerSec = null) }
        val targetMs = positionMs.coerceIn(0, state.value.durationMs.coerceAtLeast(0))
        trackLoader.seek(targetMs)
        host.seek { instance.seekTo(targetMs) }
        trackLoader.ensureSeparation()
    }

    fun restart() {
        if (state.value.song == null) return
        if (state.value.error != null || host.instance?.playerError != null) {
            start()
        } else {
            started = true
            bufferingMonitor.onSeek()
            mutableState.update { it.copy(downloadBytesPerSec = null) }
            startPlaybackService()
            trackLoader.seek(0L)
            host.seek {
                player.seekTo(0)
                player.play()
            }
            trackLoader.ensurePrefetch()
            trackLoader.ensureSeparation()
        }
    }

    fun setVocalCut(enabled: Boolean) = trackLoader.setVocalCut(enabled)

    fun setVocalCutStrength(strength: Float) = trackLoader.setVocalCutStrength(strength)

    fun next() {
        val id = state.value.queueId ?: return
        startRequest?.cancel()
        started = true
        trackLoader.teardownCurrentPlayback()
        startPlaybackService()
        player.stop()
        bufferingMonitor.clearMedia()
        mutableState.update { it.copy(playing = false, buffering = false, downloadBytesPerSec = null, downloadError = null) }
        scope.launch { library.removeFromQueue(id) }
    }

    fun stop() {
        if (!started) return
        started = false
        startRequest?.cancel()
        trackLoader.cancelLoading()
        bufferingMonitor.onPauseOrStop()
        host.instance?.pause()
        mutableState.update { it.copy(playing = false, buffering = false, downloadBytesPerSec = null) }
        trackLoader.ensurePrefetch()
    }

    fun sourceUnavailable(sourceId: Long) {
        if (state.value.song?.sourceId == sourceId) stopForSource("存储卷已移除，请重新连接后按播放重试")
    }

    fun sourceEdited(sourceId: Long): PlaybackSession? = stopSource(sourceId, "数据源已修改，请重新点播该歌曲")

    fun sourceDeleted(sourceId: Long): PlaybackSession? = stopSource(sourceId, "数据源已删除")

    private fun stopSource(
        sourceId: Long,
        message: String,
    ): PlaybackSession? {
        if (state.value.song?.sourceId != sourceId) return null
        val session = trackLoader.currentSession
        stopForSource(message)
        return session
    }

    suspend fun evictCache(
        keys: Collection<String>,
        session: PlaybackSession? = null,
    ) = quotaController.evictCache(keys, session)

    fun cacheUsageBytes(): Long = cache.usedBytes()

    suspend fun setCacheMaxBytes(bytes: Long): CacheLimitOutcome = quotaController.setCacheMaxBytes(bytes)

    suspend fun clearCache(): Long = quotaController.clearCache()

    private fun stopForSource(message: String) {
        started = false
        startRequest?.cancel()
        trackLoader.teardownCurrentPlayback()
        bufferingMonitor.onError()
        host.instance?.stop()
        host.instance?.clearMediaItems()
        mutableState.update {
            it.copy(playing = false, buffering = false, downloadBytesPerSec = null, cachedBytes = 0L, downloadError = null, error = message)
        }
    }

    fun release() {
        started = false
        startRequest?.cancel()
        trackLoader.teardownCurrentPlayback(allPrefetch = true)
        bufferingMonitor.clearMedia()
        host.release()
        mutableState.update { PlaybackState(vocalCut = it.vocalCut, vocalStrength = it.vocalStrength) }
    }

    private fun onExternalSeek(positionMs: Long) {
        bufferingMonitor.onSeek()
        mutableState.update { it.copy(downloadBytesPerSec = null) }
        trackLoader.seek(positionMs)
        host.refreshCurrentPosition(positionMs)
        trackLoader.ensureSeparation()
    }

    private fun onPlayerError(error: PlaybackException) {
        started = false
        trackLoader.teardownCurrentPlayback(clearBinding = false)
        bufferingMonitor.onError()
        val cause = generateSequence(error as Throwable) { it.cause }.filterIsInstance<IOException>().lastOrNull()
        mutableState.update {
            it.copy(playing = false, buffering = false, downloadBytesPerSec = null, error = cause?.message ?: error.errorCodeName)
        }
    }

    private fun startPlaybackService() = ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
}
