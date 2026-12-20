@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class ExoPlayerHost(
    private val context: Context,
    private val scope: CoroutineScope,
    private val processor: KaraokeAudioProcessor,
    private val bufferingMonitor: PlaybackBufferingMonitor,
    private val state: MutableStateFlow<PlaybackState>,
    private val isLoading: () -> Boolean,
    private val cachedBytes: () -> Long,
    private val sampleVocal: (Long) -> String,
    private val onPlaybackEnded: () -> Unit,
    private val onPlayWhenReady: (Boolean) -> Unit,
    private val onExternalSeek: (Long) -> Unit,
    private val onError: (PlaybackException) -> Unit,
) {
    var instance: ExoPlayer? = null
        private set
    var released = false
        private set
    private var inEngineSeek = false
    private var positionPollingJob: Job? = null

    val player: ExoPlayer
        get() = instance ?: createPlayer().also { instance = it }

    fun seek(block: () -> Unit) {
        inEngineSeek = true
        try {
            block()
        } finally {
            inEngineSeek = false
        }
    }

    fun release() {
        stopPositionPolling()
        released = true
        instance?.release()
        instance = null
    }

    private fun syncPlaybackFlags(player: ExoPlayer) {
        val buffering = isLoading() || (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady)
        val speed = bufferingMonitor.sample()
        state.update { it.copy(playing = player.isPlaying, buffering = buffering, downloadBytesPerSec = speed) }
    }

    private fun startPositionPolling(player: ExoPlayer) {
        if (positionPollingJob?.isActive == true) return
        positionPollingJob =
            scope.launch {
                while (player.isPlaying) {
                    val positionMs = player.currentPosition.coerceAtLeast(0)
                    val vocalStatus = sampleVocal(positionMs)
                    syncPlaybackFlags(player)
                    val cached = cachedBytes()
                    state.update {
                        it.copy(
                            cachedBytes = cached,
                            positionMs = positionMs,
                            durationMs = player.duration.takeIf { duration -> duration > 0 } ?: it.song?.durationMs ?: 0,
                            sampledAtNs = System.nanoTime(),
                            vocalStatus = vocalStatus,
                        )
                    }
                    delay(100)
                }
            }
    }

    private fun stopPositionPolling() {
        positionPollingJob?.cancel()
        positionPollingJob = null
    }

    private fun createPlayer(): ExoPlayer {
        released = false
        val renderers =
            object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioOutputPlaybackParams: Boolean,
                ): AudioSink {
                    val sink =
                        DefaultAudioSink
                            .Builder(context)
                            .setAudioProcessors(arrayOf(processor))
                            .setEnableFloatOutput(false)
                            .build()
                    return VocalAudioSink(sink, processor)
                }
            }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val loadControl =
            DefaultLoadControl
                .Builder()
                .setBufferDurationsMs(30_000, 50_000, 1_000, 1_500)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        return ExoPlayer
            .Builder(context, renderers)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes
                    .Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            ).setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .also { player ->
                player.addListener(
                    object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            syncPlaybackFlags(player)
                            if (playbackState == Player.STATE_ENDED) onPlaybackEnded()
                        }

                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            if (isPlaying) {
                                startPositionPolling(player)
                            } else {
                                stopPositionPolling()
                                state.update {
                                    it.copy(
                                        playing = false,
                                        positionMs = player.currentPosition.coerceAtLeast(0),
                                        sampledAtNs = System.nanoTime(),
                                    )
                                }
                            }
                        }

                        override fun onPlayWhenReadyChanged(
                            playWhenReady: Boolean,
                            reason: Int,
                        ) {
                            onPlayWhenReady(playWhenReady)
                            if (!playWhenReady) bufferingMonitor.onPauseOrStop()
                            syncPlaybackFlags(player)
                        }

                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo,
                            reason: Int,
                        ) {
                            if (reason == Player.DISCONTINUITY_REASON_SEEK && !inEngineSeek) onExternalSeek(newPosition.positionMs)
                        }

                        override fun onPlayerError(error: PlaybackException) = onError(error)
                    },
                )
            }
    }
}
