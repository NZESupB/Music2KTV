package com.music2ktv.data.lyrics

import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.SongQuery
import kotlinx.serialization.json.JsonArray

internal class NeteaseLyricProvider(
    private val http: LyricHttpTransport,
) : LyricProvider {
    override val id = "netease"

    override fun search(query: SongQuery): List<LyricCandidate> {
        val result =
            http.request(
                "api/search/get",
                mapOf("s" to "${query.title} ${query.artist.orEmpty()}", "type" to "1", "limit" to "8"),
            )
        return result.obj("result").array("songs").map { node ->
            val row = node.requireObj("netease.songs[]")
            LyricCandidate(
                id,
                row.text("id"),
                row.text("name"),
                row.array("artists").joinToString("/") { it.requireObj("netease.artists[]").text("name") },
                row.text("duration").toLongOrNull(),
            )
        }
    }

    override fun fetch(candidate: LyricCandidate): LyricDocument? {
        val row =
            http.request(
                "api/song/lyric/v1",
                mapOf("id" to candidate.id, "os" to "pc", "lv" to "-1", "kv" to "-1", "tv" to "-1", "rv" to "-1", "yv" to "-1"),
            )
        return lyricDocument(
            candidate,
            row.obj("yrc").text("lyric").ifBlank { row.obj("lrc").text("lyric") },
            row.obj("tlyric").text("lyric"),
        )
    }
}

internal class QqLyricProvider(
    private val http: LyricHttpTransport,
) : LyricProvider {
    override val id = "qq"

    override fun search(query: SongQuery): List<LyricCandidate> {
        val result =
            http.request(
                "soso/fcgi-bin/client_search_cp",
                mapOf("w" to "${query.title} ${query.artist.orEmpty()}", "format" to "json", "p" to "1", "n" to "8"),
            )
        return result.obj("data").obj("song").array("list").map { node ->
            val row = node.requireObj("qq.list[]")
            LyricCandidate(
                id,
                row.text("songmid"),
                row.text("songname"),
                row.array("singer").joinToString("/") { it.requireObj("qq.singer[]").text("name") },
                row.text("interval").toLongOrNull()?.times(1000),
            )
        }
    }

    override fun fetch(candidate: LyricCandidate): LyricDocument? {
        val row =
            http.request(
                "lyric/fcgi-bin/fcg_query_lyric_new.fcg",
                mapOf("songmid" to candidate.id, "format" to "json", "nobase64" to "1"),
            )
        return lyricDocument(candidate, unescape(row.text("lyric")), unescape(row.text("trans")))
    }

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
}

internal class LrclibLyricProvider(
    private val http: LyricHttpTransport,
) : LyricProvider {
    override val id = "lrclib"

    override fun search(query: SongQuery): List<LyricCandidate> {
        val duration = query.durationMs
        val artist = query.artist
        val exact =
            if (duration != null && !artist.isNullOrBlank()) {
                try {
                    http.request(
                        "api/get",
                        mapOf("track_name" to query.title, "artist_name" to artist, "duration" to (duration / 1000).toString()),
                    )
                } catch (exception: LyricHttpFailure) {
                    if (exception.status != 404) throw exception
                    null
                }
            } else {
                null
            }
        val rows =
            exact?.let { listOf(it) }
                ?: run {
                    val element =
                        http.requestElement(
                            "api/search",
                            mapOf(
                                "track_name" to query.title,
                                "artist_name" to query.artist.orEmpty(),
                            ),
                        )
                    element as? JsonArray ?: throw IllegalArgumentException("歌词响应结构异常：lrclib.search")
                }
        return rows.map { node ->
            val row = node.requireObj("lrclib.search[]")
            LyricCandidate(
                id,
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

    override fun fetch(candidate: LyricCandidate): LyricDocument? {
        val row = http.request("api/get/${candidate.id}", emptyMap())
        return lyricDocument(candidate, row.text("syncedLyrics").ifBlank { row.text("plainLyrics") })
    }
}
