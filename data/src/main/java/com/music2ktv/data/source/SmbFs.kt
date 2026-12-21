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
    /** 仅在测试中替换 socket 工厂（默认由 [SmbTransportAbort] 生成）；用于注入可控握手栅栏。 */
    private val socketFactoryOverride: ((SmbTransportAbort) -> javax.net.SocketFactory)? = null,
) : SourceFs {
    override val isRemote: Boolean get() = config.isRemote
    override val supportsParallelRange: Boolean get() = config.supportsParallelRange
    override val needsBlockCache: Boolean get() = config.needsBlockCache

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

    private val lock =
        java.util.concurrent.locks
            .ReentrantLock()
    private var client: SMBClient? = null
    private var share: DiskShare? = null
    private var closed = false

    /**
     * 传输取消句柄：[cancel] 只需短暂持有 [abortLock] 取引用，随后在本线程直接关闭 socket，
     * 不等 SMB 协议应答、不等 [lock]（连接建立期间 [lock] 由 IO 线程持有）。
     */
    private val abortLock = Any()
    private var abort: SmbTransportAbort? = null

    @Volatile
    private var cancelRequested = false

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

    /**
     * 关闭数据源：先打断在途传输（阻塞中的 connect/认证/read/CLOSE 应答立即失败），
     * 再尽力断开；若 IO 线程仍持有连接锁（正在连接），**不在调用线程等待**——它会在失败路径里
     * 自行断开，因此主线程关闭不会卡住。
     */
    override fun close() {
        cancelRequested = true
        synchronized(abortLock) { closed = true }
        abortTransportLocked()
        if (!lock.tryLock()) return
        try {
            disconnectLocked()
        } finally {
            lock.unlock()
        }
    }

    /** 立即中断底层 socket；重复调用幂等，不创建线程、不等待远端应答。 */
    private fun abortTransportLocked() {
        val handle = synchronized(abortLock) { abort }
        handle?.cancel()
    }

    /** 每次读取独立打开/关闭文件句柄：RandomAccessSource 没有关闭时机，缓存句柄会泄漏。 */
    private inner class SmbSource(
        private val path: String,
        private val smbPath: String,
        private val size: Long,
    ) : RandomAccessSource {
        override val length: Long get() = size

        @Volatile
        private var cancelled = false

        /**
         * 从其他线程（通常是主线程）安全中断：只置取消位 + 直接关闭底层 socket。
         *
         * 不调用 `File.close()`、不取 [lock]：smbj 的 close 要发 SMB CLOSE 并等应答（默认 60s），
         * 而连接建立期间 [lock] 由 IO 线程持有。socket 关闭后，阻塞在 connect/认证/read/CLOSE 应答上
         * 的旧 IO 立即抛错，由它在 finally 里完成正常的文件/共享/session 关闭。
         */
        override fun cancel() {
            if (cancelled) return
            cancelled = true
            // 只打断传输；不改 fs 级"已关闭"语义（同一 Fs 的下一次读取仍可重新连接）
            abortTransportLocked()
        }

        override fun read(
            position: Long,
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            FsPaths.checkRead(position, buffer.size, offset, length)
            if (length == 0) return 0
            if (size in 0..position) return -1
            if (cancelled) return -1
            val n =
                readBlockOverride?.let { reader ->
                    measureBlockingRead(readObserver, clockNs) {
                        reader(path, smbPath, position, buffer, offset, length)
                    }
                } ?: withShare(path, isCancelled = { cancelled }) { share ->
                    if (cancelled) throw IOException("SMB 读取已取消")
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
            if (cancelled) return -1
            return if (n <= 0) -1 else n
        }

        override fun close() {
            cancelled = true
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

    /**
     * 在共享上执行 [block]；连接类错误时断开重连并重试一次，其他错误转为中文 [IOException]。
     *
     * [isCancelled] 是**所属请求**（例如某个 SmbSource）的取消意图：它不仅用于读取前的检查，
     * 还一路传进 [acquire]/[connectLocked]，因此"取消发生在 read 检查之后、abort 句柄建立之前"
     * 的窗口里也不会创建一条新的、未被取消的连接。
     */
    private fun <T> withShare(
        path: String,
        isCancelled: () -> Boolean = { false },
        block: (DiskShare) -> T,
    ): T {
        val first = acquire(isCancelled)
        try {
            return block(first)
        } catch (e: Exception) {
            if (isCancelled() || !isConnectionError(e)) throw toIOException(e, path)
            invalidate(first)
        }
        // 取消后不再重连重试，否则会再次阻塞在慢速传输上
        if (isCancelled()) throw IOException("SMB 读取已取消")
        val second = acquire(isCancelled)
        try {
            return block(second)
        } catch (e: Exception) {
            if (isConnectionError(e)) invalidate(second)
            throw toIOException(e, path)
        }
    }

    private fun acquire(isCancelled: () -> Boolean = { false }): DiskShare {
        lock.lock()
        try {
            if (cancelRequested || synchronized(abortLock) { closed }) throw IOException("SMB 数据源已关闭")
            if (isCancelled()) throw IOException("SMB 读取已取消")
            return share?.takeIf { it.isConnected } ?: connectLocked(isCancelled)
        } finally {
            lock.unlock()
        }
    }

    /**
     * 建立连接。取消意图与 abort 句柄的**创建/发布在同一临界区内**完成：
     *
     * - 句柄创建后立刻重验 [isCancelled]；若期间已取消就拒绝继续连接，绝不带着一个"未取消的句柄"
     *   去 connect/认证/建共享；
     * - 取消方要么看到已发布的句柄并直接关闭 socket，要么晚一步被这里的重验覆盖，
     *   两条路径都让本次连接以取消结束，不存在"取消早于句柄建立就漏掉"的窗口；
     * - 因此取消方不需要取得 [lock]：主线程取消仍然只关 socket、不发协议 CLOSE、不建线程。
     */
    private fun connectLocked(isCancelled: () -> Boolean = { false }): DiskShare {
        disconnectLocked()
        val handle =
            synchronized(abortLock) {
                if (cancelRequested || closed) throw IOException("SMB 数据源已关闭")
                if (isCancelled()) throw IOException("SMB 读取已取消")
                // 上一次取消留下的句柄已作废：本次是新的传输，换一个干净句柄（取消不会永久禁用该 fs）
                val reusable = abort?.takeIf { !it.isCancelled }
                val created = reusable ?: SmbTransportAbort().also { abort = it }
                // 发布后重验：已取消就拒绝继续连接（其后再登记的 socket 会被该取消位立即关闭）
                if (created.isCancelled) throw IOException("SMB 读取已取消")
                created
            }
        if (isCancelled()) {
            // 取消可能发生在句柄发布之后、本行之前：由本处主动撤销，
            // 避免"已取消的请求"建出一条不会被取消的连接。
            handle.cancel()
            throw IOException("SMB 读取已取消")
        }
        // Android 没有桌面 JGSS/Kerberos；本应用使用用户名、密码和可选域名进行 NTLM 认证。
        // socket 工厂绑定到可取消句柄：连接尚未发布时也能被 cancel 打断。
        val socketFactory = socketFactoryOverride?.invoke(handle) ?: AbortAwareSocketFactory(handle)
        val smbConfig =
            SmbConfig
                .builder()
                .withAuthenticators(NtlmAuthenticator.Factory())
                .withSocketFactory(socketFactory)
                .build()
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
            // 取消/关闭发生在握手之后、发布之前：晚到的连接不得发布，直接丢弃
            if (cancelRequested || handle.isCancelled) {
                runCatching { disk.close() }
                throw IOException("SMB 读取已取消")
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
        lock.lock()
        try {
            if (share === failed) disconnectLocked()
        } finally {
            lock.unlock()
        }
    }

    private fun disconnectLocked() {
        val oldShare = share
        val oldClient = client
        share = null
        client = null
        val oldAbort = synchronized(abortLock) { abort }
        try {
            // 协议清理（LOGoff / TREE_DISCONNECT / CLOSE 应答）期间旧句柄必须仍可撤销：
            // 若这里提前清掉 abort，取消方就拿不到 socket，只能干等协议超时。
            try {
                oldShare?.close()
            } catch (_: IOException) {
                // 连接可能已断开，关闭失败无需处理
            }
            oldClient?.close()
        } finally {
            // 真正结束之后才清句柄；取消态下保留已取消句柄（下一次连接会换新句柄）
            synchronized(abortLock) { if (!cancelRequested && abort === oldAbort) abort = null }
        }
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
    val joined = FsPaths.checked(FsPaths.child(FsPaths.normalize(base), FsPaths.normalize(path)))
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
