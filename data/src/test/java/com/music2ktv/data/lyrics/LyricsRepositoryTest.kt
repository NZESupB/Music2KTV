package com.music2ktv.data.lyrics

import com.music2ktv.data.db.LyricsDao
import com.music2ktv.data.db.LyricsEntity
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.settings.SettingsState
import com.music2ktv.data.source.FsEntry
import com.music2ktv.data.source.SourceFs
import com.music2ktv.engine.io.ByteArraySource
import com.music2ktv.engine.io.RandomAccessSource
import com.music2ktv.engine.ktv.PlainLyricPagingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

class LyricsRepositoryTest {
    private class OversizedCacheRowException : RuntimeException("Simulated SQLiteBlobTooBigException")

    private class FakeLyricsDao : LyricsDao {
        val rows = LinkedHashMap<Long, LyricsEntity>()
        val deletedIds = mutableListOf<Long>()
        var failNextGetWith: Throwable? = null
        var preservedOffsetOnFail: Long? = null

        override suspend fun get(id: Long): LyricsEntity? {
            failNextGetWith?.let { err ->
                failNextGetWith = null
                throw err
            }
            return rows[id]
        }

        override suspend fun getOffset(id: Long): Long? = rows[id]?.offsetMs ?: preservedOffsetOnFail

        override suspend fun save(entity: LyricsEntity) {
            rows[entity.songId] = entity
        }

        override suspend fun delete(id: Long) {
            deletedIds += id
            rows.remove(id)
        }

        override suspend fun offset(
            id: Long,
            offset: Long,
        ) {
            rows[id]?.let { rows[id] = it.copy(offsetMs = offset) }
        }

        override suspend fun select(
            id: Long,
            selected: Int,
        ) {
            rows[id]?.let { rows[id] = it.copy(selected = selected) }
        }
    }

    private class MemoryTagFs(
        private val files: Map<String, ByteArray>,
    ) : SourceFs {
        override fun list(path: String): List<FsEntry> = emptyList()

        override fun openRandomAccess(
            path: String,
            size: Long,
        ): RandomAccessSource = ByteArraySource(files.getValue(path))

        override fun close() = Unit
    }

