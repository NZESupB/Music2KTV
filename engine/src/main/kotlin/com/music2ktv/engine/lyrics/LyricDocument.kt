package com.music2ktv.engine.lyrics

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class LyricDocument(
    val candidate: LyricCandidate,
    val lyrics: Lyrics,
)

/** 缓存正文不兼容当前结构：可安全重建，区别于数据库或其他无关失败。 */
class LyricsCacheFormatException(
    cause: Throwable,
) : RuntimeException("lyrics cache format incompatible", cause)

/** 缓存完整的已解析时间轴，SYLT 逐字信息也能无损保存。 */
object LyricDocumentCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(documents: List<LyricDocument>): String = json.encodeToString(documents)

    fun decode(text: String): List<LyricDocument> =
        try {
            json.decodeFromString(text)
        } catch (e: SerializationException) {
            throw LyricsCacheFormatException(e)
        }
}
