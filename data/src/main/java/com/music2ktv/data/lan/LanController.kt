package com.music2ktv.data.lan

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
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

interface LanOwner {
    val lanController: LanController
}

data class LanState(
    val running: Boolean = false,
    val starting: Boolean = false,
    val port: Int = 0,
    val urls: List<String> = emptyList(),
    val error: String? = null,
)

/** 只在用户开启后运行，不持久化启用状态或配对 Token。 */
class LanController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val actions: LanActions,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(LanState())
    val state = _state.asStateFlow()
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
            _state.value = LanState(error = "请在电视应用前台开启手机点歌")
        }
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
                    server = opened
                    connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
                    listening = true
                    _state.value = LanState(running = true, port = requireNotNull(opened).listeningPort)
                    refreshAddresses()
                } catch (e: IOException) {
                    _state.value = LanState(error = "8765–8775 端口均不可用，请停止占用端口的应用后重试")
                    context.stopService(Intent(context, LanService::class.java))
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
        context.stopService(Intent(context, LanService::class.java))
    }

    fun close() {
        opening?.cancel()
        opening = null
        if (listening) connectivity.unregisterNetworkCallback(callback)
        listening = false
        val old = server
        server = null
        scope.launch(Dispatchers.IO) { old?.stop() }
        token = LanHttpServer.newToken()
        _state.value = LanState(error = _state.value.error)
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
}
