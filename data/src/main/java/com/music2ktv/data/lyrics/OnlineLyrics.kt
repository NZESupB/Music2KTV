package com.music2ktv.data.lyrics

import com.music2ktv.engine.lyrics.LrcParser
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.SongQuery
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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 三家接口彼此隔离，公开接口无需帐号；任何一家的协议变化不影响其余来源。 */
class OnlineLyrics(
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build(),
    private val netease: String = "https://music.163.com/",
    private val qq: String = "https://c.y.qq.com/",
    private val lrclib: String = "https://lrclib.net/",
) {
    fun search(
        provider: String,
        query: SongQuery,
    ): List<LyricCandidate> =
        when (provider) {
            "netease" -> {
                val result =
                    request(
                        netease,
                        "api/search/get",
                        mapOf(
                            "s" to "${query.title} ${query.artist.orEmpty()}",
                            "type" to "1",
                            "limit" to "8",
                        ),
                    )
                result.obj("result").array("songs").map { node ->
                    val row = node.requireObj("netease.songs[]")
                    LyricCandidate(
                        provider,
                        row.text("id"),
                        row.text("name"),
                        row.array("artists").joinToString("/") {
                            it.requireObj("netease.artists[]").text("name")
                        },
                        row.text("duration").toLongOrNull(),
                    )
                }
            }
            "qq" -> {
                val result =
                    request(
                        qq,
                        "soso/fcgi-bin/client_search_cp",
                        mapOf(
                            "w" to "${query.title} ${query.artist.orEmpty()}",
                            "format" to "json",
                            "p" to "1",
                            "n" to "8",
                        ),
                    )
                result.obj("data").obj("song").array("list").map { node ->
                    val row = node.requireObj("qq.list[]")
                    LyricCandidate(
                        provider,
                        row.text("songmid"),
                        row.text("songname"),
                        row.array("singer").joinToString("/") {
                            it.requireObj("qq.singer[]").text("name")
                        },
                        row.text("interval").toLongOrNull()?.times(1000),
                    )
                }
            }
            "lrclib" -> {
                val duration = query.durationMs
                val artist = query.artist
                val exact =
                    if (duration != null && !artist.isNullOrBlank()) {
                        try {
                            request(
                                lrclib,
                                "api/get",
                                mapOf(
                                    "track_name" to query.title,
                                    "artist_name" to artist,
                                    "duration" to (duration / 1000).toString(),
                                ),
                            )
                        } catch (e: HttpFailure) {
                            if (e.status != 404) throw e
                            null
                        }
                    } else {
                        null
                    }
                val rows =
                    exact?.let { listOf(it) }
                        ?: run {
                            val elem =
                                requestElement(
                                    lrclib,
                                    "api/search",
                                    mapOf("track_name" to query.title, "artist_name" to query.artist.orEmpty()),
                                )
                            elem as? JsonArray ?: throw IllegalArgumentException("歌词响应结构异常：lrclib.search")
                        }
                rows.map { node ->
                    val row = node.requireObj("lrclib.search[]")
                    LyricCandidate(
                        provider,
                        row.text("id"),
                        row.text("trackName"),
                        row.text("artistName"),
                        row
                            .text("duration")
                            .toDoubleOrNull()
                            ?.times(1000)
                            ?.toLong(),
                    )
                }
            }
            else -> throw IllegalArgumentException("未知歌词来源：$provider")
        }

    fun fetch(candidate: LyricCandidate): LyricDocument? {
        val (text, translation) =
            when (candidate.provider) {
                "netease" -> {
                    val row =
                        request(
                            netease,
                            "api/song/lyric/v1",
                            mapOf(
                                "id" to candidate.id,
                                "os" to "pc",
                                "lv" to "-1",
                                "kv" to "-1",
                                "tv" to "-1",
                                "rv" to "-1",
                                "yv" to "-1",
                            ),
                        )
                    row.obj("yrc").text("lyric").ifBlank { row.obj("lrc").text("lyric") } to row.obj("tlyric").text("lyric")
                }
                "qq" -> {
                    val row =
                        request(
                            qq,
                            "lyric/fcgi-bin/fcg_query_lyric_new.fcg",
                            mapOf(
                                "songmid" to candidate.id,
                                "format" to "json",
                                "nobase64" to "1",
                            ),
                        )
                    unescape(row.text("lyric")) to unescape(row.text("trans"))
                }
                "lrclib" -> {
                    val row = request(lrclib, "api/get/${candidate.id}", emptyMap())
                    row.text("syncedLyrics").ifBlank { row.text("plainLyrics") } to ""
                }
                else -> return null
            }
        if (text.isBlank()) return null
        var parsed = LrcParser.parse(text)
        if (translation.isNotBlank()) parsed = parsed.withTranslation(LrcParser.parse(translation))
        if (parsed.lines.none { it.text.isNotBlank() }) return null
        return LyricDocument(candidate, parsed)
    }

    private fun request(
        base: String,
        path: String,
        params: Map<String, String>,
    ): JsonObject = requestElement(base, path, params) as? JsonObject ?: throw IOException("歌词接口未返回对象")

    private fun requestElement(
        base: String,
        path: String,
        params: Map<String, String>,
    ): JsonElement {
        val url =
            base
                .toHttpUrl()
                .newBuilder()
                .addPathSegments(path)
                .apply {
                    params.forEach { (key, value) ->
                        addQueryParameter(key, value)
                    }
                }.build()
        val req =
            Request
                .Builder()
                .url(url)
                .header("User-Agent", "Music2KTV/0.1.0")
                .header(
                    "Referer",
                    if (base ==
                        qq
                    ) {
                        "https://y.qq.com/"
                    } else {
                        "https://music.163.com/"
                    },
                ).build()
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
            val out = ByteArrayOutputStream()
            response.body.byteStream().use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > 2 * 1024 * 1024) throw IOException("歌词响应超过大小限制")
                    out.write(buffer, 0, n)
                }
            }
            return Json.parseToJsonElement(out.toString(Charsets.UTF_8.name()))
        }
    }

    private fun JsonElement.requireObj(field: String): JsonObject = this as? JsonObject ?: throw IllegalArgumentException("歌词响应结构异常：$field")

    private fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: JsonObject(emptyMap())

    private fun JsonObject.array(key: String): List<JsonElement> {
        val value = this[key] ?: return emptyList()
        if (value is JsonNull) return emptyList()
        return value as? JsonArray ?: throw IllegalArgumentException("歌词响应结构异常：$key")
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun unescape(text: String): String =
        text
            .replace("&#(x[0-9a-fA-F]+|[0-9]+);".toRegex()) {
                val code = it.groupValues[1]
                val number = if (code.startsWith('x')) code.drop(1).toIntOrNull(16) else code.toIntOrNull()
                if (number != null && Character.isValidCodePoint(number)) String(Character.toChars(number)) else it.value
            }.replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")

    private class HttpFailure(
        val status: Int,
    ) : IOException("歌词服务 HTTP $status")
}
