package com.music2ktv.data.source

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Credentials
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class WebDavFsTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun fs(
        username: String? = null,
        password: String? = null,
        base: String = server.url("/dav/音乐/").toString(),
    ) = WebDavFs(SourceConfig.WebDav(base, username, password))

    private fun multistatus(vararg responses: String) =
        """<?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:">${responses.joinToString("")}</D:multistatus>"""

    private fun entry(
        href: String,
        collection: Boolean = false,
        length: Long? = null,
        modified: String? = null,
    ) = """<D:response><D:href>$href</D:href><D:propstat><D:prop>
        <D:resourcetype>${if (collection) "<D:collection/>" else ""}</D:resourcetype>
        ${length?.let { "<D:getcontentlength>$it</D:getcontentlength>" } ?: ""}
        ${modified?.let { "<D:getlastmodified>$it</D:getlastmodified>" } ?: ""}
        </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""

    private fun ok207(body: String) =
        MockResponse
            .Builder()
            .code(207)
            .setHeader("Content-Type", "application/xml; charset=utf-8")
            .body(body)
            .build()

    private fun code(code: Int) = MockResponse.Builder().code(code).build()

    @Test
    fun listParsesMultistatus() {
        val absolute = server.url("/dav/%E9%9F%B3%E4%B9%90/%E5%91%A8%E6%9D%B0%E4%BC%A6/").toString()
        val xml =
            multistatus(
                entry("/dav/%E9%9F%B3%E4%B9%90/", collection = true),
                entry(absolute, collection = true, modified = "Mon, 01 Jan 2024 00:00:00 GMT"),
                entry("/dav/%E9%9F%B3%E4%B9%90/my%20song.mp3", length = 12345, modified = "Mon, 01 Jan 2024 00:00:00 GMT"),
                // 非 200 的 propstat 中的属性必须忽略
                """<D:response><D:href>/dav/%E9%9F%B3%E4%B9%90/a.flac</D:href>
                <D:propstat><D:prop><D:resourcetype/><D:getlastmodified>garbage</D:getlastmodified></D:prop>
                <D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                <D:propstat><D:prop><D:getcontentlength>999</D:getcontentlength><D:resourcetype><D:collection/></D:resourcetype></D:prop>
                <D:status>HTTP/1.1 404 Not Found</D:status></D:propstat></D:response>""",
            )
        server.enqueue(ok207(xml))

        val entries = fs().list("")

        val request = server.takeRequest()
        assertEquals("PROPFIND", request.method)
        assertEquals("1", request.headers["Depth"])
        assertEquals("/dav/%E9%9F%B3%E4%B9%90/", request.target)
        val body = request.body!!.utf8()
        assertTrue(body.contains("resourcetype") && body.contains("getcontentlength") && body.contains("getlastmodified"))

        assertEquals(
            listOf(
                FsEntry("周杰伦", "周杰伦", true, 0, 1704067200000),
                FsEntry("my song.mp3", "my song.mp3", false, 12345, 1704067200000),
                FsEntry("a.flac", "a.flac", false, -1, 0),
            ),
            entries,
        )
    }

    @Test
    fun listReturnsRejectedChildrenAsInaccessible() {
        server.enqueue(
            ok207(
                multistatus(
                    entry("/dav/%E9%9F%B3%E4%B9%90/", collection = true),
                    entry("/dav/%E9%9F%B3%E4%B9%90/a.mp3", length = 1),
                    // 整个 response 被拒绝
                    """<D:response><D:href>/dav/%E9%9F%B3%E4%B9%90/%E7%A7%81%E5%AF%86/</D:href>
                    <D:status>HTTP/1.1 403 Forbidden</D:status></D:response>""",
                    // 所有 propstat 都失败，类型未知
                    """<D:response><D:href>/dav/%E9%9F%B3%E4%B9%90/b.mp3</D:href><D:propstat>
                    <D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/></D:prop>
                    <D:status>HTTP/1.1 403 Forbidden</D:status></D:propstat></D:response>""",
                ),
            ),
        )

        val entries = fs().list("")

        assertEquals(
            listOf(
                FsEntry("a.mp3", "a.mp3", false, 1, 0),
                FsEntry("私密", "私密", false, -1, 0, accessible = false),
                FsEntry("b.mp3", "b.mp3", false, -1, 0, accessible = false),
            ),
            entries,
        )
    }

    @Test
    fun listSubdirectoryEncodesPathAndSkipsSelf() {
        server.enqueue(
            ok207(
                multistatus(
                    entry("/dav/%E9%9F%B3%E4%B9%90/%E5%91%A8%E6%9D%B0%E4%BC%A6/new%20album/", collection = true),
                    entry("/dav/%E9%9F%B3%E4%B9%90/%E5%91%A8%E6%9D%B0%E4%BC%A6/new%20album/%E6%99%B4%E5%A4%A9.mp3", length = 7),
                ),
            ),
        )
        // baseUrl 未编码、无结尾斜杠
        val base = "http://${server.hostName}:${server.port}/dav/音乐"

        val entries = fs(base = base).list("周杰伦/new album")

        assertEquals("/dav/%E9%9F%B3%E4%B9%90/%E5%91%A8%E6%9D%B0%E4%BC%A6/new%20album/", server.takeRequest().target)
        assertEquals(listOf(FsEntry("周杰伦/new album/晴天.mp3", "晴天.mp3", false, 7, 0)), entries)
    }

    @Test
    fun externalEntitiesAreNotResolved() {
        val xml =
            """<?xml version="1.0"?>
            <!DOCTYPE m [<!ENTITY xxe SYSTEM "file:///etc/hosts">]>
            <D:multistatus xmlns:D="DAV:">${entry("/dav/%E9%9F%B3%E4%B9%90/&xxe;", length = 1)}</D:multistatus>"""
        server.enqueue(ok207(xml))

        val entries = fs().list("")

        assertTrue(entries.none { it.name.contains("localhost") })
    }

    @Test
    fun list404Throws() {
        server.enqueue(code(404))
        try {
            fs().list("missing")
            fail()
        } catch (e: FileNotFoundException) {
            assertTrue(e.message!!.contains("404"))
        }
    }

    @Test
    fun list200WithoutMultistatusThrows() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("<html/>")
                .build(),
        )
        try {
            fs().list("")
            fail()
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("WebDAV"))
        }
    }

    @Test
    fun basicAuthAfter401ThenPreemptive() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(401)
                .setHeader("WWW-Authenticate", "Basic realm=\"dav\"")
                .build(),
        )
        server.enqueue(ok207(multistatus()))
        server.enqueue(ok207(multistatus()))
        val fs = fs("user", "密码")

        fs.list("")
        fs.list("")

        assertNull(server.takeRequest().headers["Authorization"])
        val expected = Credentials.basic("user", "密码", Charsets.ISO_8859_1)
        assertEquals(expected, server.takeRequest().headers["Authorization"])
        // 第二次列目录直接带上凭据，不再多一次 401
        assertEquals(expected, server.takeRequest().headers["Authorization"])
        assertEquals(3, server.requestCount)
    }

    @Test
    fun digestAuthWithQop() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(401)
                .setHeader(
                    "WWW-Authenticate",
                    "Digest realm=\"testrealm@host.com\", qop=\"auth,auth-int\", nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", " +
                        "opaque=\"5ccc069c403ebaf9f0171e9517f40e41\"",
                ).build(),
        )
        server.enqueue(ok207(multistatus()))

        fs("Mufasa", "Circle Of Life").list("子目录")

        server.takeRequest()
        val request = server.takeRequest()
        val header = request.headers["Authorization"]!!
        assertTrue(header.startsWith("Digest "))
        val p = parseDigest(header)
        assertEquals("Mufasa", p["username"])
        assertEquals("testrealm@host.com", p["realm"])
        assertEquals("dcd98b7102dd2f0e8b11d0f600bfb0c093", p["nonce"])
        assertEquals("5ccc069c403ebaf9f0171e9517f40e41", p["opaque"])
        assertEquals("auth", p["qop"])
        assertEquals("00000001", p["nc"])
        assertEquals(request.target, p["uri"])
        val ha1 = md5("Mufasa:testrealm@host.com:Circle Of Life")
        val ha2 = md5("PROPFIND:${request.target}")
        assertEquals(md5("$ha1:${p["nonce"]}:${p["nc"]}:${p["cnonce"]}:auth:$ha2"), p["response"])
    }

    @Test
    fun digestAuthLegacyWithoutQop() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(401)
                .setHeader("WWW-Authenticate", "Digest realm=\"r\", nonce=\"n1\"")
                .build(),
        )
        server.enqueue(ok207(multistatus()))

        fs("u", "p").list("")

        server.takeRequest()
        val request = server.takeRequest()
        val p = parseDigest(request.headers["Authorization"]!!)
        assertFalse(p.containsKey("qop") || p.containsKey("nc") || p.containsKey("cnonce"))
        assertEquals(md5("${md5("u:r:p")}:n1:${md5("PROPFIND:${request.target}")}"), p["response"])
    }

    @Test
    fun digestResponseMatchesRfc2617Example() {
        val response =
            DigestAuth.response(
                algorithm = null,
                username = "Mufasa",
                password = "Circle Of Life",
                realm = "testrealm@host.com",
                nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
                method = "GET",
                uri = "/dir/index.html",
                qop = "auth",
                nc = "00000001",
                cnonce = "0a4f113b",
            )
        assertEquals("6629fae49393a05397450978507c4ef1", response)
    }

    @Test
    fun wrongPasswordDoesNotRetryForever() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse
                        .Builder()
                        .code(401)
                        .setHeader("WWW-Authenticate", "Basic realm=\"dav\"")
                        .build()
            }
        try {
            fs("user", "wrong").list("")
            fail()
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("401"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun noUsernameSkipsAuth() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(401)
                .setHeader("WWW-Authenticate", "Basic realm=\"dav\"")
                .build(),
        )
        try {
            fs().list("")
            fail()
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("401"))
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rangeRead206() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(206)
                .setHeader("Content-Range", "bytes 10-14/100")
                .body("abcde")
                .build(),
        )
        val source = fs().openRandomAccess("歌 手/a.mp3", 100)
        val buffer = ByteArray(8)

        val n = source.read(10, buffer, 2, 5)

        assertEquals(100, source.length)
        assertEquals(5, n)
        assertArrayEquals("\u0000\u0000abcde\u0000".toByteArray(), buffer)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("bytes=10-14", request.headers["Range"])
        assertEquals("/dav/%E9%9F%B3%E4%B9%90/%E6%AD%8C%20%E6%89%8B/a.mp3", request.target)
    }

    @Test
    fun rangeIgnoredFallsBackToSkip() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("0123456789abcdef")
                .build(),
        )
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("0123456789abcdef")
                .build(),
        )
        val source = fs().openRandomAccess("a.mp3", -1)
        val buffer = ByteArray(4)

        assertEquals(4, source.read(10, buffer, 0, 4))
        assertArrayEquals("abcd".toByteArray(), buffer)
        assertEquals(-1, source.read(16, buffer, 0, 4))
    }

    @Test
    fun rangeIgnoredAndEarly206CountSkippedPrefixBytesWithoutMisaligningOrDoubleCounting() {
        val prefixSize = 24 * 1024
        val payload =
            ByteArray(prefixSize + 16) { idx ->
                if (idx < prefixSize) ((idx * 31) and 0x7F).toByte() else "TARGET_PAYLOAD16"[idx - prefixSize].code.toByte()
            }
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body(okio.Buffer().write(payload))
                .build(),
        )
        // 早起点 206：返回 bytes 10-99/100，请求 position=30 需丢弃 20B 并读 8B
        val body206 = ByteArray(90) { i -> ('a'.code + ((10 + i) % 26)).toByte() }
        server.enqueue(
            MockResponse
                .Builder()
                .code(206)
                .setHeader("Content-Range", "bytes 10-99/100")
                .body(okio.Buffer().write(body206))
                .build(),
        )
        // skip 阶段提前到达 EOF
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("short")
                .build(),
        )

        val chunks = mutableListOf<Int>()
        val totalReported = AtomicInteger(0)
        val countedFs =
            WebDavFs(
                SourceConfig.WebDav(server.url("/dav/音乐/").toString(), null, null),
                onBytesRead = { n ->
                    chunks += n
                    totalReported.addAndGet(n)
                },
            )
        countedFs.use { webdav ->
            val src200 = webdav.openRandomAccess("big.mp3", payload.size.toLong())
            val target = ByteArray(16)
            assertEquals(16, src200.read(prefixSize.toLong(), target, 0, target.size))
            assertEquals("TARGET_PAYLOAD16", String(target))
            assertEquals(prefixSize + 16, totalReported.get())
            assertTrue("discard should happen in bounded <= 8KiB chunks", chunks.all { it <= 8 * 1024 })
            assertTrue("prefix bytes must be reported before final target slice completes", chunks.size >= 3)

            totalReported.set(0)
            val src206 = webdav.openRandomAccess("early206.mp3", 100L)
            val slice = ByteArray(8)
            assertEquals(8, src206.read(30L, slice, 0, slice.size))
            assertArrayEquals(body206.copyOfRange(20, 28), slice)
            assertEquals(20 + 8, totalReported.get())

            val shortBuf = ByteArray(4)
            assertEquals(-1, webdav.openRandomAccess("eof.mp3", 100L).read(50L, shortBuf, 0, shortBuf.size))
        }

        // 验证自定义 InputStream.read(byte[]) 返回 0 触发单字节兜底时同样计入消费且不错位、不重复计数
        val underlying = ByteArrayInputStream("0123456789HELLO!".toByteArray())
        val zeroFirstStream =
            object : InputStream() {
                private var forceZeroRead = true

                override fun read(): Int = underlying.read()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (forceZeroRead) {
                        forceZeroRead = false
                        return 0
                    }
                    return underlying.read(b, off, len)
                }
            }
        var fallbackBytes = 0
        val out = ByteArray(6)
        assertEquals(6, WebDavFs.readBody(zeroFirstStream, skip = 10L, buffer = out, offset = 0, length = 6) { fallbackBytes += it })
        assertEquals("HELLO!", String(out))
        assertEquals(16, fallbackBytes)
    }

    @Test
    fun range416ReturnsEof() {
        server.enqueue(code(416))
        val source = fs().openRandomAccess("a.mp3", 1000)

        assertEquals(-1, source.read(500, ByteArray(4), 0, 4))
    }

    @Test
    fun rangeReadErrorThrows() {
        server.enqueue(code(404))
        try {
            fs().openRandomAccess("a.mp3", 10).read(0, ByteArray(4), 0, 4)
            fail()
        } catch (e: FileNotFoundException) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun parseHttpDateHandlesInvalid() {
        assertEquals(784111777000, parseHttpDate("Sun, 06 Nov 1994 08:49:37 GMT"))
        assertEquals(0, parseHttpDate("not a date"))
    }

    private fun parseDigest(header: String): Map<String, String> =
        Regex("""(\w+)=(?:"([^"]*)"|([^,\s]+))""")
            .findAll(header.removePrefix("Digest "))
            .associate { it.groupValues[1] to it.groupValues[2].ifEmpty { it.groupValues[3] } }

    private fun md5(text: String): String =
        MessageDigest
            .getInstance("MD5")
            .digest(text.toByteArray())
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
