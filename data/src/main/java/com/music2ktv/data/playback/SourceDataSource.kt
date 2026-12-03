@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.library.Library
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.engine.io.CachedSource
import com.music2ktv.engine.io.RemoteReadObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.URI

/** 提供给 [SourceDataSource] 的文件系统打开器，可透传整块或流式读取观测器。 */
internal fun interface ObservedFsOpener {
    fun open(
        config: SourceConfig,
        observer: RemoteReadObserver?,
    ): SourceFs
}

/** Media3 加载线程使用，URI 只含数据库歌曲 id 与临时加载令牌，凭据不会出现在播放地址里。 */
class SourceDataSource internal constructor(
    private val loadSong: suspend (Long) -> SongEntity?,
    private val loadConfig: suspend (Long) -> SourceConfig,
    private val openObservedFs: ObservedFsOpener,
    private val sessionOpener: ((Long?) -> RemoteReadSession?)? = null,
) : BaseDataSource(true) {
    internal constructor(
        loadSong: suspend (Long) -> SongEntity?,
        loadConfig: suspend (Long) -> SourceConfig,
        openFs: (SourceConfig, ((Int) -> Unit)?) -> SourceFs,
        sessionOpener: ((Long?) -> RemoteReadSession?)? = null,
    ) : this(
        loadSong = loadSong,
        loadConfig = loadConfig,
        openObservedFs =
            ObservedFsOpener { config, observer ->
                openFs(config, observer?.let { obs -> obs::onBytesRead })
            },
        sessionOpener = sessionOpener,
    )

    internal constructor(
        library: Library,
        sources: SourceRepository,
        monitor: PlaybackBufferingMonitor,
    ) : this(
        loadSong = library::song,
        loadConfig = sources::config,
        openObservedFs =
            ObservedFsOpener { config, observer ->
                sources.openFs(config, readObserver = observer)
            },
        sessionOpener = monitor::openRemoteSession,
    )

    constructor(
        library: Library,
        sources: SourceRepository,
        onRemoteBytesRead: ((Int) -> Unit)? = null,
    ) : this(
        loadSong = library::song,
        loadConfig = sources::config,
        openFs = sources::openFs,
        sessionOpener =
            onRemoteBytesRead?.let { callback ->
                {
                    object : RemoteReadSession {
                        override fun beginReadCall(): Long = 1L

                        override fun recordBytes(
                            callEpoch: Long,
                            bytes: Int,
                        ) {
                            callback(bytes)
                        }

                        override fun close() = Unit
                    }
                }
            },
    )

    private var fs: SourceFs? = null
    private var source: CachedSource? = null
    private var readSession: RemoteReadSession? = null
    private val activeCallEpoch = ThreadLocal<Long>()
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val result =
            openRequest(
                uriString = dataSpec.uri.toString(),
                startPosition = dataSpec.position,
                requestedLength = dataSpec.length,
            )
        uri = dataSpec.uri
        opened = true
        transferStarted(dataSpec)
        return result
    }

    internal fun openRequest(
        uriString: String,
        startPosition: Long = 0L,
        requestedLength: Long = C.LENGTH_UNSET.toLong(),
    ): Long {
        closeInternal()
        try {
            val (id, loadToken) = parseSongRequest(uriString) ?: throw IOException("无效歌曲地址")
            val song = runBlocking(Dispatchers.IO) { loadSong(id) } ?: throw IOException("歌曲已被移除")
            val config = runBlocking(Dispatchers.IO) { loadConfig(song.sourceId) }
            val session = if (config is SourceConfig.Local) null else sessionOpener?.invoke(loadToken)
            readSession = session
            val observer: RemoteReadObserver? =
                session?.let { boundSession ->
                    object : RemoteReadObserver {
                        override fun onBytesRead(bytes: Int) {
                            val epoch = activeCallEpoch.get()
                            if (epoch != null) boundSession.recordBytes(epoch, bytes)
                        }

                        override fun setBlockingReadInFlight(inFlight: Boolean) {
                            val epoch = activeCallEpoch.get()
                            if (epoch != null) boundSession.setBlockingReadInFlight(epoch, inFlight)
                        }

                        override fun onTimedBytesRead(
                            bytes: Int,
                            elapsedNs: Long,
                        ) {
                            val epoch = activeCallEpoch.get()
                            if (epoch != null) boundSession.recordTimedBytes(epoch, bytes, elapsedNs)
                        }
                    }
                }
            val fileSystem = openObservedFs.open(config, observer)
            fs = fileSystem
            source = CachedSource(fileSystem.openRandomAccess(song.path, song.size))
            if (startPosition < 0 || startPosition > song.size) throw IOException("播放位置超过文件长度")
            position = startPosition
            remaining =
                if (requestedLength == C.LENGTH_UNSET.toLong()) {
                    song.size - position
                } else {
                    minOf(requestedLength, song.size - position)
                }
            return remaining
        } catch (e: Exception) {
            closeInternal()
            if (e is IOException) throw e
            throw IOException("无法打开歌曲：${e.message}", e)
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val currentSource = source ?: throw IOException("播放源未打开")
        val session = readSession
        val epoch = session?.beginReadCall()
        if (epoch != null && epoch != PlaybackBufferingMonitor.INVALID_EPOCH) {
            activeCallEpoch.set(epoch)
        } else {
            activeCallEpoch.remove()
        }
        val data =
            try {
                currentSource.readUpTo(position, minOf(length.toLong(), remaining).toInt())
            } finally {
                activeCallEpoch.remove()
            }
        if (data.isEmpty()) return C.RESULT_END_OF_INPUT
        data.copyInto(buffer, offset)
        position += data.size
        remaining -= data.size
        if (opened) bytesTransferred(data.size)
        return data.size
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            closeInternal()
        } finally {
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun closeInternal() {
        activeCallEpoch.remove()
        try {
            readSession?.close()
        } finally {
            readSession = null
            try {
                fs?.close()
            } finally {
                fs = null
                source = null
            }
        }
    }

    companion object {
        internal fun buildSongUri(
            songId: Long,
            loadToken: Long,
        ): String = "ktv://song/$songId?load=$loadToken"

        internal fun parseSongRequest(uri: String): Pair<Long, Long?>? {
            val parsed = runCatching { URI(uri) }.getOrNull() ?: return null
            val id =
                parsed.path
                    ?.trim('/')
                    ?.substringAfterLast('/')
                    ?.toLongOrNull() ?: return null
            val loadToken =
                parsed.rawQuery
                    ?.split('&')
                    ?.firstNotNullOfOrNull { param ->
                        val idx = param.indexOf('=')
                        if (idx > 0 && param.substring(0, idx) == "load") {
                            param.substring(idx + 1).toLongOrNull()
                        } else {
                            null
                        }
                    }
            return id to loadToken
        }
    }
}
