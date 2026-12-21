package com.music2ktv.data.coordinator

import android.content.Context
import android.content.Intent
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.library.ScanManager
import com.music2ktv.data.playback.PlaybackEngine
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.data.source.StorageVolumeObserver
import com.music2ktv.data.source.StorageVolumes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/** 应用进程内监听；离线只取消操作，保留曲库与队列。 */
class StorageMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sources: SourceRepository,
    private val scans: ScanManager,
    private val playback: () -> PlaybackEngine,
) : Closeable {
    private val _volumes = MutableStateFlow<List<StorageVolumeInfo>>(emptyList())
    val volumes = _volumes.asStateFlow()
    private var event: Job? = null
    private var refreshJob: Job? = null
    private var closed = false
    private val observer =
        StorageVolumeObserver(context) { action, mount ->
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
                    if (action == Intent.ACTION_MEDIA_MOUNTED) {
                        if (StorageVolumes.hasAccess(context)) affected.forEach { scans.scan(it.id) }
                    } else {
                        affected.forEach {
                            scans.cancel(it.id)
                            playback().sourceUnavailable(it.id)
                        }
                    }
                }
        }

    init {
        refresh()
    }

    override fun close() {
        if (closed) return
        closed = true
        event?.cancel()
        refreshJob?.cancel()
        observer.close()
    }

    fun refresh() {
        if (closed) return
        refreshJob?.cancel()
        refreshJob =
            scope.launch(Dispatchers.IO) {
                _volumes.value = if (StorageVolumes.hasAccess(context)) StorageVolumes.list(context) else emptyList()
            }
    }
}
