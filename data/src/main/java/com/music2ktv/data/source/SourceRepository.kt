package com.music2ktv.data.source

import android.content.Context
import androidx.room.withTransaction
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.SourceEntity
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.security.CredentialCipher
import com.music2ktv.engine.io.RemoteReadObserver
import com.music2ktv.engine.io.SongCacheKey
import com.music2ktv.engine.io.asRemoteReadObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 数据源列表展示信息。 */
data class SourceInfo(
    val id: Long,
    val type: SourceType,
    val name: String,
    /** 地址描述，如本地路径、WebDAV URL、`smb://host/share/path`；不含密码。 */
    val address: String,
    val songCount: Int,
    val lastScanAt: Long?,
    val lastScanError: String?,
    /** 是否已保存密码；用于编辑时提示「留空则保持原密码」，不暴露密码本身。 */
    val hasPassword: Boolean = false,
    /** 以下为编辑表单预填原始值（不含密码）。 */
    val location: String = "",
    val port: Int? = null,
    val share: String? = null,
    val subPath: String? = null,
    val username: String? = null,
    /** SMB 域；缺失时编辑会把域账号改成空域，因此必须回填。 */
    val domain: String? = null,
)

class SourceRepository(
    private val db: MusicDatabase,
    private val cipher: CredentialCipher,
    private val clock: () -> Long = System::currentTimeMillis,
    private val context: Context,
) {
    /** WebDAV 控制面与元数据共享连接池（支持 H2/H1.1，供 PROPFIND 与封面/标签短读复用）。 */
    private val webDavControlClient: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * WebDAV 播放长流共享连接池：显式使用 HTTP/1.1 使并发 Range 请求分布到多条独立 TCP 连接，
     * 突破部分反代/网盘链路单 TCP 吞吐受限（实测 H2 多路复用会全部挤在单条 TCP 上）。
     */
    private val webDavMediaClient: OkHttpClient by lazy {
        val dispatcher =
            Dispatcher().apply {
                maxRequests = 16
                maxRequestsPerHost = 6
            }
        OkHttpClient
            .Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .dispatcher(dispatcher)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private data class WebDavAuthKey(
        val origin: String,
        val username: String,
        val passwordDigest: String,
    )

    private val webDavAuthCache = ConcurrentHashMap<WebDavAuthKey, WebDavAuthenticator>()

    fun observe(): Flow<List<SourceInfo>> =
        combine(db.sourceDao().observeAll(), db.sourceDao().observeSongCounts()) { sources, counts ->
            val byId = counts.associate { it.sourceId to it.count }
            sources.map {
                SourceInfo(
                    id = it.id,
                    type = it.type,
                    name = it.name,
                    address = address(it),
                    songCount = byId[it.id] ?: 0,
                    lastScanAt = it.lastScanAt,
                    lastScanError = it.lastScanError,
                    hasPassword = it.encryptedPassword != null,
                    location = it.location,
                    port = it.port,
                    share = it.share,
                    subPath = it.subPath,
                    username = it.username,
                    domain = it.domain,
                )
            }
        }

    /** 先列根目录确认可访问，再保存；失败抛异常给调用方展示原始错误。 */
    suspend fun add(
        name: String,
        config: SourceConfig,
    ): Long {
        verify(config)
        val encryptedPassword = config.stringPassword()?.takeIf { it.isNotEmpty() }?.let(cipher::encrypt)
        return db.sourceDao().insert(entity(name, config, createdAt = clock(), encryptedPassword = encryptedPassword))
    }

    /**
     * 编辑已有数据源，保留 id 与创建时间。
     *
     * 仅名称/凭据变化时保留曲库；连接地址或共享路径变化时旧路径全部无效，清空该源歌曲并重置扫描状态，
     * 返回 true 让调用方重新扫描。调用方必须先取消旧扫描并等待结束，否则旧任务会用新配置写回数据库。
     */
    suspend fun update(
        id: Long,
        name: String,
        config: SourceConfig,
        passwordChange: PasswordChange,
    ): EditCommit {
        val existing = db.sourceDao().get(id) ?: throw IOException("数据源不存在：$id")
        val encryptedPassword =
            when (passwordChange) {
                PasswordChange.Keep -> existing.encryptedPassword
                PasswordChange.Clear -> null
                // 空值等同清除，避免存下一个「加密后的空密码」
                is PasswordChange.Set -> passwordChange.value.takeIf { it.isNotEmpty() }?.let(cipher::encrypt)
            }
        // 用真正生效的凭据验证：留空保留原密码时仍能用旧密码连上。网络验证在事务外，避免长时间占用写事务
        verify(withPassword(config, encryptedPassword?.let(cipher::decrypt)))
        // 网络验证仍可取消；进入不可逆提交边界前再做最后一次主动取消检查：
        // 取消发生在验证完成、提交尚未开始时，必须不写库。
        currentCoroutineContext().ensureActive()
        val candidate = entity(name, config, createdAt = existing.createdAt, id = id, encryptedPassword = encryptedPassword)
        val identityChanged = !sameIdentity(existing, candidate)
        // 验证（网络）在可取消区；提交是短本地事务，放在 NonCancellable：一旦进入提交就不再被表单关闭
        // 取消，且 caller 恢复不会被“提交已完成但 continuation 被取消”分割（G6）。
        return withContext(NonCancellable) {
            db.withTransaction {
                val current = db.sourceDao().get(id) ?: throw IOException("数据源已被删除")
                if (!sameRevision(current, existing)) {
                    throw IOException("数据源在验证期间已被修改，请重试")
                }
                // 旧内容快照必须在**删除之前**、事务内取得：提交后这些行已不在库里，
                // 任何"提交后再查"都会得到空 key 列表，旧缓存因此永远清不掉。
                val staleKeys = if (identityChanged) staleCacheKeysLocked(id) else emptyList()
                db.sourceDao().update(
                    if (identityChanged) {
                        candidate.copy(lastScanAt = null, lastScanError = null)
                    } else {
                        candidate.copy(lastScanAt = current.lastScanAt, lastScanError = current.lastScanError)
                    },
                )
                if (identityChanged) {
                    // 队列项与歌词缓存均对 song 设了 ON DELETE CASCADE
                    db.songDao().deleteBySource(id)
                }
                if (existing.type == SourceType.WEBDAV) invalidateWebDavAuth(existing.location)
                if (candidate.type == SourceType.WEBDAV) invalidateWebDavAuth(candidate.location)
                EditCommit(identityChanged = identityChanged, staleCacheKeys = staleKeys)
            }
        }
    }

    /** 该源当前库内歌曲对应的缓存 key（用于删除前快照；查询本身不改库）。 */
    suspend fun staleCacheKeys(id: Long): List<String> = staleCacheKeysLocked(id)

    private suspend fun staleCacheKeysLocked(id: Long): List<String> =
        db.songDao().known(id).map { SongCacheKey.keyFor(it.id, it.size, it.modifiedMs) }

    /** 名称、凭据之外的连接信息是否一致。 */
    private fun sameIdentity(
        existing: SourceEntity,
        updated: SourceEntity,
    ): Boolean =
        existing.type == updated.type &&
            existing.location == updated.location &&
            existing.port == updated.port &&
            existing.share == updated.share &&
            FsPaths.normalize(existing.subPath.orEmpty()) == FsPaths.normalize(updated.subPath.orEmpty())

    /**
     * 事务内的修订校验：验证期间若连接信息或扫描结果被改动，说明有其他写者介入，
     * 此时不能提交（否则会把旧地址的歌曲留在新配置下）。
     */
    private fun sameRevision(
        current: SourceEntity,
        before: SourceEntity,
    ): Boolean = sameIdentity(current, before) && current.lastScanAt == before.lastScanAt

    /**
     * 一次编辑提交的结果。[staleCacheKeys] 是**被替换版本**的缓存 key 快照，在事务内、删除旧行之前
     * 取得；调用方必须用它清理旧缓存，不能在提交后重新查询（那时行已删除，结果恒为空）。
     */
    data class EditCommit(
        val identityChanged: Boolean,
        val staleCacheKeys: List<String>,
    )

    /** 编辑时密码的处理方式：编辑表单留空表示保留原密码，显式勾选清除才丢弃。 */
    sealed interface PasswordChange {
        data object Keep : PasswordChange

        data object Clear : PasswordChange

        data class Set(
            val value: String,
        ) : PasswordChange
    }

    suspend fun delete(id: Long) {
        val existing = db.sourceDao().get(id)
        db.sourceDao().delete(id)
        if (existing?.type == SourceType.WEBDAV) {
            invalidateWebDavAuth(existing.location)
        }
    }

    /** 数据源是否仍存在（维护启动扫描前确认目标未在等待期间被删除）。 */
    suspend fun exists(id: Long): Boolean = db.sourceDao().get(id) != null

    private fun entity(
        name: String,
        config: SourceConfig,
        createdAt: Long,
        encryptedPassword: String?,
        id: Long = 0,
    ): SourceEntity =
        when (config) {
            is SourceConfig.Local ->
                SourceEntity(id = id, type = SourceType.LOCAL, name = name, location = config.rootPath, createdAt = createdAt)
            is SourceConfig.WebDav ->
                SourceEntity(
                    id = id,
                    type = SourceType.WEBDAV,
                    name = name,
                    location = config.baseUrl,
                    username = config.username?.ifBlank { null },
                    encryptedPassword = encryptedPassword,
                    createdAt = createdAt,
                )
            is SourceConfig.Smb ->
                SourceEntity(
                    id = id,
                    type = SourceType.SMB,
                    name = name,
                    location = config.host,
                    port = config.port,
                    share = config.share,
                    subPath = FsPaths.normalize(config.path),
                    username = config.username?.ifBlank { null },
                    encryptedPassword = encryptedPassword,
                    domain = config.domain?.ifBlank { null },
                    createdAt = createdAt,
                )
        }

    /** 列根目录确认可访问；失败抛原始 [IOException]，便于表单直接展示真实原因。 */
    private suspend fun verify(config: SourceConfig) {
        withContext(Dispatchers.IO) { openFs(config).use { it.list("") } }
    }

    private fun SourceConfig.stringPassword(): String? =
        when (this) {
            is SourceConfig.Local -> null
            is SourceConfig.WebDav -> password
            is SourceConfig.Smb -> password
        }

    private fun withPassword(
        config: SourceConfig,
        password: String?,
    ): SourceConfig =
        when (config) {
            is SourceConfig.Local -> config
            is SourceConfig.WebDav -> config.copy(password = password)
            is SourceConfig.Smb -> config.copy(password = password)
        }

    suspend fun config(id: Long): SourceConfig {
        val e = requireNotNull(db.sourceDao().get(id)) { "数据源不存在：$id" }
        val password = e.encryptedPassword?.let(cipher::decrypt)
        return when (e.type) {
            SourceType.LOCAL -> SourceConfig.Local(e.location)
            SourceType.WEBDAV -> SourceConfig.WebDav(e.location, e.username, password)
            SourceType.SMB ->
                SourceConfig.Smb(
                    e.location,
                    e.port ?: 445,
                    e.share.orEmpty(),
                    e.subPath.orEmpty(),
                    e.username,
                    password,
                    e.domain,
                )
        }
    }

    suspend fun recordScan(
        id: Long,
        error: String?,
    ) = db.sourceDao().updateScanResult(id, clock(), error)

    private fun address(e: SourceEntity): String =
        when (e.type) {
            SourceType.LOCAL, SourceType.WEBDAV -> e.location
            SourceType.SMB ->
                buildString {
                    append("smb://").append(e.location)
                    if (e.port != null && e.port != 445) append(':').append(e.port)
                    append('/').append(e.share.orEmpty())
                    if (!e.subPath.isNullOrEmpty()) append('/').append(e.subPath)
                }
        }

    /** 按配置创建文件系统；调用方负责 close。仅实际播放链路传入 [onRemoteBytesRead] 统计远程读取速率。 */
    fun openFs(
        config: SourceConfig,
        onRemoteBytesRead: ((Int) -> Unit)? = null,
    ): SourceFs = openFs(config, readObserver = onRemoteBytesRead?.asRemoteReadObserver())

    internal fun openFs(
        config: SourceConfig,
        readObserver: RemoteReadObserver?,
        clockNs: () -> Long = System::nanoTime,
    ): SourceFs =
        when (config) {
            is SourceConfig.Local -> {
                if (!StorageVolumes.hasAccess(context)) throw IOException("缺少存储权限，请在「添加数据源 → U 盘 / 本地」中重新授权")
                LocalFs(java.io.File(config.rootPath))
            }
            is SourceConfig.WebDav ->
                WebDavFs(
                    config = config,
                    controlClient = webDavControlClient,
                    mediaClient = webDavMediaClient,
                    authenticator = cachedWebDavAuth(config),
                    onBytesRead = readObserver?.let { obs -> obs::onBytesRead },
                )
            is SourceConfig.Smb -> SmbFs(config, readObserver = readObserver, clockNs = clockNs)
        }

    private fun cachedWebDavAuth(config: SourceConfig.WebDav): WebDavAuthenticator? {
        val username = config.username?.takeIf { it.isNotEmpty() } ?: return null
        val origin = normalizedOrigin(config.baseUrl) ?: return null
        val key = WebDavAuthKey(origin, username, sha256Hex(config.password.orEmpty()))
        return webDavAuthCache.computeIfAbsent(key) { WebDavAuthenticator(username, config.password.orEmpty()) }
    }

    private fun invalidateWebDavAuth(baseUrl: String) {
        val origin = normalizedOrigin(baseUrl) ?: return
        webDavAuthCache.keys.removeIf { it.origin == origin }
    }

    private fun normalizedOrigin(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val url = (if (trimmed.endsWith("/")) trimmed else "$trimmed/").toHttpUrlOrNull() ?: return null
        return "${url.scheme.lowercase()}://${url.host.lowercase()}:${url.port}"
    }

    private fun sha256Hex(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
