package com.music2ktv.engine.vocal

import com.music2ktv.engine.io.Digests
import com.music2ktv.engine.io.SongCacheKey

/** 独立分轨缓存命名空间；不改变播放缓存 key，模型升级后也不会读取旧分轨。 */
object VocalCacheKey {
    fun fromUri(
        uri: String,
        modelVersion: String,
    ): String? = SongCacheKey.describe(uri)?.let { fromSongKey(it.key, modelVersion) }

    fun fromSongKey(
        songKey: String,
        modelVersion: String,
    ): String {
        require(songKey.isNotBlank() && modelVersion.isNotBlank())
        return "vocal-" + Digests.sha256Hex("$songKey\u0000$modelVersion")
    }
}
