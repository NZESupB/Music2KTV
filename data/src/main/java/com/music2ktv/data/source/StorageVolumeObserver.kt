package com.music2ktv.data.source

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import java.io.Closeable

class StorageVolumeObserver(
    context: Context,
    private val onVolumeEvent: (action: String, path: String) -> Unit,
) : Closeable {
    private val appContext = context.applicationContext

    @Volatile private var closed = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (closed) return
                val path = intent.data?.path ?: return
                onVolumeEvent(intent.action ?: return, path)
            }
        }

    init {
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
                addDataScheme("file")
            }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            appContext.unregisterReceiver(receiver)
        }
    }
}
