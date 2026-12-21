package com.music2ktv.data.source

import com.music2ktv.engine.io.PlaybackControlDefaults
import com.music2ktv.engine.io.RandomAccessSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/**
 * 目录项；[path] 为源内相对路径。
 *
 * [accessible] 为 false 表示服务器列出了该项但拒绝访问（如 WebDAV 207 中的 403），
 * 其类型与属性不可信，调用方不得把它当作普通文件或空目录。
 */
data class FsEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedMs: Long,
    val accessible: Boolean = true,
)

interface SourceCapabilities {
    val isRemote: Boolean
    val supportsParallelRange: Boolean
    val needsBlockCache: Boolean
}

class SourceHttpException(
    val statusCode: Int,
    message: String,
) : IOException(message)

internal interface RangeSupportAware {
    val supportsRange: Boolean?
}

/**
 * 数据源文件系统（本地/U 盘、WebDAV、SMB 统一抽象）。
 *
 * 路径约定：源内相对路径，`/` 分隔，无前导与结尾斜杠，根目录为 `""`。
 * 所有方法为阻塞调用，须在 IO 线程执行；实现须线程安全（扫描与播放可能并发访问）。
 */
interface SourceFs :
    Closeable,
    SourceCapabilities {
    /**
     * 列出目录的直接子项（不含自身、`.`、`..`）；失败抛 [IOException]，消息可直接展示给用户。
     * 被拒绝访问的子项必须以 [FsEntry.accessible] = false 返回，不得静默丢弃（扫描器据此保留其下已有歌曲）。
     */
    @Throws(IOException::class)
    fun list(path: String): List<FsEntry>

    /** 打开文件随机读，供标签解析；[size] 为列目录时得到的文件大小。读取失败抛 [IOException]。 */
    fun openRandomAccess(
        path: String,
        size: Long,
    ): RandomAccessSource

    /**
     * 带显式用途的随机读：播放需要复用长响应直到 seek，元数据短读（标签/封面/歌词）必须限定请求上界，
     * 不能把整曲拉到 EOF。默认实现忽略用途、退回两参版本，便于既有来源与测试保持兼容。
     */
    fun openRandomAccess(
        path: String,
        size: Long,
        intent: SourceReadIntent,
    ): RandomAccessSource = openRandomAccess(path, size)

    /** 播放请求只向支持 Range 的服务器索取到 [requestEndExclusive]（不含），文件总长仍为 [size]。 */
    fun openPlayback(
        path: String,
        size: Long,
        requestEndExclusive: Long,
    ): RandomAccessSource = openRandomAccess(path, size, SourceReadIntent.PLAYBACK)

    /**
     * 带精确元数据字节预算的随机读：例如读取已知长度的内嵌封面时传入 [metadataMaxBytes]，
     * 远程 WebDAV 单次 Range 即可拉完，避免被默认 64KiB 拆成多次串行请求。
     */
    fun openRandomAccess(
        path: String,
        size: Long,
        intent: SourceReadIntent,
        metadataMaxBytes: Int,
    ): RandomAccessSource = openRandomAccess(path, size, intent)
}

/** 数据源连接参数。密码只在内存中以明文存在，落库前经 [com.music2ktv.data.security.CredentialCipher] 加密。 */
sealed interface SourceConfig : SourceCapabilities {
    /** 本地存储或 U 盘；[rootPath] 为卷内要扫描的绝对路径。 */
    data class Local(
        val rootPath: String,
    ) : SourceConfig {
        override val isRemote: Boolean get() = false
        override val supportsParallelRange: Boolean get() = false
        override val needsBlockCache: Boolean get() = false
    }

    /** [baseUrl] 指向要扫描的目录，如 `https://dav.jianguoyun.com/dav/音乐/`。 */
    data class WebDav(
        val baseUrl: String,
        val username: String?,
        val password: String?,
    ) : SourceConfig {
        override val isRemote: Boolean get() = true
        override val supportsParallelRange: Boolean get() = true
        override val needsBlockCache: Boolean get() = false
    }

    /** [path] 为共享内的起始目录（相对路径，可为空）。 */
    data class Smb(
        val host: String,
        val port: Int = PlaybackControlDefaults.SMB_DEFAULT_PORT,
        val share: String,
        val path: String = "",
        val username: String?,
        val password: String?,
        val domain: String?,
    ) : SourceConfig {
        override val isRemote: Boolean get() = true
        override val supportsParallelRange: Boolean get() = false
        override val needsBlockCache: Boolean get() = true
    }
}

/** 随机读的用途，供远程源决定单次请求的范围预算。 */
enum class SourceReadIntent {
    /** 播放：顺序读，复用同一响应直到 seek。 */
    PLAYBACK,

    /** 标签/封面/歌词：只需少量字节，Range 请求必须限定上界。 */
    METADATA,
}

object FsPaths {
    fun checkRead(
        position: Long,
        bufferSize: Int,
        offset: Int,
        length: Int,
    ) {
        require(position >= 0 && length >= 0 && offset >= 0 && offset <= bufferSize - length) { "非法读取范围" }
    }

    fun child(
        parent: String,
        name: String,
    ): String = if (parent.isEmpty()) name else "$parent/$name"

    fun name(path: String): String = path.substringAfterLast('/')

    /** 规范化：统一分隔符、去掉首尾斜杠与空段。 */
    fun normalize(path: String): String =
        path
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")

    fun checked(path: String): String {
        val normalized = normalize(path)
        require(normalized.split('/').none { it == ".." }) { "非法路径：$path" }
        return normalized
    }
}

object SourceConfigValidator {
    fun name(
        name: String,
        config: SourceConfig,
    ): String {
        val normalized =
            name.trim().ifBlank {
                when (config) {
                    is SourceConfig.Local -> "本地音乐"
                    is SourceConfig.WebDav -> "WebDAV"
                    is SourceConfig.Smb -> "SMB"
                }
            }
        require(normalized.length <= PlaybackControlDefaults.MAX_SOURCE_NAME_LENGTH) {
            "数据源名称不能超过 ${PlaybackControlDefaults.MAX_SOURCE_NAME_LENGTH} 字"
        }
        return normalized
    }

    fun validate(config: SourceConfig) {
        when (config) {
            is SourceConfig.Local -> require(config.rootPath.isNotBlank()) { "本地路径不能为空" }
            is SourceConfig.WebDav -> {
                val uri =
                    try {
                        URI(config.baseUrl.trim())
                    } catch (error: URISyntaxException) {
                        throw IllegalArgumentException("WebDAV 地址无效", error)
                    }
                require(uri.rawUserInfo == null) { "WebDAV 地址不得包含凭据" }
                val url = config.baseUrl.trim().toHttpUrlOrNull()
                require(
                    url != null &&
                        url.scheme in setOf("http", "https") &&
                        url.host.isNotBlank() &&
                        url.username.isEmpty() &&
                        url.password.isEmpty() &&
                        url.fragment == null,
                ) { "WebDAV 地址无效" }
            }
            is SourceConfig.Smb -> {
                require(
                    config.host.isNotBlank() && config.host.none { it == '/' || it == '\\' || it.isWhitespace() || it == '@' },
                ) { "SMB 主机无效" }
                require(
                    config.share.isNotBlank() && config.share !in setOf(".", "..") && config.share.none { it == '/' || it == '\\' },
                ) { "SMB 共享名无效" }
                require(config.port in 1..65535) { "SMB 端口无效" }
                FsPaths.checked(config.path)
            }
        }
    }
}
