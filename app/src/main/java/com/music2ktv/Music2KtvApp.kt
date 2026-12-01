package com.music2ktv

import android.app.Application
import android.content.Context
import com.music2ktv.data.audio.MicrophoneMonitor
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.lan.LanController
import com.music2ktv.data.lan.LanOwner
import com.music2ktv.data.lan.RepositoryLanActions
import com.music2ktv.data.library.ArtworkRepository
import com.music2ktv.data.library.Library
import com.music2ktv.data.library.LibraryScanner
import com.music2ktv.data.library.RoomSongStore
import com.music2ktv.data.library.ScanManager
import com.music2ktv.data.lyrics.LyricsRepository
import com.music2ktv.data.playback.PlaybackEngine
import com.music2ktv.data.playback.PlaybackOwner
import com.music2ktv.data.security.KeystoreCredentialCipher
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.source.StorageMonitor
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.data.source.StorageVolumes
import com.music2ktv.data.template.TemplateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** 手写依赖容器：进程内单例，生命周期与 Application 一致。 */
class AppContainer(
    private val context: Context,
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val db = MusicDatabase.create(context)
    val library = Library(db)
    val sources = SourceRepository(db, KeystoreCredentialCipher(), context = context)
    val scans = ScanManager(appScope, sources, LibraryScanner(RoomSongStore(db)))
    val storage = StorageMonitor(context, appScope, sources, scans) { playback }
    val playback by lazy { PlaybackEngine(context, appScope, library, sources) }
    val preferences = Preferences(context)
    val lyrics by lazy { LyricsRepository(appScope, playback, sources, db.lyricsDao(), preferences) }
    val templates by lazy { TemplateRepository(db, preferences, appScope) }
    val artwork by lazy { ArtworkRepository(context, sources) }
    val microphone by lazy { MicrophoneMonitor(context, appScope) }
    val lan by lazy {
        LanController(
            context,
            appScope,
            RepositoryLanActions(library, sources, scans, playback, lyrics, templates, preferences) {
                if (StorageVolumes.hasAccess(context)) storageVolumes() else emptyList()
            },
        )
    }

    fun storageVolumes(): List<StorageVolumeInfo> = StorageVolumes.list(context)
}

class Music2KtvApp :
    Application(),
    PlaybackOwner,
    LanOwner {
    override val lanController: LanController get() = container.lan
    override val playbackEngine: PlaybackEngine get() = container.playback
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
