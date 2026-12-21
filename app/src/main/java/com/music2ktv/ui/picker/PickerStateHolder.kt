package com.music2ktv.ui.picker

import com.music2ktv.AppContainer
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongRow
import com.music2ktv.data.library.FolderRow
import com.music2ktv.data.library.LibraryStorageException
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.BrowseSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
internal class PickerStateHolder(
    private val app: AppContainer,
    private val scope: CoroutineScope,
    private val toast: (String) -> Unit,
) {
    private val browse = MutableStateFlow(BrowseSelection())
    private val addingSongs = MutableStateFlow<Set<Long>>(emptySet())
    val queue = app.library.queue().stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())
    private val categories =
        browse.flatMapLatest { selection ->
            when (selection.mode) {
                BrowseMode.ARTIST ->
                    app.library.artists().combine(
                        flowOf(emptyList<FolderRow>()),
                    ) { artists, folders -> artists to folders }
                BrowseMode.FOLDER ->
                    flowOf(emptyList<com.music2ktv.data.db.ArtistRow>()).combine(app.library.folders()) { artists, folders ->
                        artists to
                            folders
                    }
                BrowseMode.SEARCH -> flowOf(emptyList<com.music2ktv.data.db.ArtistRow>() to emptyList())
            }
        }
    val state =
        combine(browse, addingSongs, categories, app.scans.states, app.library.songCount()) { selection, adding, groups, scans, total ->
            PickerUiState(
                browse = selection,
                addingSongs = adding,
                artists = groups.first,
                folders = groups.second,
                scans = scans,
                songCount = total,
            )
        }.stateIn(scope, SharingStarted.WhileSubscribed(), PickerUiState())

    val actions =
        PickerActions(
            browseMode = { browse.value = BrowseSelection(it) },
            browseArtist = { browse.value = BrowseSelection(BrowseMode.ARTIST, artist = it) },
            browseFolder = { browse.value = BrowseSelection(BrowseMode.FOLDER, folder = it) },
            browsePage = { delta -> browse.value = browse.value.let { it.copy(page = (it.page + delta).coerceAtLeast(0)) } },
            songs = ::songs,
            enqueue = ::enqueue,
            startLan = app.lan::start,
        )

    private fun songs(
        query: String,
        batch: BrowseSelection,
    ): Flow<List<SongRow>> =
        app.library.search(
            query,
            PICKER_PAGE_SIZE + 1,
            batch.page * PICKER_PAGE_SIZE,
            batch.artist,
            batch.folder?.sourceId,
            batch.folder?.let { if (it.path.isEmpty()) "" else "${it.path}/" },
        )

    private fun enqueue(
        song: SongRow,
        onDuplicate: (() -> Unit)?,
    ) {
        scope.launch {
            if (song.id in addingSongs.value) {
                toast("「${song.title}」正在点歌，请稍候")
                return@launch
            }
            addingSongs.value += song.id
            try {
                val position =
                    if (onDuplicate ==
                        null
                    ) {
                        app.library.enqueue(song.id)
                    } else {
                        app.library.enqueueIfAbsent(song.id) ?: return@launch onDuplicate()
                    }
                toast("已点「${song.title}」· 排在第 $position 位")
            } catch (error: LibraryStorageException) {
                toast("点歌失败，请检查曲库 · ${error.cause?.javaClass?.simpleName}")
            } finally {
                addingSongs.value -= song.id
            }
        }
    }

    fun moveToTop(item: QueueRow) =
        scope.launch {
            try {
                app.library.moveToTop(item.queueId)
                toast("「${item.title}」已排到下一首")
            } catch (error: LibraryStorageException) {
                toast("调整队列失败：${error.message}")
            }
        }

    fun removeFromQueue(item: QueueRow) =
        scope.launch {
            try {
                app.library.removeFromQueue(item.queueId)
                toast("已移除「${item.title}」")
            } catch (error: LibraryStorageException) {
                toast("移除歌曲失败：${error.message}")
            }
        }
}
