package com.music2ktv.data.source

import okhttp3.Authenticator
import okhttp3.Challenge
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/** HTTP Digest（RFC 2617 / RFC 7616）计算，纯函数便于单测。 */
internal object DigestAuth {
    private val random = SecureRandom()

    /** 支持的 algorithm（不区分大小写）；缺省为 MD5。 */
    fun isSupported(algorithm: String?): Boolean = digestName(algorithm) != null

    /**
     * 计算 response 值。[qop] 为 null 时使用 RFC 2069 旧算法（不含 nc/cnonce）。
     * [uri] 为请求目标（编码后的路径 + 查询串）。
     */
    fun response(
        algorithm: String?,
        username: String,
        password: String,
        realm: String,
        nonce: String,
        method: String,
        uri: String,
        qop: String?,
        nc: String,
        cnonce: String,
    ): String {
        val name = requireNotNull(digestName(algorithm)) { "不支持的 Digest 算法：$algorithm" }
        var ha1 = hash(name, "$username:$realm:$password")
        if (algorithm.orEmpty().endsWith("-sess", ignoreCase = true)) ha1 = hash(name, "$ha1:$nonce:$cnonce")
        val ha2 = hash(name, "$method:$uri")
        return if (qop == null) hash(name, "$ha1:$nonce:$ha2") else hash(name, "$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
    }

    fun newCnonce(): String = ByteArray(16).also(random::nextBytes).toHex()

    private fun digestName(algorithm: String?): String? =
        when (algorithm?.uppercase()?.removeSuffix("-SESS")) {
            null, "MD5" -> "MD5"
            "SHA-256" -> "SHA-256"
            else -> null
        }

    private fun hash(
        name: String,
        text: String,
    ): String = MessageDigest.getInstance(name).digest(text.toByteArray(Charsets.UTF_8)).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

/**
 * WebDAV 认证：同时作为 [Authenticator]（响应 401 质询）与 [Interceptor]（复用上次质询抢先认证，
 * 避免每次 Range 读取都多一次 401 往返）。支持 Basic 与 Digest（qop=auth 或旧算法）。
 *
 * 同一请求最多应答两次质询（首次 + nonce 过期 stale=true），密码错误时不会无限重试。
 */
internal class WebDavAuthenticator(
    private val username: String,
    private val password: String,
) : Authenticator,
    Interceptor {
    /** 最近一次成功应答的质询；Basic 时 [basicHeader] 非空，Digest 时 [digest] 非空。 */
    private class Cached(
        val basicHeader: String?,
        val digest: Map<String, String>?,
        val nc: AtomicInteger = AtomicInteger(0),
    )

    @Volatile private var cached: Cached? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val state = cached
        if (state == null || request.header(AUTHORIZATION) != null) return chain.proceed(request)
        val header = state.basicHeader ?: digestHeader(request, state.digest!!, state.nc.incrementAndGet())
        return chain.proceed(request.newBuilder().header(AUTHORIZATION, header).build())
    }

    override fun authenticate(
        route: Route?,
        response: Response,
    ): Request? {
        val attempts = generateSequence(response) { it.priorResponse }.count()
        val challenges = response.challenges()
        val digest = challenges.firstOrNull { it.scheme.equals("Digest", true) && isSupportedDigest(it) }
        val stale = digest?.authParams?.get("stale").equals("true", ignoreCase = true)
        // 已带凭据仍被拒：除 nonce 过期外视为密码错误，交给调用方按 401 报错
        if (attempts >= 3 || (attempts >= 2 && !stale)) return null
        val request = response.request
        if (digest != null) {
            val params = digest.authParams.mapNotNull { (k, v) -> k?.let { it to v } }.toMap()
            if (params["nonce"] == null) return null
            val state = Cached(basicHeader = null, digest = params)
            cached = state
            return request.newBuilder().header(AUTHORIZATION, digestHeader(request, params, state.nc.incrementAndGet())).build()
        }
        val basic = challenges.firstOrNull { it.scheme.equals("Basic", true) } ?: return null
        val header = basicHeader(basic)
        cached = Cached(basicHeader = header, digest = null)
        return request.newBuilder().header(AUTHORIZATION, header).build()
    }

    /** 只实现 MD5/SHA-256 与 qop=auth（或无 qop 的旧算法）；仅提供 auth-int 等时不应答。 */
    private fun isSupportedDigest(challenge: Challenge): Boolean {
        val qop = challenge.authParams["qop"]
        return DigestAuth.isSupported(challenge.authParams["algorithm"]) && (qop == null || "auth" in qopOptions(qop))
    }

    private fun qopOptions(qop: String): List<String> = qop.split(',').map { it.trim() }

    private fun basicHeader(challenge: Challenge): String = Credentials.basic(username, password, challenge.charset)

    private fun digestHeader(
        request: Request,
        params: Map<String, String>,
        count: Int,
    ): String {
        val realm = params["realm"].orEmpty()
        val nonce = params.getValue("nonce")
        val algorithm = params["algorithm"]
        val opaque = params["opaque"]
        // 服务器可能同时提供 auth 与 auth-int，只实现 auth；未提供 qop 时退回旧算法
        val qop = params["qop"]?.let { "auth" }
        val uri = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
        val nc = count.toString(16).padStart(8, '0')
        val cnonce = DigestAuth.newCnonce()
        val response = DigestAuth.response(algorithm, username, password, realm, nonce, request.method, uri, qop, nc, cnonce)
        return buildString {
            append("Digest username=\"").append(quote(username)).append('"')
            append(", realm=\"").append(quote(realm)).append('"')
            append(", nonce=\"").append(quote(nonce)).append('"')
            append(", uri=\"").append(quote(uri)).append('"')
            if (algorithm != null) append(", algorithm=").append(algorithm)
            append(", response=\"").append(response).append('"')
            if (qop != null) {
                append(", qop=")
                    .append(qop)
                    .append(", nc=")
                    .append(nc)
                    .append(", cnonce=\"")
                    .append(cnonce)
                    .append('"')
            }
            if (opaque != null) append(", opaque=\"").append(quote(opaque)).append('"')
        }
    }

    private fun quote(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")

    private companion object {
        const val AUTHORIZATION = "Authorization"
    }
}
