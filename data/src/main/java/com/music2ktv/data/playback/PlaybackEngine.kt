@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.library.Library
import com.music2ktv.data.source.SourceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

/** [sampledAtNs] 用于 UI 在两次位置采样之间按单调时钟插值。 */
data class PlaybackState(
    val queueId: Long? = null,
    val song: SongEntity? = null,
    val singer: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val bufferingBytesPerSec: Long? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val sampledAtNs: Long = System.nanoTime(),
    val vocalCut: Boolean = false,
    val error: String? = null,
)

/** 所有播放器操作均在主线程；Room 队列是电视、手机和媒体键的唯一排队来源。 */
class PlaybackEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: Library,
    private val sources: SourceRepository,
) {
    private val processor = KaraokeAudioProcessor()
    private val bufferingMonitor = PlaybackBufferingMonitor()
    val levels = processor.levels
    private val _state = MutableStateFlow(PlaybackState())
    val state = _state.asStateFlow()
    val queue = library.queue().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private var instance: ExoPlayer? = null
    private var started = false
    private var inEngineSeek = false
    private var loading: Job? = null
    private var startRequest: Job? = null

    val player: ExoPlayer
        get() = instance ?: createPlayer().also { instance = it }

    init {
        scope.launch {
            queue.collect { rows ->
                val id = _state.value.queueId
                if (id != null && rows.none { it.queueId == id }) {
                    loading?.cancel()
                    bufferingMonitor.clearMedia()
                    instance?.stop()
                    instance?.clearMediaItems()
                    _state.update { PlaybackState(vocalCut = it.vocalCut) }
                }
                if (started && startRequest?.isActive != true && _state.value.queueId == null) {
                    rows.firstOrNull()?.let(::load) ?: run { started = false }
                }
            }
        }
        scope.launch {
            while (true) {
                instance?.let { p ->
                    val isBuffering = (loading?.isActive == true) || (p.playbackState == Player.STATE_BUFFERING && p.playWhenReady)
                    val speedBps = bufferingMonitor.syncState(isBuffering)
                    _state.update {
                        it.copy(
                            playing = p.isPlaying,
                            buffering = isBuffering,
                            bufferingBytesPerSec = speedBps,
                            positionMs = p.currentPosition.coerceAtLeast(0),
                            durationMs = p.duration.takeIf { d -> d > 0 } ?: it.song?.durationMs ?: 0,
                            sampledAtNs = System.nanoTime(),
                        )
                    }
                }
                delay(100)
            }
        }
    }

    fun start() {
        startRequest?.cancel()
        started = true
        startRequest =
            scope.launch {
                // 写入队列后立刻播放时，stateIn 可能尚未收到 Room 的新快照。
                val rows = library.queue().first()
                val row = rows.firstOrNull { it.queueId == _state.value.queueId } ?: rows.firstOrNull()
                if (row == null) {
                    started = false
                    _state.update { it.copy(error = "已点为空，请先点歌") }
                    return@launch
                }
                ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
                if (_state.value.queueId == row.queueId &&
                    _state.value.song != null &&
                    _state.value.error == null &&
                    instance?.playerError == null
                ) {
                    player.play()
                } else {
                    load(row)
                }
            }
    }

    fun togglePause() {
        if (started && (startRequest?.isActive == true || instance?.playWhenReady == true || loading?.isActive == true)) stop() else start()
    }

    fun seekBy(deltaMs: Long) {
        val p = instance ?: return
        seekTo(p.currentPosition + deltaMs)
    }

    fun seekTo(positionMs: Long) {
        val p = instance ?: return
        bufferingMonitor.onSeek(activateIfPlaying = p.playWhenReady)
        _state.update { it.copy(bufferingBytesPerSec = null) }
        performPlayerSeek {
            p.seekTo(positionMs.coerceIn(0, _state.value.durationMs.coerceAtLeast(0)))
        }
    }

    fun restart() {
        if (_state.value.song == null) return
        if (_state.value.error != null || instance?.playerError != null) {
            start()
        } else {
            started = true
            bufferingMonitor.onSeek(activateIfPlaying = true)
            _state.update { it.copy(bufferingBytesPerSec = null) }
            ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
            performPlayerSeek {
                player.seekTo(0)
                player.play()
            }
        }
    }

    fun setVocalCut(enabled: Boolean) {
        processor.vocalCut = enabled
        _state.update { it.copy(vocalCut = enabled) }
    }

    fun next() {
        val id = _state.value.queueId ?: return
        startRequest?.cancel()
        started = true
        ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
        // 等 Room 发出删除后的队列，再由 collect 选择下一首，避免读到旧快照重播当前歌曲。
        player.stop()
        loading?.cancel()
        bufferingMonitor.clearMedia()
        _state.update { it.copy(playing = false, buffering = false, bufferingBytesPerSec = null) }
        scope.launch { library.removeFromQueue(id) }
    }

    fun stop() {
        started = false
        startRequest?.cancel()
        loading?.cancel()
        bufferingMonitor.onPauseOrStop()
        instance?.pause()
        _state.update { it.copy(playing = false, buffering = false, bufferingBytesPerSec = null) }
    }

    fun sourceUnavailable(sourceId: Long) {
        if (_state.value.song?.sourceId != sourceId) return
        started = false
        startRequest?.cancel()
        loading?.cancel()
        bufferingMonitor.onError()
        instance?.stop()
        _state.update {
            it.copy(
                playing = false,
                buffering = false,
                bufferingBytesPerSec = null,
                error = "存储卷已移除，请重新连接后按播放重试",
            )
        }
    }

    fun release() {
        stop()
        bufferingMonitor.clearMedia()
        instance?.release()
        instance = null
        _state.update { PlaybackState(vocalCut = it.vocalCut) }
    }

    private fun load(row: QueueRow) {
        loading?.cancel()
        val loadToken = bufferingMonitor.prepareSongLoad()
        _state.update {
            PlaybackState(
                queueId = row.queueId,
                singer = row.singer,
                buffering = true,
                bufferingBytesPerSec = null,
                vocalCut = it.vocalCut,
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
                _state.update { it.copy(song = song, durationMs = song.durationMs ?: 0) }
                val media =
                    MediaItem
                        .Builder()
                        .setMediaId(row.queueId.toString())
                        .setUri(SourceDataSource.buildSongUri(song.id, loadToken))
                        .setMimeType(if (song.format == "FLAC") MimeTypes.AUDIO_FLAC else MimeTypes.AUDIO_MPEG)
                        .setMediaMetadata(
                            MediaMetadata
                                .Builder()
                                .setTitle(song.title)
                                .setArtist(song.artist)
                                .build(),
                        ).build()
                bufferingMonitor.activateMedia(loadToken)
                player.setMediaItem(media)
                player.prepare()
                player.play()
            }
    }

    private inline fun performPlayerSeek(block: () -> Unit) {
        inEngineSeek = true
        try {
            block()
        } finally {
            inEngineSeek = false
        }
    }

    private fun createPlayer(): ExoPlayer {
        val renderers =
            object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioOutputPlaybackParams: Boolean,
                ): AudioSink =
                    DefaultAudioSink
                        .Builder(context)
                        .setAudioProcessors(arrayOf(processor))
                        .setEnableFloatOutput(false)
                        .build()
            }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        return ExoPlayer
            .Builder(context, renderers)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    DataSource.Factory { SourceDataSource(library, sources, bufferingMonitor) },
                ),
            ).setAudioAttributes(
                AudioAttributes
                    .Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            ).setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .also { p ->
                p.addListener(
                    object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            val isBuffering =
                                (loading?.isActive == true) || (playbackState == Player.STATE_BUFFERING && p.playWhenReady)
                            val speed = bufferingMonitor.syncState(isBuffering)
                            _state.update {
                                it.copy(
                                    playing = p.isPlaying,
                                    buffering = isBuffering,
                                    bufferingBytesPerSec = speed,
                                )
                            }
                            if (playbackState == Player.STATE_ENDED) next()
                        }

                        override fun onPlayWhenReadyChanged(
                            playWhenReady: Boolean,
                            reason: Int,
                        ) {
                            if (playWhenReady) {
                                started = true
                            } else {
                                started = false
                                bufferingMonitor.onPauseOrStop()
                            }
                            val isBuffering =
                                (loading?.isActive == true) || (p.playbackState == Player.STATE_BUFFERING && playWhenReady)
                            val speed = bufferingMonitor.syncState(isBuffering)
                            _state.update {
                                it.copy(
                                    playing = p.isPlaying,
                                    buffering = isBuffering,
                                    bufferingBytesPerSec = speed,
                                )
                            }
                        }

                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo,
                            reason: Int,
                        ) {
                            if (reason == Player.DISCONTINUITY_REASON_SEEK && !inEngineSeek) {
                                bufferingMonitor.onSeek(activateIfPlaying = p.playWhenReady)
                                _state.update { it.copy(bufferingBytesPerSec = null) }
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            started = false
                            bufferingMonitor.onError()
                            val cause = generateSequence(error as Throwable) { it.cause }.filterIsInstance<IOException>().lastOrNull()
                            _state.update {
                                it.copy(
                                    playing = false,
                                    buffering = false,
                                    bufferingBytesPerSec = null,
                                    error = cause?.message ?: error.errorCodeName,
                                )
                            }
                        }
                    },
                )
            }
    }
}
