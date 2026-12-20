package com.music2ktv.ui.sources

import com.music2ktv.data.library.ScanState
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.ui.SourceFormState

data class SourcesUiState(
    val sources: List<SourceInfo> = emptyList(),
    val scans: Map<Long, ScanState> = emptyMap(),
    val formState: SourceFormState = SourceFormState.Idle,
    val volumes: List<StorageVolumeInfo> = emptyList(),
)

data class SourcesActions(
    val onBeginAdd: () -> Unit = {},
    val onBeginEdit: (SourceInfo) -> Unit = {},
    val onResetForm: () -> Unit = {},
    val onScan: (Long) -> Unit = {},
    val onDelete: (SourceInfo) -> Unit = {},
    val onRefreshStorage: () -> Unit = {},
    val onSubmitNew: (String, SourceConfig) -> Unit = { _, _ -> },
    val onSubmitEdit: (String, SourceConfig, SourceRepository.PasswordChange) -> Unit = { _, _, _ -> },
)
