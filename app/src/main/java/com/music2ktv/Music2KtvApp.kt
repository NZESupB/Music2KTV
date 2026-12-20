package com.music2ktv

import android.app.Application
import android.content.Context
import com.music2ktv.data.audio.MicrophoneMonitor
import com.music2ktv.data.coordinator.SourceEditCoordinator
import com.music2ktv.data.coordinator.SourceMaintenance
import com.music2ktv.data.coordinator.StorageMonitor
import com.music2ktv.data.core.HttpClients
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.lan.LanController
import com.music2ktv.data.lan.LanOwner
import com.music2ktv.data.lan.RepositoryLanActions
import com.music2ktv.data.library.ArtworkRepository
import com.music2ktv.data.library.Library
import com.music2ktv.data.library.RoomSongStore
import com.music2ktv.data.library.ScanManager
import com.music2ktv.data.lyrics.LyricsRepository
import com.music2ktv.data.lyrics.OnlineLyrics
import com.music2ktv.data.playback.PlaybackCache
import com.music2ktv.data.playback.PlaybackEngine
import com.music2ktv.data.playback.PlaybackOwner
import com.music2ktv.data.security.KeystoreCredentialCipher
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.data.source.StorageVolumes
import com.music2ktv.data.update.UpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** 手写依赖容器：进程内单例，生命周期与 Application 一致。 */
class AppContainer(
    private val context: Context,
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val sharedHttpClient: OkHttpClient = HttpClients.shared()
    private val db = MusicDatabase.create(context)
    val library = Library(db)
    val sources = SourceRepository(db, KeystoreCredentialCipher(), context = context, sharedClient = sharedHttpClient)
    val scans =
        ScanManager(
            scope = appScope,
            store = RoomSongStore(db),
            loadConfig = sources::config,
            openFs = { config -> sources.openFs(config) },
            recordScan = sources::recordScan,
        )
    val storage = StorageMonitor(context, appScope, sources, scans) { playback }
    val preferences = Preferences(context)
    val playbackCache by lazy { PlaybackCache(context, preferences) }
    val playback by lazy { PlaybackEngine(context, appScope, library, sources, playbackCache, preferences, sharedHttpClient) }

    /** 源编辑/删除的提交后编排（G6）：验证可取消、提交后维护与重扫由门禁内受控收尾完成。 */
    val sourceEdits by lazy {
        SourceEditCoordinator(
            repository = sources,
            scans = scans,
            maintenance =
                object : SourceMaintenance {
                    // 旧 key 来自提交事务内、删除旧行之前的快照；此处**不能**重新查询歌曲表
                    // （身份变化时旧行已删除，重查恒为空，旧缓存会一直残留）。
                    override suspend fun afterEdit(
                        sourceId: Long,
                        identityChanged: Boolean,
                        staleCacheKeys: List<String>,
                    ) {
                        val retired = playback.sourceEdited(sourceId)
                        if (identityChanged) playback.evictCache(staleCacheKeys, retired)
                    }

                    override suspend fun afterDelete(
                        sourceId: Long,
                        staleCacheKeys: List<String>,
                    ) {
                        val retired = playback.sourceDeleted(sourceId)
                        playback.evictCache(staleCacheKeys, retired)
                    }
                },
        )
    }
    val lyrics by lazy {
        LyricsRepository(
            appScope,
            playback,
            sources,
            db.lyricsDao(),
            preferences,
            online =
                OnlineLyrics(
                    client = sharedHttpClient.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build(),
                    userAgent = "Music2KTV/${BuildConfig.VERSION_NAME}",
                ),
            playbackCache = playbackCache,
        )
    }
    val artwork by lazy { ArtworkRepository(context, sources, playbackCache = playbackCache, sharedClient = sharedHttpClient) }
    val updates by lazy { UpdateManager(context, appScope, preferences, sharedClient = sharedHttpClient) }
    private var microphoneCreated = false
    val microphone by lazy { MicrophoneMonitor(context, appScope).also { microphoneCreated = true } }
    val lan by lazy {
        LanController(
            context,
            appScope,
            RepositoryLanActions(library, sources, scans, playback, lyrics) {
                if (StorageVolumes.hasAccess(context)) storageVolumes() else emptyList()
            },
        )
    }

    fun storageVolumes(): List<StorageVolumeInfo> = StorageVolumes.list(context)

    init {
        // SimpleCache 首次创建要读盘重建索引，预热到 IO 线程，避免首次播放阻塞主线程
        appScope.launch(Dispatchers.IO) { runCatching { playbackCache.prepare() } }
        // 冷启动自动清理 cacheDir/updates/ 内的已安装旧版 APK 与超期 .part 残留
        updates.cleanupUpdatesDirAsync()
    }

    fun close() {
        if (microphoneCreated) microphone.close()
        storage.close()
        appScope.cancel()
    }
}

class Music2KtvApp :
    Application(),
    PlaybackOwner,
    LanOwner {
    override val lanController: LanController get() = container.lan
    override val playbackEngine: PlaybackEngine get() = container.playback
    private var containerCreated = false
    val container by lazy { AppContainer(this).also { containerCreated = true } }

    override fun onTerminate() {
        if (containerCreated) container.close()
        super.onTerminate()
    }
}
