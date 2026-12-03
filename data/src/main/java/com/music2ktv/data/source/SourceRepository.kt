package com.music2ktv.data.source

import android.content.Context
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.SourceEntity
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.security.CredentialCipher
import com.music2ktv.engine.io.RemoteReadObserver
import com.music2ktv.engine.io.asRemoteReadObserver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.io.IOException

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
)

class SourceRepository(
    private val db: MusicDatabase,
    private val cipher: CredentialCipher,
    private val clock: () -> Long = System::currentTimeMillis,
    private val context: Context,
) {
    fun observe(): Flow<List<SourceInfo>> =
        combine(db.sourceDao().observeAll(), db.sourceDao().observeSongCounts()) { sources, counts ->
            val byId = counts.associate { it.sourceId to it.count }
            sources.map { SourceInfo(it.id, it.type, it.name, address(it), byId[it.id] ?: 0, it.lastScanAt, it.lastScanError) }
        }

    suspend fun add(
        name: String,
        config: SourceConfig,
    ): Long {
        val now = clock()
        val entity =
            when (config) {
                is SourceConfig.Local -> SourceEntity(type = SourceType.LOCAL, name = name, location = config.rootPath, createdAt = now)
                is SourceConfig.WebDav ->
                    SourceEntity(
                        type = SourceType.WEBDAV,
                        name = name,
                        location = config.baseUrl,
                        username = config.username?.ifBlank { null },
                        encryptedPassword = config.password?.takeIf { it.isNotEmpty() }?.let(cipher::encrypt),
                        createdAt = now,
                    )
                is SourceConfig.Smb ->
                    SourceEntity(
                        type = SourceType.SMB,
                        name = name,
                        location = config.host,
                        port = config.port,
                        share = config.share,
                        subPath = FsPaths.normalize(config.path),
                        username = config.username?.ifBlank { null },
                        encryptedPassword = config.password?.takeIf { it.isNotEmpty() }?.let(cipher::encrypt),
                        domain = config.domain?.ifBlank { null },
                        createdAt = now,
                    )
            }
        return db.sourceDao().insert(entity)
    }

    suspend fun delete(id: Long) = db.sourceDao().delete(id)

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
            is SourceConfig.WebDav -> WebDavFs(config, onBytesRead = readObserver?.let { obs -> obs::onBytesRead })
            is SourceConfig.Smb -> SmbFs(config, readObserver = readObserver, clockNs = clockNs)
        }
}
