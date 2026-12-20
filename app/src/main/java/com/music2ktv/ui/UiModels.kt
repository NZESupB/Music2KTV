package com.music2ktv.ui

import com.music2ktv.data.library.FolderRow

data class ToastMessage(
    val id: Long,
    val text: String,
)

sealed interface SourceFormState {
    data object Idle : SourceFormState

    data object Testing : SourceFormState

    data class Error(
        val message: String,
    ) : SourceFormState

    data object Saved : SourceFormState
}

enum class BrowseMode(
    val label: String,
) {
    SEARCH("首字母"),
    ARTIST("歌手"),
    FOLDER("文件夹"),
}

data class BrowseSelection(
    val mode: BrowseMode = BrowseMode.SEARCH,
    val artist: String? = null,
    val folder: FolderRow? = null,
    val page: Int = 0,
)
