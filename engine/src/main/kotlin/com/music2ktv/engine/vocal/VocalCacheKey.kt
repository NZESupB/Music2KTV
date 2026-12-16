package com.music2ktv.engine.vocal

import com.music2ktv.engine.io.SongCacheKey
import java.security.MessageDigest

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
        val digest = MessageDigest.getInstance("SHA-256").digest("$songKey\u0000$modelVersion".toByteArray(Charsets.UTF_8))
        return "vocal-" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
