@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** Application 提供进程唯一的播放引擎，data 模块不依赖 app。 */
interface PlaybackOwner {
    val playbackEngine: PlaybackEngine
}

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val engine get() = (application as PlaybackOwner).playbackEngine

    override fun onCreate() {
        super.onCreate()
        val player =
            object : ForwardingPlayer(engine.player) {
                override fun getAvailableCommands(): Player.Commands =
                    super
                        .getAvailableCommands()
                        .buildUpon()
                        .add(Player.COMMAND_SEEK_TO_NEXT)
                        .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                        .build()

                override fun seekToNext() = engine.next()

                override fun seekToNextMediaItem() = engine.next()

                override fun hasNextMediaItem(): Boolean = engine.queue.value.size > 1
            }
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).setChannelId(CHANNEL).build())
        session = MediaSession.Builder(this, player).build().also { addSession(it) }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // 准备中立即暂停也必须在系统时限内建立前台通知，之后由 Media3 更新同一个通知。
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "演唱播放", NotificationManager.IMPORTANCE_LOW))
        }
        val notification =
            NotificationCompat
                .Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(
                    engine.state.value.song
                        ?.title ?: "Music2KTV",
                ).setContentText("演唱播放服务")
                .setOngoing(true)
                .build()
        ServiceCompat.startForeground(
            this,
            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
        )
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        session?.release()
        session = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        engine.stop()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "playback"
    }
}
