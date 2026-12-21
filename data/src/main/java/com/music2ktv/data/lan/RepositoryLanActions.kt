package com.music2ktv.data.lan

import com.music2ktv.data.library.Library
import com.music2ktv.data.library.ScanManager
import com.music2ktv.data.lyrics.LyricsRepository
import com.music2ktv.data.playback.PlaybackEngine
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceConfigValidator
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.engine.io.ByteFormat
import com.music2ktv.engine.io.DownloadProgress
import com.music2ktv.engine.io.PlaybackControlDefaults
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
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import com.music2ktv.data.lan.LanHttpStatus as Status

private val lanJson = Json { encodeDefaults = true }

class RepositoryLanActions(
    private val library: Library,
    private val sources: SourceRepository,
    private val scans: ScanManager,
    private val playback: PlaybackEngine,
    private val lyrics: LyricsRepository,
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
                val singer =
                    body
                        .text("singer")
                        .trim()
                        .take(PlaybackControlDefaults.MAX_NICKNAME_LENGTH)
                        .ifBlank { null }
                val position =
                    if (body.boolean("allowDuplicate") == true) {
                        library.enqueue(id, singer)
                    } else {
                        library.enqueueIfAbsent(id, singer)
                            ?: throw LanApiException(Status.CONFLICT, "歌曲已在队列中", "duplicate_queue")
                    }
                return buildJsonObject { put("position", position) }
            }
            method == "GET" && path == "/api/state" -> return withContext(Dispatchers.Main.immediate) {
                val state = playback.state.value
                val download = DownloadProgress.describe(state.downloadBytesPerSec, state.cachedBytes, state.song?.size ?: 0L)
                lanJson.encodeToJsonElement(
                    LanStateDto(
                        queueId = state.queueId,
                        title = state.song?.title,
                        artist = state.song?.artist,
                        playing = state.playing,
                        buffering = state.buffering,
                        downloadBytesPerSec = state.downloadBytesPerSec,
                        downloadError = state.downloadError,
                        songBytes = state.song?.size ?: 0L,
                        cachedBytes = state.cachedBytes,
                        positionMs = state.positionMs,
                        durationMs = state.durationMs,
                        vocalCut = state.vocalCut,
                        vocalStatus = state.vocalStatus,
                        vocalStrength = state.vocalStrength,
                        error = state.error,
                        lyricOffsetMs = lyrics.state.value.offsetMs,
                        downloadState = downloadState(download),
                        downloadText = downloadText(download, state.downloadError),
                        controls = LanControlsDto(),
                    ),
                )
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
                        "pause" -> body.applyPause(playback::stop, playback::togglePause)
                        "next" -> {
                            if ("queueId" in body && body.long("queueId") != playback.state.value.queueId) {
                                throw LanApiException(Status.CONFLICT, "演唱曲目已变化，请重新确认。")
                            }
                            playback.next()
                        }
                        "restart" -> playback.restart()
                        "seek" -> playback.seekBy(body.long("deltaMs").coerceIn(-30_000, 30_000))
                        "vocal" -> playback.setVocalCut(body.boolean("enabled") ?: !playback.state.value.vocalCut)
                        "vocal_strength" -> {
                            val strength =
                                body.primitive("strength")?.floatOrNull
                                    ?: throw IllegalArgumentException("缺少消人声强度")
                            require(strength in LanControlsDto().vocalStrengths) { "消人声强度无效" }
                            playback.setVocalCutStrength(strength)
                        }
                        "lyrics-next" -> lyrics.nextCandidate()
                        "lyrics-refresh" -> lyrics.refresh()
                        "offset" -> lyrics.offsetBy(body.long("deltaMs").coerceIn(-1_000, 1_000))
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
                val name = body.text("name")
                val user = body.text("username").ifBlank { null }
                val password = body.text("password").ifEmpty { null }
                val config =
                    when (body.text("type")) {
                        "webdav" -> {
                            val url = body.text("url").trim()
                            SourceConfig.WebDav(url, user, password)
                        }
                        "smb" -> {
                            val host = body.text("host").trim()
                            val share = body.text("share").trim()
                            val port = if ("port" in body) body.long("port") else PlaybackControlDefaults.SMB_DEFAULT_PORT.toLong()
                            require(port in 1L..65535L) { "SMB 端口无效" }
                            SourceConfig.Smb(
                                host,
                                port.toInt(),
                                share,
                                body.text("path"),
                                user,
                                password,
                                body.text("domain").ifBlank { null },
                            )
                        }
                        "local" -> {
                            val root = File(body.text("path")).canonicalPath
                            require(volumes().any { root == it.path || root.startsWith(it.path.trimEnd('/') + "/") })
                            SourceConfig.Local(root)
                        }
                        else -> throw IllegalArgumentException("数据源类型无效")
                    }
                SourceConfigValidator.validate(config)
                val id = sources.add(name, config)
                withContext(Dispatchers.Main.immediate) { scans.scan(id) }
                return buildJsonObject { put("id", id) }
            }
            method == "POST" && path.matches(Regex("/api/sources/\\d+/scan")) -> {
                // 编辑/扫描中的源拒绝重扫，避免 LAN 入口在编辑期间重新启动旧配置任务
                val started = withContext(Dispatchers.Main.immediate) { scans.scan(path.split('/')[3].toLong()) }
                if (!started) throw LanApiException(Status.CONFLICT, "数据源正在编辑或扫描中")
            }
            else -> throw LanApiException(Status.NOT_FOUND, "接口不存在")
        }
        return buildJsonObject { put("ok", true) }
    }
}

internal fun JsonObject.applyPause(
    pause: () -> Unit,
    toggle: () -> Unit,
) {
    when (this["paused"]) {
        null -> toggle()
        JsonPrimitive(true) -> pause()
        else -> throw IllegalArgumentException("暂停参数无效")
    }
}

private fun JsonObject.text(key: String): String =
    primitive(key)
        ?.let {
            require(it.isString) { "文本参数无效：$key" }
            it.content
        }.orEmpty()

private fun JsonObject.long(key: String): Long = primitive(key)?.longOrNull ?: throw IllegalArgumentException("缺少数值参数：$key")

private fun JsonObject.boolean(key: String): Boolean? = primitive(key)?.let { requireNotNull(it.booleanOrNull) { "布尔参数无效：$key" } }

private fun JsonObject.primitive(key: String): JsonPrimitive? =
    this[key]?.let {
        it as? JsonPrimitive
            ?: throw IllegalArgumentException("参数类型无效：$key")
    }

private fun downloadState(progress: DownloadProgress): String =
    when (progress) {
        DownloadProgress.Idle -> "idle"
        DownloadProgress.Cached -> "cached"
        is DownloadProgress.Transferring -> "transferring"
    }

private fun downloadText(
    progress: DownloadProgress,
    error: String?,
): String =
    when {
        error != null -> "缓存未完成：$error"
        progress == DownloadProgress.Cached -> "已缓存"
        progress is DownloadProgress.Transferring -> "下载 ${ByteFormat.formatSpeedOrIdle(progress.bytesPerSec)}"
        else -> ""
    }
