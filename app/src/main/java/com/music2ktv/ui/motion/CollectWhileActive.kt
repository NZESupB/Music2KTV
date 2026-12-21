package com.music2ktv.ui.motion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

@Composable
internal fun <T> Flow<T>.collectWhileActive(
    active: Boolean,
    initialValue: T,
): State<T> = (if (active) this else emptyFlow()).collectAsStateWithLifecycle(initialValue = initialValue)
