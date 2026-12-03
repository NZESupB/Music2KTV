package com.music2ktv.data.source

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.commons.EnumWithValue.EnumUtils
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.share.DiskShare
import com.music2ktv.engine.io.RandomAccessSource
import com.music2ktv.engine.io.RemoteReadObserver
import com.music2ktv.engine.io.asRemoteReadObserver
import java.io.FileNotFoundException
import java.io.IOException
import java.util.EnumSet

/**
 * SMB 文件系统（smbj）。连接懒建立并复用；连接断开时自动重连一次。
 *
 * 共享状态（client/share）由 [lock] 保护；IO 操作在锁外执行，smbj 的同一会话支持并发请求。
 */
class SmbFs internal constructor(
    private val config: SourceConfig.Smb,
    private val readObserver: RemoteReadObserver?,
    private val clockNs: () -> Long,
    private val readBlockOverride: (
        (path: String, smbPath: String, position: Long, buffer: ByteArray, offset: Int, length: Int) -> Int
    )?,
) : SourceFs {
    constructor(
        config: SourceConfig.Smb,
        onBytesRead: ((Int) -> Unit)? = null,
    ) : this(
        config = config,
        readObserver = onBytesRead?.asRemoteReadObserver(),
        clockNs = System::nanoTime,
        readBlockOverride = null,
    )

    internal constructor(
        config: SourceConfig.Smb,
        readObserver: RemoteReadObserver?,
        clockNs: () -> Long = System::nanoTime,
    ) : this(
        config = config,
        readObserver = readObserver,
        clockNs = clockNs,
        readBlockOverride = null,
    )

    private val lock = Any()
    private var client: SMBClient? = null
    private var share: DiskShare? = null
    private var closed = false

    private val server get() = "${config.host}:${config.port}"

    override fun list(path: String): List<FsEntry> {
        val dir = FsPaths.normalize(path)
        val smbPath = smbPath(config.path, dir)
        val items = withShare(dir) { it.list(smbPath) }
        return items
            .filter { it.fileName != "." && it.fileName != ".." }
            .map {
                val isDirectory = EnumUtils.isSet(it.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)
                FsEntry(
                    path = FsPaths.child(dir, it.fileName),
                    name = it.fileName,
                    isDirectory = isDirectory,
                    size = if (isDirectory) 0 else it.endOfFile,
                    modifiedMs = it.lastWriteTime.toEpochMillis(),
                )
            }
    }

    override fun openRandomAccess(
        path: String,
        size: Long,
    ): RandomAccessSource {
        val rel = FsPaths.normalize(path)
        return SmbSource(rel, smbPath(config.path, rel), size)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            disconnectLocked()
        }
    }

    /** 每次读取独立打开/关闭文件句柄：RandomAccessSource 没有关闭时机，缓存句柄会泄漏。 */
    private inner class SmbSource(
        private val path: String,
        private val smbPath: String,
        private val size: Long,
    ) : RandomAccessSource {
        override val length: Long get() = size

        override fun read(
            position: Long,
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            require(position >= 0 && length >= 0) { "非法读取范围 position=$position length=$length" }
            if (length == 0) return 0
            if (size in 0..position) return -1
            val n =
                readBlockOverride?.let { reader ->
                    measureBlockingRead(readObserver, clockNs) {
                        reader(path, smbPath, position, buffer, offset, length)
                    }
                } ?: withShare(path) { share ->
                    share
                        .openFile(
                            smbPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            null,
                        ).use { file ->
                            measureBlockingRead(readObserver, clockNs) {
                                file.read(buffer, position, offset, length)
                            }
                        }
                }
            return if (n <= 0) -1 else n
        }
    }

    private inline fun measureBlockingRead(
        observer: RemoteReadObserver?,
        clock: () -> Long,
        block: () -> Int,
    ): Int {
        observer?.setBlockingReadInFlight(true)
        val startedNs = clock()
        return try {
            val n = block()
            val elapsedNs = (clock() - startedNs).coerceAtLeast(0L)
            if (n > 0) observer?.onTimedBytesRead(n, elapsedNs)
            n
        } finally {
            observer?.setBlockingReadInFlight(false)
        }
    }

    /** 在共享上执行 [block]；连接类错误时断开重连并重试一次，其他错误转为中文 [IOException]。 */
    private fun <T> withShare(
        path: String,
        block: (DiskShare) -> T,
    ): T {
        val first = acquire()
        try {
            return block(first)
        } catch (e: Exception) {
            if (!isConnectionError(e)) throw toIOException(e, path)
            invalidate(first)
        }
        val second = acquire()
        try {
            return block(second)
        } catch (e: Exception) {
            if (isConnectionError(e)) invalidate(second)
            throw toIOException(e, path)
        }
    }

    private fun acquire(): DiskShare =
        synchronized(lock) {
            if (closed) throw IOException("SMB 数据源已关闭")
            share?.takeIf { it.isConnected } ?: connectLocked()
        }

    private fun connectLocked(): DiskShare {
        disconnectLocked()
        // Android 没有桌面 JGSS/Kerberos；本应用使用用户名、密码和可选域名进行 NTLM 认证。
        val smbConfig = SmbConfig.builder().withAuthenticators(NtlmAuthenticator.Factory()).build()
        val newClient = SMBClient(smbConfig)
        try {
            val connection =
                try {
                    newClient.connect(config.host, config.port)
                } catch (e: IOException) {
                    throw IOException("无法连接 SMB 服务器 $server", e)
                }
            val session =
                try {
                    connection.authenticate(authContext())
                } catch (e: SMBApiException) {
                    throw IOException(authMessage(e.status), e)
                } catch (e: SMBRuntimeException) {
                    throw IOException("SMB 认证失败：$server", e)
                }
            val connected =
                try {
                    session.connectShare(config.share)
                } catch (e: SMBApiException) {
                    throw IOException(shareMessage(e.status, config.share), e)
                } catch (e: SMBRuntimeException) {
                    throw IOException("无法连接 SMB 共享 ${config.share}", e)
                }
            val disk = connected as? DiskShare
            if (disk == null) {
                connected.close()
                throw IOException("${config.share} 不是磁盘共享")
            }
            client = newClient
            share = disk
            return disk
        } catch (e: Exception) {
            // 任一步失败都要释放本次新建的客户端（含其 socket 线程）
            newClient.close()
            throw e
        }
    }

    /** 仅当 [failed] 仍是当前共享时断开，避免并发线程重复断开刚建立的新连接。 */
    private fun invalidate(failed: DiskShare) {
        synchronized(lock) {
            if (share === failed) disconnectLocked()
        }
    }

    private fun disconnectLocked() {
        val oldShare = share
        val oldClient = client
        share = null
        client = null
        try {
            oldShare?.close()
        } catch (_: IOException) {
            // 连接可能已断开，关闭失败无需处理
        }
        oldClient?.close()
    }

    private fun authContext(): AuthenticationContext {
        val username = config.username
        return if (username.isNullOrEmpty()) {
            AuthenticationContext.anonymous()
        } else {
            AuthenticationContext(username, config.password.orEmpty().toCharArray(), config.domain.orEmpty())
        }
    }

    private fun toIOException(
        e: Exception,
        path: String,
    ): IOException =
        when {
            e is SMBApiException -> smbApiError(e, path)
            isConnectionError(e) -> IOException("与 SMB 服务器的连接已断开 $server", e)
            e is IOException -> IOException("SMB 读取失败：${path.ifEmpty { "/" }}", e)
            else -> IOException("SMB 操作失败：${path.ifEmpty { "/" }}", e)
        }
}

