@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import com.music2ktv.data.settings.SettingsStore

open class PlaybackCache(
    context: Context,
    preferences: SettingsStore,
) : AudioCacheStore(context, preferences)
