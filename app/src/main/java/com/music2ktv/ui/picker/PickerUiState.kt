package com.music2ktv.ui.picker

import com.music2ktv.data.db.ArtistRow
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongRow
import com.music2ktv.data.lan.LanState
import com.music2ktv.data.library.FolderRow
import com.music2ktv.data.library.ScanState
import com.music2ktv.ui.BrowseMode
import com.music2ktv.ui.BrowseSelection
import com.music2ktv.ui.ToastMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

internal const val PICKER_PAGE_SIZE = 100
internal const val PICKER_MAX_QUERY = 8
internal const val PICKER_ROWS = 5

internal data class PickerUiState(
    val browse: BrowseSelection = BrowseSelection(),
    val queue: List<QueueRow> = emptyList(),
    val currentId: Long? = null,
    val artists: List<ArtistRow> = emptyList(),
    val folders: List<FolderRow> = emptyList(),
    val scans: Map<Long, ScanState> = emptyMap(),
    val songCount: Int = 0,
    val addingSongs: Set<Long> = emptySet(),
    val lan: LanState = LanState(),
    val lanAutoStart: Boolean = false,
    val toast: ToastMessage? = null,
)

internal data class PickerActions(
    val browseMode: (BrowseMode) -> Unit = {},
    val browseArtist: (String) -> Unit = {},
    val browseFolder: (FolderRow) -> Unit = {},
    val browsePage: (Int) -> Unit = {},
    val songs: (String, BrowseSelection) -> Flow<List<SongRow>> = { _, _ -> flowOf(emptyList()) },
    val enqueue: (SongRow, (() -> Unit)?) -> Unit = { _, _ -> },
    val startLan: () -> Unit = {},
)