/** 源内相对路径拼上共享内起始目录 [base]，转为 SMB 的 `\` 分隔路径；根为 `""`。 */
internal fun smbPath(
    base: String,
    path: String,
): String {
    val joined = FsPaths.normalize(FsPaths.child(FsPaths.normalize(base), FsPaths.normalize(path)))
    require(joined.split('/').none { it == ".." }) { "非法路径：$path" }
    return joined.replace('/', '\\')
}

/** smbj 抛出的连接/会话失效类错误，可通过重连恢复。 */
internal fun isConnectionError(e: Throwable): Boolean =
    when (e) {
        is SMBApiException -> e.status in RECONNECT_STATUSES
        is TransportException, is SMBRuntimeException -> true
        else -> e.cause?.let(::isConnectionError) ?: false
    }

internal fun authMessage(status: NtStatus?): String =
    when (status) {
        NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED -> "SMB 认证失败，请检查用户名和密码"
        NtStatus.STATUS_ACCOUNT_DISABLED -> "SMB 认证失败：账户已停用"
        NtStatus.STATUS_PASSWORD_EXPIRED -> "SMB 认证失败：密码已过期"
        NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED -> "SMB 认证失败：该账户不允许网络登录"
        else -> "SMB 认证失败（$status）"
    }

internal fun shareMessage(
    status: NtStatus?,
    share: String,
): String =
    when (status) {
        NtStatus.STATUS_BAD_NETWORK_NAME -> "SMB 共享不存在：$share"
        NtStatus.STATUS_ACCESS_DENIED -> "无权访问 SMB 共享：$share"
        else -> "无法连接 SMB 共享 $share（$status）"
    }

internal fun smbApiError(
    e: SMBApiException,
    path: String,
): IOException {
    val shown = path.ifEmpty { "/" }
    return when (e.status) {
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
        NtStatus.STATUS_NO_SUCH_FILE,
        NtStatus.STATUS_NOT_FOUND,
        -> FileNotFoundException("SMB 路径不存在：$shown").apply { initCause(e) }

        NtStatus.STATUS_ACCESS_DENIED -> IOException("无权访问 SMB 路径：$shown", e)

        else -> IOException("SMB 操作失败（${e.status}）：$shown", e)
    }
}

private val RECONNECT_STATUSES =
    setOf(
        NtStatus.STATUS_NETWORK_NAME_DELETED,
        NtStatus.STATUS_USER_SESSION_DELETED,
        NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
        NtStatus.STATUS_CONNECTION_DISCONNECTED,
        NtStatus.STATUS_CONNECTION_RESET,
    )
