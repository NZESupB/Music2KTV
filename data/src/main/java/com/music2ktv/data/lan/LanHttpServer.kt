package com.music2ktv.data.lan

import com.music2ktv.engine.io.toHexString
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Semaphore

fun interface LanActions {
    suspend fun execute(
        method: String,
        path: String,
        query: Map<String, String>,
        body: JsonObject,
    ): JsonElement
}

class LanApiException(
    val status: NanoHTTPD.Response.Status,
    message: String,
    val code: String =
        when (status) {
            NanoHTTPD.Response.Status.NOT_FOUND -> "not_found"
            NanoHTTPD.Response.Status.CONFLICT -> "conflict"
            NanoHTTPD.Response.Status.BAD_REQUEST -> "invalid_request"
            else -> "request_failed"
        },
) : IllegalArgumentException(message)

/** 不依赖 Android 的 HTTP 协议层，便于用真实 socket 验证认证、边界和响应。 */
class LanHttpServer(
    port: Int,
    @Volatile private var token: String,
    private val actions: LanActions,
    private val asset: (String) -> ByteArray?,
) : NanoHTTPD(port) {
    private val slots = Semaphore(6)

    fun replaceToken(value: String) {
        token = value
    }

    override fun serve(session: IHTTPSession): Response {
        if (!slots.tryAcquire()) return error(Response.Status.SERVICE_UNAVAILABLE, "请求过多，请稍后重试")
        try {
            if (session.method == Method.GET && session.uri in ASSETS) {
                val name = ASSETS.getValue(session.uri)
                val bytes = asset(name) ?: return error(Response.Status.NOT_FOUND, "页面不存在")
                val mime =
                    when {
                        name.endsWith(".js") -> "application/javascript"
                        name.endsWith(".css") -> "text/css"
                        else -> "text/html"
                    }
                return secure(newFixedLengthResponse(Response.Status.OK, "$mime; charset=utf-8", bytes.inputStream(), bytes.size.toLong()))
            }
            if (!session.uri.startsWith("/api/")) return error(Response.Status.NOT_FOUND, "接口不存在")
            val supplied = session.headers["authorization"].orEmpty().removePrefix("Bearer ")
            if (supplied.length != token.length || !MessageDigest.isEqual(supplied.toByteArray(), token.toByteArray())) {
                return error(Response.Status.UNAUTHORIZED, "配对已失效，请重新扫描电视二维码", "pairing_expired")
            }
            val origin = session.headers["origin"]
            if (origin != null && origin != "http://${session.headers["host"]}") return error(Response.Status.FORBIDDEN, "不允许跨站请求")
            val length = session.headers["content-length"]?.toLongOrNull() ?: 0
            if (length !in 0..MAX_BODY) return error(Response.Status.PAYLOAD_TOO_LARGE, "请求不能超过 128KB")
            if (session.headers.containsKey("transfer-encoding")) return error(Response.Status.BAD_REQUEST, "不支持分块请求")
            val body =
                if (length > 0) {
                    val bytes = ByteArray(length.toInt())
                    var read = 0
                    while (read < bytes.size) {
                        val n = session.inputStream.read(bytes, read, bytes.size - read)
                        if (n <= 0) throw IllegalArgumentException("请求正文不完整")
                        read += n
                    }
                    Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: throw IllegalArgumentException("正文需为 JSON 对象")
                } else {
                    JsonObject(emptyMap())
                }
            val result =
                runBlocking {
                    withTimeout(30_000) {
                        actions.execute(
                            session.method.name,
                            session.uri,
                            session.parameters.mapValues { it.value.firstOrNull().orEmpty() },
                            body,
                        )
                    }
                }
            return json(Response.Status.OK, result)
        } catch (e: LanApiException) {
            return error(e.status, e.message ?: "请求失败", e.code)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            return error(Response.Status.REQUEST_TIMEOUT, "操作超时，请检查电视状态", "timeout")
        } catch (e: IllegalArgumentException) {
            return error(Response.Status.BAD_REQUEST, "请求参数无效，请检查填写内容", "invalid_request")
        } catch (e: IOException) {
            return error(Response.Status.INTERNAL_ERROR, "连接或读取失败，请检查数据源与电视网络", "io_error")
        } catch (e: Exception) {
            return error(Response.Status.INTERNAL_ERROR, "操作失败，请在电视端检查状态", "internal_error")
        } finally {
            slots.release()
        }
    }

    private fun json(
        status: Response.Status,
        value: JsonElement,
    ): Response = secure(newFixedLengthResponse(status, "application/json; charset=utf-8", value.toString()))

    private fun error(
        status: Response.Status,
        message: String,
        code: String =
            when (status) {
                Response.Status.SERVICE_UNAVAILABLE -> "busy"
                Response.Status.NOT_FOUND -> "not_found"
                Response.Status.FORBIDDEN -> "forbidden"
                Response.Status.PAYLOAD_TOO_LARGE -> "payload_too_large"
                Response.Status.BAD_REQUEST -> "invalid_request"
                else -> "request_failed"
            },
    ): Response =
        json(
            status,
            Json.encodeToJsonElement(LanErrorDto(message, code)),
        )

    private fun secure(response: Response): Response =
        response.apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Referrer-Policy", "no-referrer")
            addHeader("X-Content-Type-Options", "nosniff")
            addHeader(
                "Content-Security-Policy",
                "default-src 'self'; script-src 'self'; style-src 'self'; " +
                    "img-src 'self' data:; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'",
            )
        }

    companion object {
        private const val MAX_BODY = 128L * 1024
        private val ASSETS = mapOf("/" to "index.html", "/app.js" to "app.js", "/style.css" to "style.css")

        fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.toHexString()
    }
}
