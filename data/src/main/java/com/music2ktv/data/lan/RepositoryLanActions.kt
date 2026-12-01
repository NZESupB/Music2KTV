package com.music2ktv.data.lan

import com.music2ktv.data.library.Library
import com.music2ktv.data.library.ScanManager
import com.music2ktv.data.lyrics.LyricsRepository
import com.music2ktv.data.playback.PlaybackEngine
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.data.template.TemplateRepository
import com.music2ktv.engine.template.TemplateCodec
import fi.iki.elonen.NanoHTTPD.Response.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.URI

class RepositoryLanActions(
    private val library: Library,
    private val sources: SourceRepository,
    private val scans: ScanManager,
    private val playback: PlaybackEngine,
    private val lyrics: LyricsRepository,
    private val templates: TemplateRepository,
    private val preferences: Preferences,
    private val volumes: () -> List<StorageVolumeInfo>,
) : LanActions {
    override suspend fun execute(
        method: String,
        path: String,
        query: Map<String, String>,
        body: JsonObject,
    ): JsonElement {
        when {
            method == "GET" && path == "/api/songs" -> {
                val rows =
                    library
                        .search(
                            query["q"].orEmpty(),
                            query["limit"]?.toIntOrNull() ?: 100,
                            query["offset"]?.toIntOrNull() ?: 0,
                        ).first()
                return JsonArray(
                    rows.map { row ->
                        buildJsonObject {
                            put("id", row.id)
                            put("title", row.title)
                            put("artist", row.artist)
                            put("durationMs", row.durationMs)
                            put("format", row.format)
                            put("hasLyrics", row.hasLyrics)
                            put("source", row.sourceName)
                        }
                    },
                )
            }
            method == "GET" && path == "/api/queue" -> return JsonArray(
                library.queue().first().map { row ->
                    buildJsonObject {
                        put("id", row.queueId)
                        put("songId", row.songId)
                        put("title", row.title)
                        put("artist", row.artist)
                        put("singer", row.singer)
                    }
                },
            )
            method == "POST" && path == "/api/queue" -> {
                val id = body.long("songId")
                if (library.song(id) == null) throw LanApiException(Status.NOT_FOUND, "歌曲已不存在")
                return buildJsonObject {
                    put(
                        "position",
                        library.enqueue(
                            id,
                            body
                                .text("singer")
                                .trim()
                                .take(24)
                                .ifBlank { null },
                        ),
                    )
                }
            }
            method == "GET" && path == "/api/state" -> return withContext(Dispatchers.Main.immediate) {
                val state = playback.state.value
                buildJsonObject {
                    put("queueId", state.queueId)
                    put("title", state.song?.title)
                    put("artist", state.song?.artist)
                    put("playing", state.playing)
                    put("buffering", state.buffering)
                    put("positionMs", state.positionMs)
                    put("durationMs", state.durationMs)
                    put("vocalCut", state.vocalCut)
                    put("error", state.error)
                    put("templateId", preferences.state.value.templateId)
                    put("lyricOffsetMs", lyrics.state.value.offsetMs)
                }
            }
            path.startsWith("/api/queue/") -> {
                val parts = path.removePrefix("/api/queue/").split('/')
                val id = parts.first().toLongOrNull() ?: throw IllegalArgumentException("队列 id 无效")
                when {
                    method == "POST" && parts.size == 2 && parts[1] == "top" -> library.moveToTop(id)
                    method == "DELETE" && parts.size == 1 -> library.removeFromQueue(id)
                    else -> throw LanApiException(Status.NOT_FOUND, "接口不存在")
                }
            }
            method == "POST" && path.startsWith("/api/control/") ->
                withContext(Dispatchers.Main.immediate) {
                    when (path.substringAfterLast('/')) {
                        "play" -> playback.start()
                        "pause" -> playback.togglePause()
                        "next" -> playback.next()
                        "restart" -> playback.restart()
                        "seek" -> playback.seekBy(body.long("deltaMs").coerceIn(-30_000, 30_000))
                        "vocal" -> playback.setVocalCut(body["enabled"]?.jsonPrimitive?.booleanOrNull ?: !playback.state.value.vocalCut)
                        "lyrics-next" -> lyrics.nextCandidate()
                        "lyrics-refresh" -> lyrics.refresh()
                        "offset" -> lyrics.offsetBy(body.long("deltaMs").coerceIn(-1_000, 1_000))
                        "template" -> {
                            val id = body.text("id")
                            require(templates.all.value.any { it.id == id })
                            preferences.selectTemplate(id)
                        }
                        else -> throw LanApiException(Status.NOT_FOUND, "控制指令不存在")
                    }
                }
            method == "GET" && path == "/api/sources" -> return buildJsonObject {
                put(
                    "sources",
                    JsonArray(
                        sources.observe().first().map {
                            buildJsonObject {
                                put("id", it.id)
                                put("name", it.name)
                                put("type", it.type.name)
                                put("songCount", it.songCount)
                                put("error", it.lastScanError)
                            }
                        },
                    ),
                )
                put(
                    "volumes",
                    JsonArray(
                        volumes().map {
                            buildJsonObject {
                                put("name", it.label)
                                put("path", it.path)
                            }
                        },
                    ),
                )
            }
            method == "POST" && path == "/api/sources" -> {
                val name = body.text("name").trim().take(80)
                require(name.isNotEmpty())
                val user = body.text("username").ifBlank { null }
                val password = body.text("password").ifEmpty { null }
                val config =
                    when (body.text("type")) {
                        "webdav" -> {
                            val url = body.text("url").trim()
                            val uri = URI(url)
                            require(
                                uri.scheme in listOf("http", "https") &&
                                    !uri.host.isNullOrBlank() &&
                                    uri.userInfo == null &&
                                    uri.fragment == null,
                            )
                            SourceConfig.WebDav(url, user, password)
                        }
                        "smb" -> {
                            val host = body.text("host").trim()
                            val share = body.text("share").trim()
                            val port = body["port"]?.jsonPrimitive?.longOrNull?.toInt() ?: 445
                            require(
                                host.isNotBlank() && !host.contains('/') && share.isNotBlank() && !share.contains('/') && port in 1..65535,
                            )
                            SourceConfig.Smb(host, port, share, body.text("path"), user, password, body.text("domain").ifBlank { null })
                        }
                        "local" -> {
                            val root = File(body.text("path")).canonicalPath
                            require(volumes().any { root == it.path || root.startsWith(it.path.trimEnd('/') + "/") })
                            SourceConfig.Local(root)
                        }
                        else -> throw IllegalArgumentException("数据源类型无效")
                    }
                withContext(Dispatchers.IO) { sources.openFs(config).use { it.list("") } }
                val id = sources.add(name, config)
                withContext(Dispatchers.Main.immediate) { scans.scan(id) }
                return buildJsonObject { put("id", id) }
            }
            method == "POST" && path.matches(Regex("/api/sources/\\d+/scan")) ->
                withContext(Dispatchers.Main.immediate) {
                    scans.scan(path.split('/')[3].toLong())
                }
            method == "GET" && path == "/api/templates" -> return JsonArray(
                templates.all.value.map {
                    Json.parseToJsonElement(TemplateCodec.encode(it))
                },
            )
            method == "PUT" && path == "/api/templates" -> {
                val result = templates.import(body.toString())
                return buildJsonObject {
                    put("id", result.id)
                    put("name", result.name)
                }
            }
            else -> throw LanApiException(Status.NOT_FOUND, "接口不存在")
        }
        return buildJsonObject { put("ok", true) }
    }
}

private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: throw IllegalArgumentException("缺少数值参数")
