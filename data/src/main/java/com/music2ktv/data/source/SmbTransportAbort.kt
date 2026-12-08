package com.music2ktv.data.source

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * 一次 SMB 传输（一条 socket）的可中断句柄。
 *
 * 取消方（主线程）只调用 [cancel]：它在**本线程直接关闭 socket 描述符**，不需要 SMB 协议应答、
 * 不需要 fs 锁；阻塞在 connect / 认证 / read / close 应答上的旧 IO 会立即失败退出。
 * 幂等：重复取消只关一次，不创建线程。
 */
internal class SmbTransportAbort {
    private val lock = Any()
    private var cancelled = false
    private val sockets = LinkedHashSet<Socket>()

    val isCancelled: Boolean get() = synchronized(lock) { cancelled }

    /** 登记刚创建的 socket；已取消时返回 false，调用方必须关闭并放弃本次连接。 */
    fun track(socket: Socket): Boolean {
        val abortNow =
            synchronized(lock) {
                if (cancelled) {
                    true
                } else {
                    sockets += socket
                    false
                }
            }
        if (abortNow) {
            runCatching { socket.close() }
            return false
        }
        return true
    }

    fun untrack(socket: Socket) {
        synchronized(lock) { sockets -= socket }
    }

    /** 已登记 socket 数量（测试观察用：确认取消没有逐个新建线程，而是关掉真实句柄）。 */
    internal fun trackedCount(): Int = synchronized(lock) { sockets.size }

    /** 立即关闭所有已登记 socket（不等协议 CLOSE 应答）；可从任意线程调用，重复调用幂等。 */
    fun cancel() {
        val live =
            synchronized(lock) {
                cancelled = true
                sockets.toList().also { sockets.clear() }
            }
        live.forEach { socket -> runCatching { socket.close() } }
    }
}

/**
 * 在 socket 建立阶段就登记到 [abort] 的工厂：连**未完成的 connect** 也能被取消（socket 先登记再 connect）。
 *
 * smbj 0.15.0 的 `DirectTcpTransport.connect` 只调用 `SocketFactory.createSocket(host, port)` 再把
 * 返回的 socket 存进字段，因此这里是能在"连接尚未发布"时拿到可中断句柄的最小注入点。
 */
internal class AbortAwareSocketFactory(
    private val abort: SmbTransportAbort,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
) : SocketFactory() {
    override fun createSocket(): Socket = Socket()

    override fun createSocket(
        host: String,
        port: Int,
    ): Socket = connect(Socket(), InetSocketAddress(host, port))

    override fun createSocket(
        host: String,
        port: Int,
        localHost: java.net.InetAddress,
        localPort: Int,
    ): Socket =
        connect(
            Socket().apply { bind(java.net.InetSocketAddress(localHost, localPort)) },
            InetSocketAddress(host, port),
        )

    override fun createSocket(
        host: java.net.InetAddress,
        port: Int,
    ): Socket = connect(Socket(), InetSocketAddress(host, port))

    override fun createSocket(
        address: java.net.InetAddress,
        port: Int,
        localAddress: java.net.InetAddress,
        localPort: Int,
    ): Socket =
        connect(
            Socket().apply { bind(java.net.InetSocketAddress(localAddress, localPort)) },
            InetSocketAddress(address, port),
        )

    /** 先登记再 connect：取消发生在握手期间也能立刻打断（关闭未连接的 socket 会使 connect 抛错）。 */
    private fun connect(
        socket: Socket,
        address: InetSocketAddress,
    ): Socket {
        if (!abort.track(socket)) throw IOException("SMB 连接已取消")
        try {
            socket.connect(address, connectTimeoutMs)
            socket.tcpNoDelay = true
        } catch (e: IOException) {
            abort.untrack(socket)
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    private companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
    }
}
