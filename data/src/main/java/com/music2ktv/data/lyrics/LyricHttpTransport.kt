package com.music2ktv.data.lyrics

import com.music2ktv.data.core.readBytesLimited
import com.music2ktv.engine.lyrics.LrcParser
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

internal class LyricHttpTransport(
    private val client: OkHttpClient,
    private val userAgent: String,
    private val baseUrl: String,
    private val referer: String?,
) {
    fun request(
        path: String,
        params: Map<String, String>,
    ): JsonObject = requestElement(path, params) as? JsonObject ?: throw IOException("歌词接口未返回对象")

    fun requestElement(
        path: String,
        params: Map<String, String>,
    ): JsonElement {
        val url =
            baseUrl
                .toHttpUrl()
                .newBuilder()
                .addPathSegments(path)
                .apply { params.forEach { (key, value) -> addQueryParameter(key, value) } }
                .build()
        val request = Request.Builder().url(url).header("User-Agent", userAgent)
        referer?.let { request.header("Referer", it) }
        client.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw LyricHttpFailure(response.code)
            response.body.byteStream().use { stream ->
                val bytes = stream.readBytesLimited(2 * 1024 * 1024, "歌词响应超过大小限制")
                return Json.parseToJsonElement(String(bytes, Charsets.UTF_8))
            }
        }
    }
}

internal class LyricHttpFailure(
    val status: Int,
) : IOException("歌词服务 HTTP $status")

internal fun JsonElement.requireObj(field: String): JsonObject = this as? JsonObject ?: throw IllegalArgumentException("歌词响应结构异常：$field")

internal fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: JsonObject(emptyMap())

internal fun JsonObject.array(key: String): List<JsonElement> {
    val value = this[key] ?: return emptyList()
    if (value is JsonNull) return emptyList()
    return value as? JsonArray ?: throw IllegalArgumentException("歌词响应结构异常：$key")
}

internal fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun lyricDocument(
    candidate: LyricCandidate,
    text: String,
    translation: String = "",
): LyricDocument? {
    if (text.isBlank()) return null
    var parsed = LrcParser.parse(text)
    if (translation.isNotBlank()) parsed = parsed.withTranslation(LrcParser.parse(translation))
    if (parsed.lines.none { it.text.isNotBlank() }) return null
    return LyricDocument(candidate, parsed)
}
