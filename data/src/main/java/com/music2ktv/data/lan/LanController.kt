package com.music2ktv.data.lan

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicLong

interface LanOwner {
    val lanController: LanController
}

data class LanState(
    val running: Boolean = false,
    val starting: Boolean = false,
    val port: Int = 0,
    val urls: List<String> = emptyList(),
    val error: String? = null,
    val errorId: Long = 0L,
)

/** 手动开启或按设置自动开启后在前台拉起服务；始终不持久化运行状态或配对 Token。 */
class LanController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val actions: LanActions,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(LanState())
    val state = _state.asStateFlow()
    private val nextErrorId = AtomicLong(0L)
    private var token = LanHttpServer.newToken()
    private var server: LanHttpServer? = null
    private var opening: Job? = null
    private var listening = false
    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()

            override fun onLost(network: Network) = changed()

            override fun onLinkPropertiesChanged(
                network: Network,
                properties: LinkProperties,
            ) = changed()

            private fun changed() {
                scope.launch { refreshAddresses() }
            }
        }

    fun start() {
        if (_state.value.running || _state.value.starting) return
        _state.value = LanState(starting = true)
        try {
            ContextCompat.startForegroundService(context, Intent(context, LanService::class.java))
        } catch (e: IllegalStateException) {
            failStart("请在电视应用前台开启手机点歌", e, stopService = false)
        } catch (e: SecurityException) {
            failStart("没有启动手机点歌前台服务的权限", e, stopService = false)
        } catch (e: RuntimeException) {
            failStart("手机点歌前台服务启动被系统拒绝", e, stopService = false)
        }
    }

    /** 由 [LanService.onCreate] 在平台拒绝前台化时上报，立即清理状态并保留脱敏诊断原因。 */
    fun failForegroundStart(
        prefix: String,
        error: Throwable,
    ) {
        failStart(prefix, error, stopService = true)
    }

    /** 由前台服务调用，先提供通知再绑定端口。 */
    fun open() {
        if (server != null || opening?.isActive == true) return
        opening =
            scope.launch {
                var opened: LanHttpServer? = null
                try {
                    token = LanHttpServer.newToken()
                    withContext(Dispatchers.IO) {
                        var last: IOException? = null
                        for (port in 8765..8775) {
                            val candidate =
                                LanHttpServer(port, token, actions) { name -> context.assets.open("phone/$name").use { it.readBytes() } }
                            try {
                                candidate.start(10_000, true)
                                opened = candidate
                                break
                            } catch (e: IOException) {
                                candidate.stop()
                                last = e
                            }
                        }
                        if (opened == null) throw last ?: IOException("无法绑定端口")
                    }
                    connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
                    listening = true
                    server = opened
                    _state.value = LanState(running = true, port = requireNotNull(opened).listeningPort)
                    refreshAddresses()
                } catch (e: CancellationException) {
                    opened?.stop()
                    throw e
                } catch (e: IOException) {
                    opened?.stop()
                    failStart("8765–8775 端口均不可用，请停止占用端口的应用后重试", e, stopService = true)
                } catch (e: SecurityException) {
                    opened?.stop()
                    failStart("没有启动手机点歌网络服务的权限", e, stopService = true)
                } catch (e: RuntimeException) {
                    opened?.stop()
                    failStart("手机点歌网络服务初始化失败", e, stopService = true)
                } finally {
                    if (!currentCoroutineContext().isActive) opened?.stop()
                }
            }
    }

    fun resetPairing() {
        token = LanHttpServer.newToken()
        server?.replaceToken(token)
        refreshAddresses()
    }

    fun stop() {
        close()
        _state.value = LanState()
        context.stopService(Intent(context, LanService::class.java))
    }

    fun close() {
        opening?.cancel()
        opening = null
        if (listening) runCatching { connectivity.unregisterNetworkCallback(callback) }
        listening = false
        val old = server
        server = null
        scope.launch(Dispatchers.IO) { old?.stop() }
        token = LanHttpServer.newToken()
        _state.value = LanState(error = _state.value.error, errorId = _state.value.errorId)
    }

    private fun failStart(
        prefix: String,
        error: Throwable,
        stopService: Boolean,
    ) {
        val formatted = formatLanError(prefix, error)
        _state.value = LanState(error = formatted, errorId = nextErrorId.incrementAndGet())
        close()
        if (stopService) {
            runCatching { context.stopService(Intent(context, LanService::class.java)) }
        }
    }

    private fun refreshAddresses() {
        if (!_state.value.running) return
        val addresses =
            connectivity.allNetworks
                .flatMap { network ->
                    val caps = connectivity.getNetworkCapabilities(network)
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
                    ) {
                        connectivity
                            .getLinkProperties(network)
                            ?.linkAddresses
                            .orEmpty()
                            .map { it.address }
                    } else {
                        emptyList()
                    }
                }.filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .distinct()
        _state.value = _state.value.copy(urls = addresses.map { "http://$it:${_state.value.port}/#token=$token" })
    }

    companion object {
        private const val MAX_DIAGNOSTIC_CHARS = 96
        private val TOKEN_PARAM_REGEX = Regex("(?i)(#?token)=[^\\s&#;,)]+")
        private val BEARER_REGEX = Regex("(?i)Bearer\\s+\\S+")
        private val USERINFO_REGEX = Regex("://[^/@\\s]+@")
        private val FS_PATH_REGEX = Regex("(^|\\s)/(?:data|storage|mnt|sdcard|system|vendor|product)\\S*")
        private val CONTROL_CHARS_REGEX = Regex("[\\p{Cntrl}\\s]+")

        internal fun sanitizeLanError(
            typeName: String,
            message: String?,
        ): String {
            val type = typeName.ifBlank { "Error" }
            val cleaned =
                message
                    ?.replace(TOKEN_PARAM_REGEX, "$1=***")
                    ?.replace(BEARER_REGEX, "Bearer ***")
                    ?.replace(USERINFO_REGEX, "://***@")
                    ?.replace(FS_PATH_REGEX, "$1[path]")
                    ?.replace(CONTROL_CHARS_REGEX, " ")
                    ?.trim()
                    .orEmpty()
            if (cleaned.isEmpty() || cleaned.equals(type, ignoreCase = true)) return type
            val capped = if (cleaned.length > MAX_DIAGNOSTIC_CHARS) cleaned.take(MAX_DIAGNOSTIC_CHARS) + "…" else cleaned
            return "$type: $capped"
        }

        internal fun formatLanError(
            prefix: String,
            error: Throwable,
        ): String = "$prefix（${sanitizeLanError(error.javaClass.simpleName, error.message)}）"
    }
}
