package com.music2ktv.data.lan

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class LanService : Service() {
    private val controller get() = (application as LanOwner).lanController
    private var foregroundReady = false

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >=
            26
        ) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "手机点歌", NotificationManager.IMPORTANCE_LOW))
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val notification =
            NotificationCompat
                .Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Music2KTV 手机点歌已开启")
                .setContentText("在电视的「手机点歌」页扫码连接；可随时关闭。")
                .setContentIntent(
                    launch?.let {
                        PendingIntent.getActivity(
                            this,
                            0,
                            it,
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        )
                    },
                ).setOngoing(true)
                .build()
        try {
            ServiceCompat.startForeground(
                this,
                1002,
                notification,
                if (Build.VERSION.SDK_INT >=
                    29
                ) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    0
                },
            )
            foregroundReady = true
        } catch (e: IllegalStateException) {
            controller.failForegroundStart("系统拒绝将手机点歌置入前台", e)
            stopSelf()
        } catch (e: SecurityException) {
            controller.failForegroundStart("缺少手机点歌前台服务权限", e)
            stopSelf()
        } catch (e: RuntimeException) {
            controller.failForegroundStart("手机点歌前台服务初始化失败", e)
            stopSelf()
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (!foregroundReady) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        controller.open()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        controller.close()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "lan-control"
    }
}
