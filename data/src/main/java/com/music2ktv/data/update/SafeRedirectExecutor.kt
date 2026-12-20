package com.music2ktv.data.update

import com.music2ktv.data.core.executeCancellable
import com.music2ktv.data.core.readBytesLimited
import com.music2ktv.engine.update.MirrorNode
import com.music2ktv.engine.update.UpdateRequestBudget
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

internal class SafeRedirectExecutor(
    private val redirectAllowed: (String, MirrorNode) -> Boolean,
) {
    fun fetchText(
        client: OkHttpClient,
        initialUrl: String,
        node: MirrorNode,
        acceptHeader: String,
        userAgent: String,
        requireJsonContentType: Boolean,
        handle: UpdateCallHandle,
        window: UpdateRequestBudget.Window,
    ): String =
        execute(client, initialUrl, node, acceptHeader, userAgent, emptyMap(), handle, window).use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            if (requireJsonContentType && !contentType.contains("json")) {
                throw IOException("响应类型非 JSON（$contentType）")
            }
            response.body
                .byteStream()
                .readBytesLimited(MAX_UPDATE_METADATA_BYTES, "元数据响应超过安全上限") {
                    handle.checkCancelled("请求已取消")
                    requireRemainingNanos(window)
                }.toString(Charsets.UTF_8)
        }

    fun execute(
        client: OkHttpClient,
        initialUrl: String,
        node: MirrorNode,
        acceptHeader: String,
        userAgent: String,
        extraHeaders: Map<String, String>,
        handle: UpdateCallHandle,
        window: UpdateRequestBudget.Window? = null,
    ): Response {
        val controlledClient =
            client
                .newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            handle.checkCancelled("请求已取消")
            val request =
                Request
                    .Builder()
                    .url(currentUrl)
                    .header("Accept", acceptHeader)
                    .header("User-Agent", userAgent)
                    .apply {
                        extraHeaders.forEach { (name, value) -> header(name, value) }
                    }.build()
            val call = controlledClient.newCall(request)
            window?.let { call.timeout().timeout(requireRemainingNanos(it), TimeUnit.NANOSECONDS) }
            val response = executeCancellable(call, handle::attach, handle::detach) { handle.isCancelled }
            if (response.code !in REDIRECT_CODES) return response
            val resolved =
                response.header("Location")?.let {
                    response.request.url
                        .resolve(it)
                        ?.toString()
                }
            response.close()
            if (resolved == null) throw IOException("重定向目标缺失")
            if (++redirects > MAX_REDIRECTS) throw IOException("重定向次数过多")
            if (!redirectAllowed(resolved, node)) throw IOException("已拦截不安全的重定向目标")
            currentUrl = resolved
        }
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        fun requireRemainingNanos(window: UpdateRequestBudget.Window): Long =
            window.remainingNanos().takeIf { it > 0L } ?: throw InterruptedIOException("更新检查预算已耗尽")
    }
}