    @Test
    fun oversizedEncodedLyricsSkipCacheAndRecoverWithoutMutatingOriginal() =
        runBlocking {
            val hugePlainLyrics = (1..20_000).joinToString("\n") { "第${it}行 纵使超过五十万字节也要完整保留原始歌词文本" }
            val mp3Bytes = mp3WithId3Uslt(hugePlainLyrics)
            val song = testSong(id = 42L, path = "huge.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            // 先预置一条旧缓存行，验证超限新结果会清理旧行而不会残留过期或超限数据。
            dao.save(LyricsEntity(song.id, "old:1", "{}", 0, 0L, 1_000L))
            val warnings = CopyOnWriteArrayList<String>()
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val server = MockWebServer()
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val repo =
                    LyricsRepository(
                        scope = scope,
                        songFlow = currentSong,
                        currentSong = { currentSong.value },
                        openTagFs = { MemoryTagFs(mapOf("huge.mp3" to mp3Bytes)) },
                        dao = dao,
                        currentSettings = {
                            SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet())
                        },
                        online =
                            OnlineLyrics(
                                OkHttpClient(),
                                netease = server.url("/").toString(),
                                qq = server.url("/").toString(),
                                lrclib = server.url("/").toString(),
                            ),
                        isBlobTooBig = { it is OversizedCacheRowException },
                        warnLog = { tag, msg -> warnings += "$tag:$msg" },
                    )
                currentSong.value = song
                val settled =
                    withTimeout(5_000) {
                        repo.state.first { it.songId == song.id && !it.loading }
                    }
                assertEquals(1, settled.documents.size)
                assertEquals(20_000, settled.lyrics.lines.size)
                assertNull(dao.rows[song.id])
                assertTrue(song.id in dao.deletedIds)
                assertTrue(warnings.any { "cache skipped" in it })
            } finally {
                scope.cancel()
                server.close()
            }
        }

    @Test
    fun cursorWindowOversizedCacheRowRecoversPreservingOffsetAndReResolves() =
        runBlocking {
            val server = MockWebServer()
            server.enqueue(
                MockResponse
                    .Builder()
                    .body("""{"id":"101","trackName":"Twin","artistName":"Singer","duration":180}""")
                    .build(),
            )
            server.enqueue(
                MockResponse
                    .Builder()
                    .body("""{"syncedLyrics":"[00:01.00]Recovered line","plainLyrics":""}""")
                    .build(),
            )
            server.start()
            val song = testSong(id = 7L, path = "normal.mp3", size = 1234L, hasLyrics = false)
            val dao =
                FakeLyricsDao().apply {
                    failNextGetWith = OversizedCacheRowException()
                    preservedOffsetOnFail = 1_500L
                }
            val warnings = CopyOnWriteArrayList<String>()
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val repo =
                    LyricsRepository(
                        scope = scope,
                        songFlow = currentSong,
                        currentSong = { currentSong.value },
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        dao = dao,
                        currentSettings = {
                            SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib"))
                        },
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                        isBlobTooBig = { it is OversizedCacheRowException },
                        warnLog = { tag, msg -> warnings += "$tag:$msg" },
                    )
                currentSong.value = song
                val settled =
                    withTimeout(5_000) {
                        repo.state.first { it.songId == song.id && !it.loading }
                    }
                assertEquals(listOf("Recovered line"), settled.lyrics.lines.map { it.text })
                assertEquals(1_500L, settled.offsetMs)
                assertTrue(song.id in dao.deletedIds)
                assertTrue(dao.rows[song.id] != null)
                assertTrue(warnings.any { "CursorWindow" in it })
            } finally {
                scope.cancel()
                server.close()
            }
        }

    @Test
    fun unexpectedRuntimeExceptionOnCacheReadIsNotSwallowed() =
        runBlocking {
            val song = testSong(id = 9L, path = "err.mp3", size = 100L, hasLyrics = false)
            val dao =
                FakeLyricsDao().apply {
                    failNextGetWith = IllegalStateException("database disk malformed")
                }
            val caught = CompletableDeferred<Throwable>()
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val scope =
                CoroutineScope(
                    SupervisorJob() + Dispatchers.IO +
                        CoroutineExceptionHandler { _, throwable ->
                            if (throwable !is CancellationException) {
                                caught.complete(throwable)
                            }
                        },
                )
            try {
                LyricsRepository(
                    scope = scope,
                    songFlow = currentSong,
                    currentSong = { currentSong.value },
                    openTagFs = { MemoryTagFs(emptyMap()) },
                    dao = dao,
                    currentSettings = {
                        SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet())
                    },
                    online = OnlineLyrics(OkHttpClient()),
                    isBlobTooBig = { it is OversizedCacheRowException },
                    warnLog = { _, _ -> },
                )
                currentSong.value = song
                val err = withTimeout(5_000) { caught.await() }
                assertTrue(err is IllegalStateException)
                assertEquals("database disk malformed", err.message)
                assertTrue(dao.deletedIds.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun nextCandidateBetweenEqualPageCountPlainCandidatesResetsPagingCleanly() =
        runBlocking {
            val server = MockWebServer()
            val candidate1Plain = "A1\nA2\nA3\nA4\nA5"
            val candidate2Plain = "B1\nB2\nB3\nB4\nB5"
            // 首次解析（all = false）：搜索后只抓取第 1 个候选
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """[
                        {"id":"201","trackName":"Twin","artistName":"","duration":180},
                        {"id":"202","trackName":"Twin","artistName":"","duration":180}
                        ]""",
                    ).build(),
            )
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"A1\nA2\nA3\nA4\nA5"}""").build())
            // 点击「换一个歌词」（all = true）：拉取全部候选并切换到第 2 个
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """[
                        {"id":"201","trackName":"Twin","artistName":"","duration":180},
                        {"id":"202","trackName":"Twin","artistName":"","duration":180}
                        ]""",
                    ).build(),
            )
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"A1\nA2\nA3\nA4\nA5"}""").build())
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"B1\nB2\nB3\nB4\nB5"}""").build())
            server.start()

            val song = testSong(id = 12L, path = "twin.mp3", size = 500L, hasLyrics = false, artist = null)
            val dao = FakeLyricsDao()
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val repo =
                    LyricsRepository(
                        scope = scope,
                        songFlow = currentSong,
                        currentSong = { currentSong.value },
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        dao = dao,
                        currentSettings = {
                            SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib"))
                        },
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                        isBlobTooBig = { it is OversizedCacheRowException },
                        warnLog = { _, _ -> },
                    )
                currentSong.value = song
                val first =
                    withTimeout(5_000) {
                        repo.state.first { it.songId == song.id && !it.loading }
                    }
                assertEquals(listOf("A1", "A2", "A3", "A4", "A5"), first.lyrics.lines.map { it.text })

                var paging =
                    PlainLyricPagingState()
                        .syncSource(song.id, first.selected, first.lyrics)
                        .updatePageCount(5)
                        .step(3)
                assertEquals(3, paging.pageIndex)
                assertEquals(4, paging.shownPageNumber)

                repo.nextCandidate()
                val second =
                    withTimeout(5_000) {
                        repo.state.first { it.songId == song.id && !it.loading && it.documents.size == 2 }
                    }
                assertEquals(1, second.selected)
                assertEquals(candidate2Plain.lines(), second.lyrics.lines.map { it.text })

                paging =
                    paging
                        .syncSource(song.id, second.selected, second.lyrics)
                        .updatePageCount(5)
                assertEquals(0, paging.pageIndex)
                assertEquals(5, paging.pageCount)
                assertEquals(1, paging.shownPageNumber)

                // 继续在已缓存的 2 个候选之间切回第 0 个（总页数仍为 5），同样应回到第 1/5 页
                paging = paging.step(2)
                assertEquals(2, paging.pageIndex)
                repo.nextCandidate()
                val cycledBack =
                    withTimeout(5_000) {
                        repo.state.first { it.songId == song.id && !it.loading && it.selected == 0 }
                    }
                assertEquals(candidate1Plain.lines(), cycledBack.lyrics.lines.map { it.text })
                paging =
                    paging
                        .syncSource(song.id, cycledBack.selected, cycledBack.lyrics)
                        .updatePageCount(5)
                assertEquals(0, paging.pageIndex)
                assertEquals(5, paging.pageCount)
                assertEquals(1, paging.shownPageNumber)
            } finally {
                scope.cancel()
                server.close()
            }
        }

    @Test
    fun utf8ExceedsLimitHandlesAsciiMultiByteAndSurrogateBoundaries() {
        assertFalse(utf8ExceedsLimit("a".repeat(100), 100))
        assertTrue(utf8ExceedsLimit("a".repeat(101), 100))

        // 3 字节中文字符："歌" x 33 = 99 字节，"歌" x 34 = 102 字节
        assertFalse(utf8ExceedsLimit("歌".repeat(33), 99))
        assertTrue(utf8ExceedsLimit("歌".repeat(34), 101))
        assertFalse(utf8ExceedsLimit("歌".repeat(34), 102))

        // 4 字节代理对："🎵" (\uD83C\uDFB5) x 25 = 100 字节 (50 个 UTF-16 char)
        val note = "\uD83C\uDFB5"
        assertFalse(utf8ExceedsLimit(note.repeat(25), 100))
        assertTrue(utf8ExceedsLimit(note.repeat(26), 103))
        assertFalse(utf8ExceedsLimit(note.repeat(26), 104))
    }

    private fun testSong(
        id: Long,
        path: String,
        size: Long,
        hasLyrics: Boolean,
        artist: String? = "Singer",
    ) = SongEntity(
        id = id,
        sourceId = 1L,
        path = path,
        size = size,
        modifiedMs = 1_700_000_000_000L,
        title = "Twin",
        artist = artist,
        album = null,
        durationMs = 180_000L,
        format = "MP3",
        titleInitials = "T",
        artistInitials = if (artist != null) "S" else "",
        hasLyrics = hasLyrics,
        coverOffset = null,
        coverLength = null,
        coverMime = null,
        addedAt = 1_700_000_000_000L,
    )

    private fun mp3WithId3Uslt(lyrics: String): ByteArray {
        val usltBody =
            ByteArrayOutputStream()
                .apply {
                    write(3) // UTF-8
                    write("chi".toByteArray(Charsets.ISO_8859_1))
                    write(0) // 空描述结束符
                    write(lyrics.toByteArray(Charsets.UTF_8))
                }.toByteArray()
        val frame =
            ByteArrayOutputStream()
                .apply {
                    write("USLT".toByteArray(Charsets.ISO_8859_1))
                    write(synchsafe(usltBody.size))
                    write(byteArrayOf(0, 0))
                    write(usltBody)
                }.toByteArray()
        val padding = 64
        val tagSize = frame.size + padding
        return ByteArrayOutputStream()
            .apply {
                write("ID3".toByteArray(Charsets.ISO_8859_1))
                write(byteArrayOf(4, 0, 0))
                write(synchsafe(tagSize))
                write(frame)
                write(ByteArray(padding))
            }.toByteArray()
    }

    private fun synchsafe(value: Int): ByteArray =
        byteArrayOf(
            (value shr 21 and 0x7F).toByte(),
            (value shr 14 and 0x7F).toByte(),
            (value shr 7 and 0x7F).toByte(),
            (value and 0x7F).toByte(),
        )
}
