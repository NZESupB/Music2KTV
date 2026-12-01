package com.music2ktv.engine.lyrics

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class LyricDocument(
    val candidate: LyricCandidate,
    val lyrics: Lyrics,
)

/** 缓存完整的已解析时间轴，SYLT 逐字信息也能无损保存。 */
object LyricDocumentCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(documents: List<LyricDocument>): String = json.encodeToString(documents)

    fun decode(text: String): List<LyricDocument> = json.decodeFromString(text)
}
