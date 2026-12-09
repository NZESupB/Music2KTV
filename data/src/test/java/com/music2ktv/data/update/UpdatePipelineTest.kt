package com.music2ktv.data.update

import android.content.Context
import com.music2ktv.data.settings.Preferences
import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.MirrorNode
import com.music2ktv.engine.update.RequestPurpose
import com.music2ktv.engine.update.UpdateAsset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdatePipelineTest {
    private lateinit var context: Context
    private lateinit var preferences: Preferences
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.cacheDir.resolve(UpdateManager.UPDATES_DIR_NAME).deleteRecursively()
        context
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        preferences = Preferences(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        context.cacheDir.resolve(UpdateManager.UPDATES_DIR_NAME).deleteRecursively()
    }

    @Test
    fun `metadata failover skips fake 200 HTML and 429 and succeeds on third node`() {
        val server = MockWebServer()
        val seenPaths = CopyOnWriteArrayList<String>()
        val validJson =
            """
            [
              {
                "tag_name": "v0.4.0",
                "name": "v0.4.0",
                "draft": false,
                "prerelease": false,
                "body": "notes",
                "assets": [
                  {
                    "name": "Music2KTV-v0.4.0-arm64-v8a.apk",
                    "size": 128,
                    "browser_download_url": "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-arm64-v8a.apk"
                  }
                ]
              }
            ]
            """.trimIndent()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.target
                    seenPaths += path
                    return when {
                        path.startsWith("/n1/") ->
                            MockResponse
                                .Builder()
                                .code(200)
                                .addHeader("Content-Type", "text/html; charset=utf-8")
                                .body("<!DOCTYPE html><html><body>fake 200 home</body></html>")
                                .build()
                        path.startsWith("/n2/") -> MockResponse(code = 429)
                        path.startsWith("/n3/") ->
                            MockResponse
                                .Builder()
                                .code(200)
                                .addHeader("Content-Type", "application/json")
                                .body(validJson)
                                .build()
                        else -> MockResponse(code = 404)
                    }
                }
            }
        server.start()
        try {
            val n1 = testNode("n1", "节点1")
            val n2 = testNode("n2", "节点2")
            val n3 = testNode("n3", "节点3")
            val client =
                UpdateClient(
                    urlRewriter = { _, node -> server.url("/${node.id}/releases").toString() },
                    redirectAllowed = { _, _ -> true },
                    nodesProvider = { _, _, _, _, _ -> listOf(n1, n2, n3) },
                )
            val outcome =
                client.fetchReleases(
                    mode = MirrorMode.AUTO,
                    customMirrorPrefix = null,
                    includePrerelease = false,
                    userAgent = "Music2KTV/0.3.0",
                )
            assertEquals("n3", outcome.node.id)
            assertEquals(1, outcome.releases.size)
            assertEquals("v0.4.0", outcome.releases.single().tagName)
            assertEquals(listOf("/n1/releases", "/n2/releases", "/n3/releases"), seenPaths)
        } finally {
            server.close()
        }
    }

    @Test
    fun `download resumes via HTTP 206 across mirrors and resets cleanly on HTTP 200`() {
        val fullPayload = zipLikeBytes(128 * 1024)
        val splitAt = 40_000
        val server = MockWebServer()
        val seenRanges = CopyOnWriteArrayList<String?>()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seenRanges += request.headers["Range"]
                    return when {
                        request.target.startsWith("/m1/") ->
                            // Send only first splitAt bytes with Content-Length = fullPayload.size -> truncated stream!
                            MockResponse
                                .Builder()
                                .code(200)
                                .addHeader("Content-Length", fullPayload.size.toString())
                                .body(Buffer().write(fullPayload, 0, splitAt))
                                .build()
                        request.target.startsWith("/m2/") -> {
                            val range = request.headers["Range"]
                            assertEquals("bytes=$splitAt-", range)
                            MockResponse
                                .Builder()
                                .code(206)
                                .addHeader("Content-Range", "bytes $splitAt-${fullPayload.lastIndex}/${fullPayload.size}")
                                .body(Buffer().write(fullPayload, splitAt, fullPayload.size - splitAt))
                                .build()
                        }
                        request.target.startsWith("/m200/") ->
                            // Ignores Range and returns full 200 OK
                            MockResponse
                                .Builder()
                                .code(200)
                                .addHeader("Content-Length", fullPayload.size.toString())
                                .body(Buffer().write(fullPayload))
                                .build()
                        else -> MockResponse(code = 404)
                    }
                }
            }
        server.start()
        try {
            val partFile = File(context.cacheDir, "updates/resume.apk.part")
            val asset =
                UpdateAsset(
                    name = "Music2KTV-v0.4.0-arm64-v8a.apk",
                    downloadUrl = "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-arm64-v8a.apk",
                    sizeBytes = fullPayload.size.toLong(),
                )
            val m1 = testNode("m1", "节点1")
            val m2 = testNode("m2", "节点2")
            val client =
                UpdateClient(
                    urlRewriter = { _, node -> server.url("/${node.id}/app.apk").toString() },
                    redirectAllowed = { _, _ -> true },
                    nodesProvider = { _, _, _, _, _ -> listOf(m1, m2) },
                )
            val outcome =
                client.downloadApk(
                    asset = asset,
                    partFile = partFile,
                    mode = MirrorMode.AUTO,
                    customMirrorPrefix = null,
                    userAgent = "Music2KTV/0.3.0",
                    handle = UpdateCallHandle(),
                )
            assertEquals("m2", outcome.node.id)
            assertArrayEquals(fullPayload, partFile.readBytes())

            // Now test HTTP 200 reset when .part has partial bytes
            val partFile2 = File(context.cacheDir, "updates/reset200.apk.part")
            partFile2.writeBytes(ByteArray(12_345) { 0x5A })
            val m200 = testNode("m200", "不支持断点节点")
            val client2 =
                UpdateClient(
                    urlRewriter = { _, node -> server.url("/${node.id}/app.apk").toString() },
                    redirectAllowed = { _, _ -> true },
                    nodesProvider = { _, _, _, _, _ -> listOf(m200) },
                )
            client2.downloadApk(
                asset = asset,
                partFile = partFile2,
                mode = MirrorMode.AUTO,
                customMirrorPrefix = null,
                userAgent = "Music2KTV/0.3.0",
                handle = UpdateCallHandle(),
            )
            assertArrayEquals("200 response must truncate and overwrite cleanly", fullPayload, partFile2.readBytes())
        } finally {
            server.close()
        }
    }

    @Test
    fun `tampered mirror switches node and waits for explicit install and permission return`() =
        runBlocking {
            val goodApk = zipLikeBytes(64 * 1024)
            val tamperedApk = goodApk.copyOf().also { it[100] = (it[100].toInt() xor 0xFF).toByte() }
            val goodSha = ApkVerifier.sha256Bytes(goodApk)

            val server = MockWebServer()
            val validJson =
                """
                [
                  {
                    "tag_name": "v0.4.0",
                    "name": "v0.4.0",
                    "draft": false,
                    "prerelease": false,
                    "body": "fix",
                    "assets": [
                      {
                        "name": "Music2KTV-v0.4.0-arm64-v8a.apk",
                        "size": ${goodApk.size},
                        "digest": "sha256:$goodSha",
                        "browser_download_url": "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-arm64-v8a.apk"
                      }
                    ]
                  }
                ]
                """.trimIndent()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when {
                            request.target.endsWith("/releases") ->
                                MockResponse
                                    .Builder()
                                    .code(200)
                                    .addHeader("Content-Type", "application/json")
                                    .body(validJson)
                                    .build()
                            request.target.startsWith("/bad/") ->
                                MockResponse
                                    .Builder()
                                    .code(200)
                                    .addHeader("Content-Length", tamperedApk.size.toString())
                                    .body(Buffer().write(tamperedApk))
                                    .build()
                            request.target.startsWith("/good/") ->
                                MockResponse
                                    .Builder()
                                    .code(200)
                                    .addHeader("Content-Length", goodApk.size.toString())
                                    .body(Buffer().write(goodApk))
                                    .build()
                            else -> MockResponse(code = 404)
                        }
                }
            server.start()
            try {
                val badNode = testNode("bad", "异常节点")
                val goodNode = testNode("good", "正常节点")
                val client =
                    UpdateClient(
                        urlRewriter = { target, node ->
                            val suffix = if (target.contains("api.github.com")) "releases" else "app.apk"
                            server.url("/${node.id}/$suffix").toString()
                        },
                        redirectAllowed = { _, _ -> true },
                        nodesProvider = { purpose, _, _, _, _ ->
                            if (purpose == RequestPurpose.API_METADATA) listOf(goodNode) else listOf(badNode, goodNode)
                        },
                    )
                val fakeVerifier =
                    object : ApkVerifier(context) {
                        override fun verify(
                            apkFile: File,
                            expectedSizeBytes: Long,
                            expectedSha256: String?,
                            installedVersionCode: Long,
                        ): ApkVerifyResult {
                            val actual = sha256File(apkFile)
                            return if (actual == expectedSha256) {
                                ApkVerifyResult.Verified(archiveVersionCode = 7L, verifiedByDigest = true, actualSha256 = actual)
                            } else {
                                ApkVerifyResult.DigestOrFileCorrupted("SHA-256 mismatch")
                            }
                        }
                    }
                val installLaunched = AtomicInteger(0)
                val settingsOpened = AtomicInteger(0)
                val canInstall = AtomicBoolean(false)
                val fakeInstaller =
                    object : ApkInstaller(context) {
                        override fun canRequestPackageInstalls(): Boolean = canInstall.get()

                        override fun openUnknownSourcesSettings(): Boolean {
                            settingsOpened.incrementAndGet()
                            return true
                        }

                        override fun launchInstall(apkFile: File): String? {
                            installLaunched.incrementAndGet()
                            return null
                        }
                    }

                val manager =
                    UpdateManager(
                        context = context,
                        scope = scope,
                        preferences = preferences,
                        client = client,
                        verifier = fakeVerifier,
                        installer = fakeInstaller,
                        installedVersionOverride = "0.3.0" to 6L,
                        supportedAbisOverride = listOf("arm64-v8a", "armeabi-v7a"),
                    )

                manager.checkForUpdates(manual = true)
                withTimeout(5_000L) {
                    while (manager.state.value !is UpdateState.Available) delay(20)
                }

                manager.startDownload()
                withTimeout(5_000L) {
                    while (manager.state.value !is UpdateState.ReadyToInstall) delay(20)
                }
                val ready = manager.state.value as UpdateState.ReadyToInstall
                assertTrue(ready.apkFile.exists())
                assertArrayEquals(goodApk, ready.apkFile.readBytes())
                assertEquals(0, installLaunched.get())
                assertEquals(0, settingsOpened.get())
                manager.onActivityResumed()
                assertEquals(0, settingsOpened.get())

                manager.installReadyApk()
                assertTrue(manager.state.value is UpdateState.NeedsInstallPermission)
                assertEquals(1, settingsOpened.get())
                canInstall.set(true)
                manager.onActivityResumed()
                assertTrue(manager.state.value is UpdateState.ReadyToInstall)
                assertEquals(1, installLaunched.get())
                manager.onActivityResumed()
                assertEquals(1, installLaunched.get())
            } finally {
                server.close()
            }
        }

    @Test
    fun `headers returned with stalled body can cancel and immediately retry after old owner closes`() =
        runBlocking {
            val payload = zipLikeBytes(96 * 1024)
            val server = MockWebServer()
            val requests = AtomicInteger()
            val ranges = CopyOnWriteArrayList<String?>()
            val bodyStarted = CountDownLatch(1)
            val ownerClosing = CountDownLatch(1)
            val releaseOwner = CountDownLatch(1)
            val apkCalls = AtomicInteger()
            val baseClient =
                OkHttpClient
                    .Builder()
                    .eventListenerFactory { call ->
                        if (!call
                                .request()
                                .url.encodedPath
                                .endsWith("/apk") ||
                            apkCalls.incrementAndGet() != 1
                        ) {
                            EventListener.NONE
                        } else {
                            object : EventListener() {
                                override fun responseBodyStart(call: Call) {
                                    bodyStarted.countDown()
                                }

                                override fun responseFailed(
                                    call: Call,
                                    ioe: IOException,
                                ) {
                                    ownerClosing.countDown()
                                    check(releaseOwner.await(5, TimeUnit.SECONDS))
                                }
                            }
                        }
                    }.build()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.target == "/api") return metadataResponse(payload.size)
                        ranges += request.headers["Range"]
                        return if (requests.incrementAndGet() == 1) {
                            MockResponse
                                .Builder()
                                .body(Buffer().write(payload))
                                .throttleBody(1024, 2, TimeUnit.SECONDS)
                                .build()
                        } else {
                            MockResponse.Builder().body(Buffer().write(payload)).build()
                        }
                    }
                }
            server.start()
            try {
                val manager = pipelineManager(server, baseClient = baseClient)
                manager.checkForUpdates(true)
                awaitState<UpdateState.Available>(manager)
                manager.startDownload()
                assertTrue(bodyStarted.await(3, TimeUnit.SECONDS))
                val part = File(context.cacheDir, "updates/$TEST_APK_NAME.part")
                withTimeout(3_000) { while (part.length() == 0L) delay(10) }
                manager.cancelDownload()
                assertTrue(ownerClosing.await(3, TimeUnit.SECONDS))
                manager.startDownload()
                assertTrue("旧 owner 未退出前不得删临时文件", part.exists())
                assertEquals("旧 owner 未退出前不得发新请求", 1, requests.get())
                releaseOwner.countDown()
                val ready = awaitState<UpdateState.ReadyToInstall>(manager)
                assertEquals(2, requests.get())
                assertEquals(listOf(null, null), ranges.toList())
                assertArrayEquals(payload, ready.apkFile.readBytes())
                assertFalse(part.exists())
                delay(100)
                assertEquals(ready, manager.state.value)
            } finally {
                releaseOwner.countDown()
                server.close()
            }
        }

    @Test
    fun `cancel waits for body close before clearing part and starting queued retry`() =
        runBlocking {
            val cancelled = CountDownLatch(1)
            val closing = CountDownLatch(1)
            val releaseClose = CountDownLatch(1)
            val calls = AtomicInteger()
            val base =
                inMemoryClient(transformResponse = { call, response ->
                    if (call.request().url.encodedPath != "/apk" || calls.incrementAndGet() != 1) {
                        response
                    } else {
                        val source =
                            object : Source {
                                var sent = false

                                override fun timeout() = Timeout.NONE

                                override fun read(
                                    sink: Buffer,
                                    byteCount: Long,
                                ): Long {
                                    if (!sent) {
                                        sent = true
                                        sink.write(zipLikeBytes(64))
                                        return 64
                                    }
                                    check(cancelled.await(5, TimeUnit.SECONDS))
                                    throw IOException("测试取消读取")
                                }

                                override fun close() {
                                    closing.countDown()
                                    check(releaseClose.await(5, TimeUnit.SECONDS))
                                }
                            }.buffer()
                        response
                            .newBuilder()
                            .body(
                                object : ResponseBody() {
                                    override fun contentType() = null

                                    override fun contentLength() = 128L

                                    override fun source() = source
                                },
                            ).build()
                    }
                })
                    .newBuilder()
                    .eventListener(
                        object : EventListener() {
                            override fun canceled(call: Call) {
                                cancelled.countDown()
                            }
                        },
                    ).build()
            try {
                val manager = pipelineManager(baseClient = base)
                manager.checkForUpdates(true)
                awaitState<UpdateState.Available>(manager)
                manager.startDownload()
                val part = File(context.cacheDir, "updates/$TEST_APK_NAME.part")
                withTimeout(3_000) { while (part.length() == 0L) delay(10) }
                manager.cancelDownload()
                assertTrue(closing.await(3, TimeUnit.SECONDS))
                manager.startDownload()
                assertTrue(part.exists())
                assertEquals(1, calls.get())
                releaseClose.countDown()
                val ready = awaitState<UpdateState.ReadyToInstall>(manager)
                assertEquals(2, calls.get())
                assertFalse(part.exists())
                assertArrayEquals(zipLikeBytes(128), ready.apkFile.readBytes())
                delay(100)
                assertEquals(ready, manager.state.value)
            } finally {
                cancelled.countDown()
                releaseClose.countDown()
            }
        }

    @Test
    fun `dismissed download only becomes ready even when install permission already exists`() =
        runBlocking {
            val verificationStarted = CountDownLatch(1)
            val finishVerification = CountDownLatch(1)
            val installs = AtomicInteger()
            val settingsOpened = AtomicInteger()
            try {
                val verifier =
                    object : ApkVerifier(context) {
                        override fun verify(
                            apkFile: File,
                            expectedSizeBytes: Long,
                            expectedSha256: String?,
                            installedVersionCode: Long,
                        ): ApkVerifyResult {
                            verificationStarted.countDown()
                            check(finishVerification.await(5, TimeUnit.SECONDS))
                            return ApkVerifyResult.Verified(7, false, "test")
                        }
                    }
                val manager = pipelineManager(verifier = verifier, installs = installs, settingsOpened = settingsOpened)
                manager.checkForUpdates(true)
                awaitState<UpdateState.Available>(manager)
                manager.startDownload()
                assertTrue(verificationStarted.await(3, TimeUnit.SECONDS))
                manager.dismissDialog()
                finishVerification.countDown()
                awaitState<UpdateState.ReadyToInstall>(manager)
                manager.onActivityResumed()
                assertEquals(0, installs.get())
                assertEquals(0, settingsOpened.get())
                assertFalse(manager.dialogRequested.value)
                manager.installReadyApk()
                assertEquals(1, installs.get())
            } finally {
                finishVerification.countDown()
            }
        }

    @Test
    fun `dismiss or denied permission return consumes continuation intent`() =
        runBlocking {
            val installs = AtomicInteger()
            val canInstall = AtomicBoolean(false)
            val settingsOpened = AtomicInteger()
            try {
                val manager = pipelineManager(installs = installs, canInstall = canInstall, settingsOpened = settingsOpened)
                manager.checkForUpdates(true)
                awaitState<UpdateState.Available>(manager)
                manager.startDownload()
                awaitState<UpdateState.ReadyToInstall>(manager)
                manager.installReadyApk()
                assertEquals(1, settingsOpened.get())
                manager.dismissDialog()
                canInstall.set(true)
                manager.onActivityResumed()
                assertEquals(0, installs.get())
                assertFalse(manager.dialogRequested.value)

                canInstall.set(false)
                manager.requestInstallPermission()
                manager.onActivityResumed()
                canInstall.set(true)
                manager.onActivityResumed()
                assertEquals("拒绝返回后其他 resume 不得续装", 0, installs.get())

                canInstall.set(false)
                manager.requestInstallPermission()
                canInstall.set(true)
                manager.onActivityResumed()
                manager.onActivityResumed()
                assertEquals(1, installs.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `request timeouts reserve API direct with a monotonic clock`() {
        verifyScheduledRequestBudgets(webFallback = false)
    }

    @Test
    fun `web latest and expanded requests share reserved direct budget`() {
        verifyScheduledRequestBudgets(webFallback = true)
    }

    private fun verifyScheduledRequestBudgets(webFallback: Boolean) {
        val now = AtomicLong()
        val paths = mutableListOf<String>()
        val webAllowances = mutableListOf<Long>()
        val mirror = testNode("mirror", "镜像")
        val direct = testNode("direct", "直连").copy(prefix = null)
        val base =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    paths += path
                    val allowance = chain.call().timeout().timeoutNanos()
                    if (!path.startsWith("/direct/") || (path.endsWith("/api") && webFallback)) {
                        now.addAndGet(allowance)
                        throw InterruptedIOException("模拟节点耗尽分配预算")
                    }
                    if (!path.endsWith("/api")) webAllowances += allowance
                    now.addAndGet(100_000_000L)
                    val body =
                        when {
                            path.endsWith("/latest") -> """{"tag_name":"v0.4.0"}"""
                            path.endsWith("/assets") ->
                                """<a href="/NZESupB/Music2KTV/releases/download/v0.4.0/$TEST_APK_NAME">apk</a>"""
                            else -> """[{"tag_name":"v0.4.0","assets":[]}]"""
                        }
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body(body.toResponseBody())
                        .build()
                }.build()
        val client =
            UpdateClient(
                baseClient = base,
                clockNs = now::get,
                urlRewriter = { target, node ->
                    val path =
                        when {
                            target.contains("api.github.com") -> "api"
                            target.contains("expanded_assets") -> "assets"
                            else -> "latest"
                        }
                    "https://test.invalid/${node.id}/$path"
                },
                nodesProvider = { _, _, _, _, _ -> listOf(mirror, direct) },
            )
        val outcome = client.fetchReleases(MirrorMode.AUTO, null, false, "test")
        assertEquals("direct", outcome.node.id)
        assertTrue(now.get() <= 20_000_000_000L)
        if (webFallback) {
            assertEquals(listOf("/mirror/api", "/direct/api", "/mirror/latest", "/direct/latest", "/direct/assets"), paths)
            assertEquals(100_000_000L, webAllowances[0] - webAllowances[1])
        } else {
            assertEquals(listOf("/mirror/api", "/direct/api"), paths)
        }
    }

    @Test
    fun `all API mirrors timeout but API direct remains reachable within total budget`() {
        verifyBudgetFallback(webFallback = false)
    }

    @Test
    fun `API routes and web mirror timeout but web direct still fetches both resources`() {
        verifyBudgetFallback(webFallback = true)
    }

    private fun verifyBudgetFallback(webFallback: Boolean) {
        val server = MockWebServer()
        val paths = CopyOnWriteArrayList<String>()
        val mirrors = (1..3).map { testNode("m$it", "镜像$it") }
        val direct = testNode("direct", "直连").copy(prefix = null)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    paths += request.target
                    return when {
                        request.target == "/direct/api" && !webFallback -> metadataResponse(128)
                        request.target == "/direct/latest" ->
                            MockResponse
                                .Builder()
                                .addHeader("Content-Type", "application/json")
                                .body("""{"tag_name":"v0.4.0"}""")
                                .build()
                        request.target == "/direct/assets" ->
                            MockResponse
                                .Builder()
                                .body(
                                    """<a href="/NZESupB/Music2KTV/releases/download/v0.4.0/$TEST_APK_NAME">apk</a>""",
                                ).build()
                        else ->
                            MockResponse
                                .Builder()
                                .headersDelay(3, TimeUnit.SECONDS)
                                .body("[]")
                                .build()
                    }
                }
            }
        server.start()
        try {
            val client =
                UpdateClient(
                    metadataBudgetMs = 1_800,
                    clockMs = { Long.MIN_VALUE },
                    urlRewriter = { url, node ->
                        val suffix =
                            when {
                                url.contains("api.github.com") -> "api"
                                url.contains("expanded_assets") -> "assets"
                                else -> "latest"
                            }
                        server.url("/${node.id}/$suffix").toString()
                    },
                    redirectAllowed = { _, _ -> true },
                    nodesProvider = { purpose, _, _, _, _ ->
                        if (purpose == RequestPurpose.API_METADATA) mirrors + direct else listOf(mirrors.first(), direct)
                    },
                )
            val started = System.nanoTime()
            val outcome = client.fetchReleases(MirrorMode.AUTO, null, false, "test")
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals("direct", outcome.node.id)
            assertEquals("v0.4.0", outcome.releases.single().tagName)
            assertTrue("总耗时 $elapsedMs ms 超限", elapsedMs < 2_300)
            assertTrue(paths.containsAll(mirrors.map { "/${it.id}/api" }))
            if (webFallback) assertTrue(paths.containsAll(listOf("/direct/api", "/m1/latest", "/direct/latest", "/direct/assets")))
        } finally {
            server.close()
        }
    }

    @Test
    fun `redirect header and stalled body consume original request budget`() {
        val server = MockWebServer()
        val paths = CopyOnWriteArrayList<String>()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    paths += request.target
                    return if (request.target == "/start") {
                        MockResponse
                            .Builder()
                            .code(302)
                            .addHeader("Location", "/body")
                            .headersDelay(200, TimeUnit.MILLISECONDS)
                            .build()
                    } else {
                        MockResponse
                            .Builder()
                            .addHeader("Content-Type", "application/json")
                            .body("[]")
                            .bodyDelay(2, TimeUnit.SECONDS)
                            .build()
                    }
                }
            }
        server.start()
        try {
            val client =
                UpdateClient(
                    metadataBudgetMs = 600,
                    urlRewriter = { _, _ -> server.url("/start").toString() },
                    redirectAllowed = { _, _ -> true },
                    nodesProvider = { _, _, _, _, _ -> listOf(testNode("direct", "直连").copy(prefix = null)) },
                )
            val started = System.nanoTime()
            val failure = runCatching { client.fetchReleases(MirrorMode.DIRECT_ONLY, null, true, "test") }.exceptionOrNull()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(failure is IOException)
            assertTrue("耗时 $elapsedMs ms", elapsedMs in 500..1_000)
            assertEquals(listOf("/start", "/body"), paths.toList())
        } finally {
            server.close()
        }
    }

    @Test
    fun `all routes exhausted stop at total deadline without web grace extension`() {
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse
                        .Builder()
                        .headersDelay(2, TimeUnit.SECONDS)
                        .body("[]")
                        .build()
            }
        server.start()
        try {
            val client =
                UpdateClient(
                    metadataBudgetMs = 900,
                    urlRewriter = { _, _ -> server.url("/timeout").toString() },
                    redirectAllowed = { _, _ -> true },
                    nodesProvider = { _, _, _, _, _ ->
                        listOf(testNode("mirror", "镜像"), testNode("direct", "直连").copy(prefix = null))
                    },
                )
            val started = System.nanoTime()
            val failure = runCatching { client.fetchReleases(MirrorMode.AUTO, null, false, "test") }.exceptionOrNull()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(failure is IOException)
            assertTrue("耗时 $elapsedMs ms", elapsedMs in 800..1_400)
            assertEquals(4, server.requestCount)
        } finally {
            server.close()
        }
    }

    private suspend inline fun <reified T : UpdateState> awaitState(manager: UpdateManager): T =
        withTimeout(5_000) {
            while (manager.state.value !is T) delay(10)
            manager.state.value as T
        }

    private fun metadataResponse(size: Int): MockResponse =
        MockResponse
            .Builder()
            .addHeader("Content-Type", "application/json")
            .body(
                """[{"tag_name":"v0.4.0","assets":[{"name":"$TEST_APK_NAME","size":$size,
                "browser_download_url":"https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/$TEST_APK_NAME"}]}]""",
            ).build()

    private fun inMemoryClient(
        onCall: (Call) -> Unit = {},
        transformResponse: (Call, Response) -> Response = { _, response -> response },
    ): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                onCall(chain.call())
                val metadata = chain.request().url.encodedPath == "/api"
                val body =
                    if (metadata) {
                        """[{"tag_name":"v0.4.0","assets":[{"name":"$TEST_APK_NAME","size":128,
                            "browser_download_url":
                            "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/$TEST_APK_NAME"}]}]""".toByteArray()
                    } else {
                        zipLikeBytes(128)
                    }
                val response =
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", if (metadata) "application/json" else "application/octet-stream")
                        .body(body.toResponseBody())
                        .build()
                transformResponse(chain.call(), response)
            }.build()

    @Test
    fun `closing response body detaches completed call from cancellation handle`() {
        val captured = AtomicReference<Call>()
        val handle = UpdateCallHandle()
        val client =
            UpdateClient(
                baseClient = inMemoryClient(onCall = { captured.set(it) }),
                urlRewriter = { _, _ -> "https://test.invalid/api" },
                nodesProvider = { _, _, _, _, _ -> listOf(testNode("memory", "内存节点")) },
            )
        client.fetchReleases(MirrorMode.AUTO, null, true, "test", handle)
        handle.cancel()
        assertFalse("Response.use 关闭后须解除注册", captured.get().isCanceled())
    }

    private fun pipelineManager(
        server: MockWebServer? = null,
        baseClient: OkHttpClient = if (server == null) inMemoryClient() else OkHttpClient(),
        verifier: ApkVerifier =
            object : ApkVerifier(context) {
                override fun verify(
                    apkFile: File,
                    expectedSizeBytes: Long,
                    expectedSha256: String?,
                    installedVersionCode: Long,
                ): ApkVerifyResult = ApkVerifyResult.Verified(7, false, "test")
            },
        canInstall: AtomicBoolean = AtomicBoolean(true),
        installs: AtomicInteger = AtomicInteger(),
        settingsOpened: AtomicInteger = AtomicInteger(),
    ): UpdateManager =
        UpdateManager(
            context = context,
            scope = scope,
            preferences = preferences,
            client =
                UpdateClient(
                    baseClient = baseClient,
                    urlRewriter = { target, _ ->
                        val path = if (target.contains("api.github.com")) "/api" else "/apk"
                        server?.url(path)?.toString() ?: "https://test.invalid$path"
                    },
                    redirectAllowed = { _, _ -> true },
                    nodesProvider = { _, _, _, _, _ -> listOf(testNode("only", "测试节点")) },
                ),
            verifier = verifier,
            installer =
                object : ApkInstaller(context) {
                    override fun canRequestPackageInstalls(): Boolean = canInstall.get()

                    override fun openUnknownSourcesSettings(): Boolean {
                        settingsOpened.incrementAndGet()
                        return true
                    }

                    override fun launchInstall(apkFile: File): String? {
                        installs.incrementAndGet()
                        return null
                    }
                },
            installedVersionOverride = "0.3.0" to 6L,
            supportedAbisOverride = listOf("arm64-v8a"),
        )

    @Test
    fun `cold start cleanup removes obsolete apks and stale part files while keeping fresh ones`() {
        val updatesDir = File(context.cacheDir, UpdateManager.UPDATES_DIR_NAME).apply { mkdirs() }
        val oldApk = File(updatesDir, "old.apk").apply { writeBytes(zipLikeBytes(128)) }
        val newerApk = File(updatesDir, "newer.apk").apply { writeBytes(zipLikeBytes(128)) }
        val stalePart = File(updatesDir, "stale.apk.part").apply { writeBytes(ByteArray(64)) }
        val freshPart = File(updatesDir, "fresh.apk.part").apply { writeBytes(ByteArray(64)) }

        val now = 1_700_000_000_000L
        stalePart.setLastModified(now - UpdateManager.STALE_PART_TTL_MS - 1_000L)
        freshPart.setLastModified(now - 60_000L)

        val verifier =
            object : ApkVerifier(context) {
                override fun readArchiveVersionCode(apkFile: File): Long? =
                    when (apkFile.name) {
                        "old.apk" -> 6L
                        "newer.apk" -> 7L
                        else -> null
                    }
            }
        val manager =
            UpdateManager(
                context = context,
                scope = scope,
                preferences = preferences,
                verifier = verifier,
                clockMs = { now },
                installedVersionOverride = "0.3.0" to 6L,
                supportedAbisOverride = listOf("arm64-v8a"),
            )
        manager.cleanupUpdatesDir()

        assertFalse("old apk <= installed versionCode must be deleted", oldApk.exists())
        assertTrue("newer apk > installed versionCode must be preserved", newerApk.exists())
        assertFalse("stale .part > 72h must be deleted", stalePart.exists())
        assertTrue("fresh .part must be preserved for resume", freshPart.exists())
    }

    private companion object {
        const val TEST_APK_NAME = "Music2KTV-v0.4.0-arm64-v8a.apk"
    }

    private fun testNode(
        id: String,
        label: String,
    ) = MirrorNode(
        id = id,
        label = label,
        prefix = "https://$id.example.test/",
        supportsApi = true,
        supportsWebRelease = true,
        supportsDownload = true,
    )

    private fun zipLikeBytes(size: Int): ByteArray =
        ByteArray(size) { i ->
            when (i) {
                0 -> 0x50
                1 -> 0x4B
                2 -> 0x03
                3 -> 0x04
                else -> ((i * 29) and 0xFF).toByte()
            }
        }
}
