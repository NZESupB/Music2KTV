package com.music2ktv.data.lan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LanHttpServerTest {
    private lateinit var server: LanHttpServer
    private val calls = AtomicInteger()
    private val token = "a".repeat(64)

    @Before
    fun start() {
        server =
            LanHttpServer(
                0,
                token,
                LanActions { method, path, query, body ->
                    calls.incrementAndGet()
                    if (path == "/api/fail") throw IllegalArgumentException("private-body-must-not-appear")
                    buildJsonObject {
                        put("method", method)
                        put("query", query["q"].orEmpty())
                        put("body", body)
                    }
                },
            ) { if (it == "index.html") "<html>手机点歌</html>".toByteArray() else null }
        server.start(3_000, true)
    }

    @After
    fun stop() = server.stop()

    @Test
    fun publicPageAndUnknownAssets() {
        assertEquals(200, request("/").first)
        assertEquals(404, request("/private").first)
        assertEquals(0, calls.get())
    }

    @Test
    fun apiRequiresBearerToken() {
        assertEquals(401, request("/api/queue").first)
        assertEquals(401, request("/api/queue", auth = "wrong").first)
        assertEquals(401, request("/api/queue?token=$token").first)
        assertEquals(0, calls.get())
    }

    @Test
    fun pairingRotationRevokesOldClients() {
        assertEquals(200, request("/api/queue", auth = token).first)
        server.replaceToken("b".repeat(64))
        assertEquals(401, request("/api/queue", auth = token).first)
        assertEquals(200, request("/api/queue", auth = "b".repeat(64)).first)
    }

    @Test
    fun chineseQueryAndJsonBodyReachActions() {
        val search = request("/api/songs?q=%E6%99%9A%E9%A3%8E", auth = token)
        assertEquals(
            "晚风",
            Json
                .parseToJsonElement(search.second)
                .jsonObject["query"]
                ?.jsonPrimitive
                ?.content,
        )
        val post = request("/api/queue", "POST", token, """{"songId":7,"singer":"小明"}""")
        val body = Json.parseToJsonElement(post.second).jsonObject["body"] as JsonObject
        assertEquals("小明", body["singer"]?.jsonPrimitive?.content)
    }

    @Test
    fun rejectsCrossOriginAndLargeOrMalformedBodies() {
        assertEquals(403, request("/api/queue", "POST", token, "{}", "http://other.example").first)
        assertEquals(413, request("/api/queue", "POST", token, " ".repeat(128 * 1024 + 1)).first)
        assertEquals(400, request("/api/queue", "POST", token, "not-json").first)
        assertEquals(400, request("/api/queue", "POST", token, "[]").first)
        assertEquals(0, calls.get())
    }

    @Test
    fun actionErrorsDoNotEchoPrivateRequestData() {
        val response = request("/api/fail", auth = token)
        assertEquals(400, response.first)
        assertFalse(response.second.contains("private-body"))
        assertFalse(response.second.contains(token))
    }

    @Test
    fun concurrentClientsUseSameActionHandler() {
        val requests = List(4) { CompletableFuture.supplyAsync { request("/api/queue", "POST", token, "{\"songId\":$it}").first } }
        requests.forEach { assertEquals(200, it.get()) }
        assertEquals(4, calls.get())
    }

    @Test
    fun randomTokensHaveFullLengthAndDiffer() {
        val first = LanHttpServer.newToken()
        val second = LanHttpServer.newToken()
        assertTrue(first.matches(Regex("[0-9a-f]{64}")))
        assertFalse(first == second)
    }

    private fun request(
        path: String,
        method: String = "GET",
        auth: String? = null,
        body: String? = null,
        origin: String? = null,
    ): Pair<Int, String> {
        val client = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()
        val request =
            Request
                .Builder()
                .url("http://127.0.0.1:${server.listeningPort}$path")
                .method(method, body?.toRequestBody("application/json".toMediaType()))
        if (auth != null) request.header("Authorization", "Bearer $auth")
        if (origin != null) request.header("Origin", origin)
        return try {
            client.newCall(request.build()).execute().use { it.code to it.body.string() }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
