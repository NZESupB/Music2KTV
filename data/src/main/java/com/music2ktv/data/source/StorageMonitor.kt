package com.music2ktv.data.source

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.library.ScanManager
import com.music2ktv.data.playback.PlaybackEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 应用进程内监听；离线只取消操作，保留曲库与队列。 */
class StorageMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sources: SourceRepository,
    private val scans: ScanManager,
    private val playback: () -> PlaybackEngine,
) {
    private val _volumes = MutableStateFlow<List<StorageVolumeInfo>>(emptyList())
    val volumes = _volumes.asStateFlow()
    private var event: Job? = null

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
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    val mount = intent.data?.path ?: return
                    event?.cancel()
                    event =
                        scope.launch {
                            refresh()
                            val affected =
                                withContext(Dispatchers.IO) {
                                    val root = File(mount).canonicalPath.trimEnd('/')
                                    sources.observe().first().filter {
                                        if (it.type != SourceType.LOCAL) {
                                            false
                                        } else {
                                            val source = File(it.address).canonicalPath.trimEnd('/')
                                            source == root || source.startsWith("$root/") || root.startsWith("$source/")
                                        }
                                    }
                                }
                            if (intent.action == Intent.ACTION_MEDIA_MOUNTED) {
                                if (StorageVolumes.hasAccess(context)) affected.forEach { scans.scan(it.id) }
                            } else {
                                affected.forEach {
                                    scans.cancel(it.id)
                                    playback().sourceUnavailable(it.id)
                                }
                            }
                        }
                }
            },
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        refresh()
    }

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            _volumes.value = if (StorageVolumes.hasAccess(context)) StorageVolumes.list(context) else emptyList()
        }
    }
}
