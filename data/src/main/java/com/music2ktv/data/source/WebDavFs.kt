package com.music2ktv.data.source

import com.music2ktv.data.core.HttpClients
import com.music2ktv.engine.io.RandomAccessSource
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * WebDAV 文件系统：PROPFIND（Depth: 1）逐级列目录，GET + Range 随机读。
 *
 * [config] 的 baseUrl 视为目录；传入 [controlClient]/[mediaClient] 时复用连接池，不在 [close] 中关闭它们。
 */
class WebDavFs internal constructor(
    private val config: SourceConfig.WebDav,
    controlClient: OkHttpClient?,
    mediaClient: OkHttpClient?,
    authenticator: WebDavAuthenticator?,
    private val onBytesRead: ((Int) -> Unit)?,
) : SourceFs {
    constructor(
        config: SourceConfig.WebDav,
        client: OkHttpClient? = null,
        onBytesRead: ((Int) -> Unit)? = null,
    ) : this(
        config = config,
        controlClient = client,
        mediaClient = client,
        authenticator = null,
        onBytesRead = onBytesRead,
    )

    override val isRemote: Boolean get() = config.isRemote
    override val supportsParallelRange: Boolean get() = config.supportsParallelRange
    override val needsBlockCache: Boolean get() = config.needsBlockCache

    private val baseUrl: HttpUrl = parseBaseUrl(config.baseUrl)
    private val auth: WebDavAuthenticator? =
        config.username?.takeIf { it.isNotEmpty() }?.let { user ->
            authenticator ?: WebDavAuthenticator(user, config.password.orEmpty())
        }
    private val controlClient: OkHttpClient
    private val mediaClient: OkHttpClient

    init {
        val rawControl = controlClient ?: HttpClients.shared()
        val rawMedia = mediaClient ?: rawControl
        this.controlClient = attachAuth(rawControl, auth)
        this.mediaClient = if (rawMedia === rawControl) this.controlClient else attachAuth(rawMedia, auth)
    }

    private fun attachAuth(
        base: OkHttpClient,
        auth: WebDavAuthenticator?,
    ): OkHttpClient =
        if (auth == null) {
            base
        } else {
            base
                .newBuilder()
                .authenticator(auth)
                .addInterceptor(auth)
                .build()
        }

    override fun list(path: String): List<FsEntry> {
        val dir = FsPaths.checked(path)
        val request =
            Request
                .Builder()
                .url(resolve(dir, directory = true))
                .header("Depth", "1")
                .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_TYPE))
                .build()
        return executeWebDavCall(controlClient.newCall(request), baseUrl).use { response ->
            when (response.code) {
                207 -> parseMultistatus(response.body.string(), baseUrl, dir)
                200 -> throw IOException("服务器未返回 WebDAV 目录列表（200），请检查地址是否为 WebDAV 目录")
                else -> throw webDavHttpError(response.code, dir, directory = true)
            }
        }
    }

    override fun openRandomAccess(
        path: String,
        size: Long,
    ): RandomAccessSource = openRandomAccess(path, size, SourceReadIntent.PLAYBACK, metadataMaxBytes = 0)

    override fun openRandomAccess(
        path: String,
        size: Long,
        intent: SourceReadIntent,
    ): RandomAccessSource = openRandomAccess(path, size, intent, metadataMaxBytes = 0)

    override fun openRandomAccess(
        path: String,
        size: Long,
        intent: SourceReadIntent,
        metadataMaxBytes: Int,
    ): RandomAccessSource = openSource(path, size, intent, metadataMaxBytes, size)

    override fun openPlayback(
        path: String,
        size: Long,
        requestEndExclusive: Long,
    ): RandomAccessSource = openSource(path, size, SourceReadIntent.PLAYBACK, 0, requestEndExclusive)

    private fun openSource(
        path: String,
        size: Long,
        intent: SourceReadIntent,
        metadataMaxBytes: Int,
        requestEndExclusive: Long,
    ): RandomAccessSource {
        val checked = FsPaths.checked(path)
        val httpClient = if (intent == SourceReadIntent.PLAYBACK) mediaClient else controlClient
        return WebDavRangeStream(
            httpClient = httpClient,
            url = resolve(checked, directory = false),
            path = checked,
            size = size,
            intent = intent,
            metadataMaxBytes = metadataMaxBytes,
            requestEndExclusive = requestEndExclusive,
            onBytesRead = onBytesRead,
        )
    }

    override fun close() = Unit

    private fun resolve(
        path: String,
        directory: Boolean,
    ): HttpUrl {
        val builder = baseUrl.newBuilder()
        // addPathSegment 负责逐段百分号编码（中文、空格、#、? 等）
        if (path.isNotEmpty()) path.split('/').forEach(builder::addPathSegment)
        if (directory && path.isNotEmpty()) builder.addPathSegment("")
        return builder.build()
    }

    internal companion object {
        private val XML_TYPE = "application/xml; charset=utf-8".toMediaType()
        private val PROPFIND_BODY =
            """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>
            """.trimIndent()

        internal fun parseBaseUrl(raw: String): HttpUrl {
            val trimmed = raw.trim()
            val url = (if (trimmed.endsWith("/")) trimmed else "$trimmed/").toHttpUrlOrNull()
            return url ?: throw IOException("WebDAV 地址无效：$raw")
        }
    }
}
