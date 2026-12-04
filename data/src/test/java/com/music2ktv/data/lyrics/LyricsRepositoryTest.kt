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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LyricsRepositoryTest {
    private class OversizedCacheRowException : RuntimeException("Simulated SQLiteBlobTooBigException")

    private class FakeLyricsDao : LyricsDao {
        private val lock = Any()
        private val rowsMap = LinkedHashMap<Long, LyricsEntity>()
        val clearedIds = CopyOnWriteArrayList<Long>()
        val savedEntities = CopyOnWriteArrayList<LyricsEntity>()
        var failNextGetWith: Throwable? = null

        fun row(id: Long): LyricsEntity? = synchronized(lock) { rowsMap[id] }

        override suspend fun get(id: Long): LyricsEntity? {
            failNextGetWith?.let { err ->
                failNextGetWith = null
                throw err
            }
            val row = row(id)
            if (row?.documents == POISONED_BLOB_SENTINEL) {
                throw OversizedCacheRowException()
            }
            return row
        }

        override suspend fun getOffset(id: Long): Long? = row(id)?.offsetMs

        override suspend fun save(entity: LyricsEntity) {
            savedEntities += entity
            synchronized(lock) { rowsMap[entity.songId] = entity }
        }

        override suspend fun clearDocuments(id: Long) {
            clearedIds += id
            synchronized(lock) {
                rowsMap[id]?.let {
                    rowsMap[id] = it.copy(fingerprint = "", documents = "", selected = 0, updatedAt = 0L)
                }
            }
        }

        override suspend fun offset(
            id: Long,
            offset: Long,
        ) {
            synchronized(lock) {
                rowsMap[id]?.let { rowsMap[id] = it.copy(offsetMs = offset) }
            }
        }

        override suspend fun select(
            id: Long,
            selected: Int,
        ) {
            synchronized(lock) {
                rowsMap[id]?.let { rowsMap[id] = it.copy(selected = selected) }
            }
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
    fun oversizedLyricsKeepPlaceholderPersistOffsetAcrossRefreshAndRepositoryRebuild() =
        runBlocking {
            val hugePlainLyrics = (1..20_000).joinToString("\n") { "第${it}行 纵使超过五十万字节也要完整保留原始歌词文本" }
            val mp3Bytes = mp3WithId3Uslt(hugePlainLyrics)
            val hugeSong = testSong(id = 42L, path = "huge.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val otherSong = testSong(id = 43L, path = "other.mp3", size = 100L, hasLyrics = false)
            val dao = FakeLyricsDao()
            // 先预置一条旧缓存行，验证超限新结果会写入有界占位行而不是写入超大 JSON。
            dao.save(LyricsEntity(hugeSong.id, "old:1", "{}", 0, 0L, 1_000L))
            val warnings = CopyOnWriteArrayList<String>()
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val fsReads = AtomicInteger(0)
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var scope2: CoroutineScope? = null
            try {
                val repo1 =
                    createRepo(
                        scope = scope1,
                        songFlow = currentSong,
                        dao = dao,
                        openTagFs = {
                            fsReads.incrementAndGet()
                            MemoryTagFs(mapOf("huge.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                        warnLog = { tag, msg -> warnings += "$tag:$msg" },
                    )
                currentSong.value = hugeSong
                val first =
                    withTimeout(5_000) {
                        repo1.state.first { it.songId == hugeSong.id && !it.loading }
                    }
                assertEquals(1, first.documents.size)
                assertEquals(20_000, first.lyrics.lines.size)
                assertEquals(hugePlainLyrics.lines(), first.lyrics.lines.map { it.text })
                assertTrue(warnings.any { "cache skipped" in it })

                // 验证占位行存在且未写入超大 JSON，也不是有效无歌词缓存 "[]"
                val placeholder = dao.row(hugeSong.id)
                assertNotNull(placeholder)
                assertEquals("", placeholder?.documents)
                assertEquals("", placeholder?.fingerprint)
                assertEquals(0L, placeholder?.updatedAt)
                assertTrue(dao.savedEntities.none { utf8ExceedsLimit(it.documents, LyricsRepository.MAX_CACHE_JSON_BYTES) })

                // 调节偏移并立即 refresh，验证新偏移落库且 refresh 会重读完整原歌词并保持偏移
                repo1.offsetBy(700L)
                assertEquals(700L, repo1.state.value.offsetMs)
                repo1.refresh()
                val refreshed =
                    withTimeout(5_000) {
                        repo1.state.first { it.songId == hugeSong.id && !it.loading && fsReads.get() >= 2 }
                    }
                assertEquals(20_000, refreshed.lyrics.lines.size)
                assertEquals(700L, refreshed.offsetMs)
                assertEquals(700L, dao.row(hugeSong.id)?.offsetMs)

                // 继续修改偏移 -> 切到其他歌再切回 -> 应仍重读原文且保持新偏移 500ms
                repo1.offsetBy(-200L)
                awaitCondition { dao.row(hugeSong.id)?.offsetMs == 500L }
                currentSong.value = otherSong
                withTimeout(5_000) { repo1.state.first { it.songId == otherSong.id && !it.loading } }
                currentSong.value = hugeSong
                val reloaded =
                    withTimeout(5_000) {
                        repo1.state.first { it.songId == hugeSong.id && !it.loading && fsReads.get() >= 3 }
                    }
                assertEquals(20_000, reloaded.lyrics.lines.size)
                assertEquals(500L, reloaded.offsetMs)
            } finally {
                scope1.cancel()
            }

            // 模拟应用重启后重建 Repository，仍应从占位行保留 500ms 并重新解析原始超大歌词
            try {
                val restartSong = MutableStateFlow<SongEntity?>(hugeSong)
                scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repo2 =
                    createRepo(
                        scope = scope2,
                        songFlow = restartSong,
                        dao = dao,
                        openTagFs = {
                            fsReads.incrementAndGet()
                            MemoryTagFs(mapOf("huge.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val restarted =
                    withTimeout(5_000) {
                        repo2.state.first { it.songId == hugeSong.id && !it.loading }
                    }
                assertEquals(20_000, restarted.lyrics.lines.size)
                assertEquals(500L, restarted.offsetMs)
                assertTrue(fsReads.get() >= 4)
            } finally {
                scope2?.cancel()
            }
        }

    @Test
    fun cursorWindowRecoveryPreservesNonZeroOffsetThroughCancelFailureAndReload() =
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

            val song = testSong(id = 7L, path = "normal.mp3", size = 1234L, hasLyrics = true)
            val dao =
                FakeLyricsDao().apply {
                    save(
                        LyricsEntity(
                            songId = song.id,
                            fingerprint = "${song.size}:${song.modifiedMs}",
                            documents = POISONED_BLOB_SENTINEL,
                            selected = 1,
                            offsetMs = 1_500L,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
            val warnings = CopyOnWriteArrayList<String>()
            val tagReadEntered = CompletableDeferred<Unit>()
            val blockTagRead = CompletableDeferred<Unit>()
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var failScope: CoroutineScope? = null
            var reloadScope: CoroutineScope? = null
            try {
                // 1) 中毒巨大行恢复时，在 readCachedSafely clearDocuments 后、save 前被取消，仍必须保留 1500ms 偏移
                createRepo(
                    scope = cancelScope,
                    songFlow = currentSong,
                    dao = dao,
                    openTagFs = {
                        tagReadEntered.complete(Unit)
                        blockTagRead.await()
                        MemoryTagFs(emptyMap())
                    },
                    settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    warnLog = { tag, msg -> warnings += "$tag:$msg" },
                )
                currentSong.value = song
                withTimeout(5_000) { tagReadEntered.await() }
                currentSong.value = null
                assertTrue(song.id in dao.clearedIds)
                assertEquals("", dao.row(song.id)?.documents)
                assertEquals(1_500L, dao.row(song.id)?.offsetMs)
                assertTrue(warnings.any { "CursorWindow" in it })
            } finally {
                cancelScope.cancel()
            }

            try {
                // 2) 解析抛出未捕获异常失败时，原有偏移仍留在库中
                val caught = CompletableDeferred<Throwable>()
                val failFlow = MutableStateFlow<SongEntity?>(song)
                failScope =
                    CoroutineScope(
                        SupervisorJob() + Dispatchers.IO +
                            CoroutineExceptionHandler { _, throwable ->
                                if (throwable !is CancellationException) caught.complete(throwable)
                            },
                    )
                createRepo(
                    scope = failScope,
                    songFlow = failFlow,
                    dao = dao,
                    openTagFs = { throw IllegalStateException("tag read crash") },
                    settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                )
                val err = withTimeout(5_000) { caught.await() }
                assertEquals("tag read crash", err.message)
                assertEquals(1_500L, dao.row(song.id)?.offsetMs)
            } finally {
                failScope?.cancel()
            }

            try {
                // 3) 恢复后下次正常加载完成并在后续重构 Repository 后仍保留 1500ms 偏移
                val reloadFlow = MutableStateFlow<SongEntity?>(song.copy(hasLyrics = false))
                reloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repo3 =
                    createRepo(
                        scope = reloadScope,
                        songFlow = reloadFlow,
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                    )
                val settled =
                    withTimeout(5_000) {
                        repo3.state.first { it.songId == song.id && !it.loading }
                    }
                assertEquals(listOf("Recovered line"), settled.lyrics.lines.map { it.text })
                assertEquals(1_500L, settled.offsetMs)
                assertEquals(1_500L, dao.row(song.id)?.offsetMs)
            } finally {
                reloadScope?.cancel()
                server.close()
            }
        }

    @Test
    fun placeholderRecoversToNormalCacheWhenSmallLyricsArriveAndNegativeEmptyCacheStillWorks() =
        runBlocking {
            val hugeLyrics = (1..20_000).joinToString("\n") { "第${it}行 超长文本占位前置样本内容填充" }
            val hugeBytes = mp3WithId3Uslt(hugeLyrics)
            val smallLyrics = "第一行正常短歌词\n第二行正常短歌词"
            val smallBytes = mp3WithId3Uslt(smallLyrics)
            val songId = 77L
            val hugeSong = testSong(id = songId, path = "track.mp3", size = hugeBytes.size.toLong(), hasLyrics = true)
            val smallSong = testSong(id = songId, path = "track.mp3", size = smallBytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val files = mutableMapOf("track.mp3" to hugeBytes)
            val flow = MutableStateFlow<SongEntity?>(hugeSong)
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var scope2: CoroutineScope? = null
            var scope3: CoroutineScope? = null
            try {
                val repo1 =
                    createRepo(
                        scope = scope1,
                        songFlow = flow,
                        dao = dao,
                        openTagFs = { MemoryTagFs(files) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { repo1.state.first { it.songId == songId && !it.loading } }
                repo1.offsetBy(650L)

                // 文件变小为正常短歌词，应写回完整可命中缓存并保留 650ms 偏移
                files["track.mp3"] = smallBytes
                flow.value = smallSong
                val smallLoaded =
                    withTimeout(5_000) {
                        repo1.state.first {
                            it.songId == songId && !it.loading && it.lyrics.lines.size == 2
                        }
                    }
                assertEquals(smallLyrics.lines(), smallLoaded.lyrics.lines.map { it.text })
                assertEquals(650L, smallLoaded.offsetMs)
                val cachedRow = dao.row(songId)
                assertNotNull(cachedRow)
                assertTrue(cachedRow!!.documents.startsWith("["))
                assertEquals("${smallSong.size}:${smallSong.modifiedMs}", cachedRow.fingerprint)
                assertTrue(cachedRow.updatedAt > 0L)
            } finally {
                scope1.cancel()
            }

            try {
                // 验证已恢复为正常小缓存：不再读取文件系统，直接命中 Room 缓存并保留偏移
                scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repo2 =
                    createRepo(
                        scope = scope2,
                        songFlow = MutableStateFlow(smallSong),
                        dao = dao,
                        openTagFs = { throw AssertionError("Small cache hit should not re-open source") },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val cacheHit = withTimeout(5_000) { repo2.state.first { it.songId == songId && !it.loading } }
                assertEquals(smallLyrics.lines(), cacheHit.lyrics.lines.map { it.text })
                assertEquals(650L, cacheHit.offsetMs)
            } finally {
                scope2?.cancel()
            }

            try {
                // 额外确认：真实无歌词歌曲写入 "[]" 且保留原有 24h 负缓存与偏移持久化行为
                val emptySong = testSong(id = 88L, path = "instrumental.mp3", size = 50L, hasLyrics = false)
                scope3 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repo3 =
                    createRepo(
                        scope = scope3,
                        songFlow = MutableStateFlow(emptySong),
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val emptyFirst = withTimeout(5_000) { repo3.state.first { it.songId == 88L && !it.loading } }
                assertTrue(emptyFirst.lyrics.lines.isEmpty())
                assertEquals("[]", dao.row(88L)?.documents)
                repo3.offsetBy(350L)
                awaitCondition { dao.row(88L)?.offsetMs == 350L }

                val repo3Reload =
                    createRepo(
                        scope = scope3,
                        songFlow = MutableStateFlow(emptySong),
                        dao = dao,
                        openTagFs = { throw AssertionError("Negative cache [] should not re-read source") },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val emptyHit = withTimeout(5_000) { repo3Reload.state.first { it.songId == 88L && !it.loading } }
                assertTrue(emptyHit.lyrics.lines.isEmpty())
                assertEquals(350L, emptyHit.offsetMs)
            } finally {
                scope3?.cancel()
            }
        }

    @Test
    fun nextCandidateSelectedPersistsOnNormalCacheAndUpdatesInMemoryPlaceholderWithoutBlockingOffset() =
        runBlocking {
            val server = MockWebServer()
            // 1) 正常小歌词双候选：首次解析(all=false) + nextCandidate(all=true) 后 selected=1 落库并跨重建恢复
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """[
                        {"id":"301","trackName":"Twin","artistName":"","duration":180},
                        {"id":"302","trackName":"Twin","artistName":"","duration":180}
                        ]""",
                    ).build(),
            )
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"Small1"}""").build())
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """[
                        {"id":"301","trackName":"Twin","artistName":"","duration":180},
                        {"id":"302","trackName":"Twin","artistName":"","duration":180}
                        ]""",
                    ).build(),
            )
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"Small1"}""").build())
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"Small2"}""").build())
            // 2) 超大双候选（单个 360KB，合计 > 512KB）：首次加载后，nextCandidate 拉取双候选触发占位行并支持 offsetBy
            val bigLine1 = "甲".repeat(120_000)
            val bigLine2 = "乙".repeat(120_000)
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """[
                        {"id":"401","trackName":"Twin","artistName":"","duration":180},
                        {"id":"402","trackName":"Twin","artistName":"","duration":180}
                        ]""",
                    ).build(),
            )
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"$bigLine1"}""").build())
            server.enqueue(
                MockResponse
                    .Builder()
                    .body(
                        """[
                        {"id":"401","trackName":"Twin","artistName":"","duration":180},
                        {"id":"402","trackName":"Twin","artistName":"","duration":180}
                        ]""",
                    ).build(),
            )
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"$bigLine1"}""").build())
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"$bigLine2"}""").build())
            server.start()

            val dao = FakeLyricsDao()
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var scope2: CoroutineScope? = null
            try {
                val smallSong = testSong(id = 91L, path = "small2.mp3", size = 100L, hasLyrics = false, artist = null)
                val repoSmall =
                    createRepo(
                        scope = scope1,
                        songFlow = MutableStateFlow(smallSong),
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                    )
                withTimeout(5_000) { repoSmall.state.first { it.songId == 91L && !it.loading } }
                // 触发全量抓取切换至第 2 个候选 (selected=1)
                repoSmall.nextCandidate()
                val smallAll =
                    withTimeout(5_000) {
                        repoSmall.state.first { it.songId == 91L && !it.loading && it.documents.size == 2 }
                    }
                assertEquals(1, smallAll.selected)
                assertEquals(1, dao.row(91L)?.selected)
                // 再切回第 0 个，验证 dao.select 更新生效并能跨重建保持
                repoSmall.nextCandidate()
                withTimeout(5_000) { repoSmall.state.first { it.songId == 91L && it.selected == 0 } }
                // 再切回第 1 个并等待写库完成后重建
                repoSmall.nextCandidate()
                withTimeout(5_000) { repoSmall.state.first { it.songId == 91L && it.selected == 1 } }
                awaitCondition { dao.row(91L)?.selected == 1 }

                scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repoSmallReload =
                    createRepo(
                        scope = scope2,
                        songFlow = MutableStateFlow(smallSong),
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                    )
                val restored =
                    withTimeout(5_000) {
                        repoSmallReload.state.first { it.songId == 91L && !it.loading }
                    }
                assertEquals(1, restored.selected)
                assertEquals(listOf("Small2"), restored.lyrics.lines.map { it.text })

                // 验证超大双候选：nextCandidate(all=true) -> 占位行 selected=1 -> offsetBy(250) 不破坏 selected
                val bigSong = testSong(id = 92L, path = "big2.mp3", size = 200L, hasLyrics = false, artist = null)
                val repoBig =
                    createRepo(
                        scope = scope1,
                        songFlow = MutableStateFlow(bigSong),
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                    )
                withTimeout(5_000) { repoBig.state.first { it.songId == 92L && !it.loading } }
                repoBig.nextCandidate()
                val bigAll =
                    withTimeout(5_000) {
                        repoBig.state.first { it.songId == 92L && !it.loading && it.documents.size == 2 }
                    }
                assertEquals(1, bigAll.selected)
                assertEquals("", dao.row(92L)?.documents)
                assertEquals(1, dao.row(92L)?.selected)
                repoBig.offsetBy(250L)
                repoBig.nextCandidate()
                val cycled = withTimeout(5_000) { repoBig.state.first { it.songId == 92L && it.selected == 0 } }
                assertEquals(listOf(bigLine1), cycled.lyrics.lines.map { it.text })
                awaitCondition { dao.row(92L)?.offsetMs == 250L && dao.row(92L)?.selected == 0 }

                // 超大候选省略落盘后重载时，offset=250ms 保留，selected 回落为首条合法索引 0
                server.enqueue(
                    MockResponse
                        .Builder()
                        .body(
                            """[
                            {"id":"401","trackName":"Twin","artistName":"","duration":180},
                            {"id":"402","trackName":"Twin","artistName":"","duration":180}
                            ]""",
                        ).build(),
                )
                server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"$bigLine1"}""").build())
                val bigReload =
                    createRepo(
                        scope = scope2,
                        songFlow = MutableStateFlow(bigSong),
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                    )
                val bigRestored = withTimeout(5_000) { bigReload.state.first { it.songId == 92L && !it.loading } }
                assertEquals(250L, bigRestored.offsetMs)
                assertEquals(0, bigRestored.selected)
                assertEquals(listOf(bigLine1), bigRestored.lyrics.lines.map { it.text })
            } finally {
                scope2?.cancel()
                scope1.cancel()
                server.close()
            }
        }

    @Test
    fun existingPlaceholderOffsetSurvivesCancelledOrFailedRefresh() =
        runBlocking {
            val song = testSong(id = 95L, path = "placeholder.mp3", size = 123L, hasLyrics = true)
            val dao = FakeLyricsDao()
            dao.save(
                LyricsEntity(
                    songId = song.id,
                    fingerprint = "",
                    documents = "",
                    selected = 0,
                    offsetMs = 700L,
                    updatedAt = 0L,
                ),
            )
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val readEntered = CompletableDeferred<Unit>()
            val holdRead = CompletableDeferred<Unit>()
            val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var failScope: CoroutineScope? = null
            try {
                createRepo(
                    scope = cancelScope,
                    songFlow = currentSong,
                    dao = dao,
                    openTagFs = {
                        readEntered.complete(Unit)
                        holdRead.await()
                        MemoryTagFs(emptyMap())
                    },
                    settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                )
                currentSong.value = song
                withTimeout(5_000) { readEntered.await() }
                currentSong.value = null
                assertEquals(700L, dao.row(song.id)?.offsetMs)
                assertEquals("", dao.row(song.id)?.documents)
            } finally {
                cancelScope.cancel()
            }

            try {
                val caught = CompletableDeferred<Throwable>()
                failScope =
                    CoroutineScope(
                        SupervisorJob() + Dispatchers.IO +
                            CoroutineExceptionHandler { _, throwable ->
                                if (throwable !is CancellationException) caught.complete(throwable)
                            },
                    )
                createRepo(
                    scope = failScope,
                    songFlow = MutableStateFlow(song),
                    dao = dao,
                    openTagFs = { throw IllegalStateException("network or fs boom") },
                    settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                )
                val err = withTimeout(5_000) { caught.await() }
                assertEquals("network or fs boom", err.message)
                assertEquals(700L, dao.row(song.id)?.offsetMs)
                assertEquals("", dao.row(song.id)?.documents)
            } finally {
                failScope?.cancel()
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
                createRepo(
                    scope = scope,
                    songFlow = currentSong,
                    dao = dao,
                    openTagFs = { MemoryTagFs(emptyMap()) },
                    settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                )
                currentSong.value = song
                val err = withTimeout(5_000) { caught.await() }
                assertTrue(err is IllegalStateException)
                assertEquals("database disk malformed", err.message)
                assertTrue(dao.clearedIds.isEmpty())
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
                    createRepo(
                        scope = scope,
                        songFlow = currentSong,
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                        online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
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

        assertFalse(utf8ExceedsLimit("歌".repeat(33), 99))
        assertTrue(utf8ExceedsLimit("歌".repeat(34), 101))
        assertFalse(utf8ExceedsLimit("歌".repeat(34), 102))

        val note = "\uD83C\uDFB5"
        assertFalse(utf8ExceedsLimit(note.repeat(25), 100))
        assertTrue(utf8ExceedsLimit(note.repeat(26), 103))
        assertFalse(utf8ExceedsLimit(note.repeat(26), 104))
    }

    @Test
    fun refreshCommitPreservesConcurrentOffsetAndQueuedLoadingAdjustmentsWithoutClobbering(): Unit =
        runBlocking {
            val mp3Bytes = mp3WithId3Uslt("第一行歌词\n第二行歌词")
            val song = testSong(id = 301L, path = "race.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val song2 = testSong(id = 302L, path = "next.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val refreshEnteredFs = CompletableDeferred<Unit>()
            val releaseRefreshFs = CompletableDeferred<Unit>()
            val gateNextRefresh = AtomicBoolean(false)
            val currentSong = MutableStateFlow<SongEntity?>(song)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var scope2: CoroutineScope? = null
            try {
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = currentSong,
                        dao = dao,
                        openTagFs = {
                            if (gateNextRefresh.getAndSet(false)) {
                                refreshEnteredFs.complete(Unit)
                                releaseRefreshFs.await()
                            }
                            MemoryTagFs(mapOf("race.mp3" to mp3Bytes, "next.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading } }
                repo.offsetBy(700L)
                awaitCondition { dao.row(song.id)?.offsetMs == 700L }

                // 精确交错 1：同曲 700ms -> 紧接发起 refresh() 并立即调用 offsetBy(+100) 不等待加载切换 -> 收尾须保留 800ms
                val refreshStage = AtomicInteger(0)
                val fsEntered1 = CompletableDeferred<Unit>()
                val fsRelease1 = CompletableDeferred<Unit>()
                val fsEntered2 = CompletableDeferred<Unit>()
                val fsRelease2 = CompletableDeferred<Unit>()
                val repoGated =
                    createRepo(
                        scope = scope,
                        songFlow = currentSong,
                        dao = dao,
                        openTagFs = { s ->
                            when (refreshStage.getAndSet(0)) {
                                1 -> {
                                    fsEntered1.complete(Unit)
                                    fsRelease1.await()
                                }
                                2 -> {
                                    fsEntered2.complete(Unit)
                                    fsRelease2.await()
                                }
                            }
                            MemoryTagFs(mapOf("race.mp3" to mp3Bytes, "next.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { repoGated.state.first { it.songId == song.id && !it.loading } }
                refreshStage.set(1)
                repoGated.refresh()
                repoGated.offsetBy(100L) // 与 refresh 同步紧接发生：必须在 UI 与 DB 上保持 800ms
                withTimeout(5_000) { fsEntered1.await() }
                // 加载期间继续连续增减：+100, -50 -> 净值 850ms
                repoGated.offsetBy(100L)
                repoGated.offsetBy(-50L)
                fsRelease1.complete(Unit)
                withTimeout(5_000) {
                    repoGated.state.first { it.songId == song.id && !it.loading && it.offsetMs == 850L }
                }
                assertEquals(850L, repoGated.state.value.offsetMs)
                assertEquals(850L, dao.row(song.id)?.offsetMs)

                // 精确交错 2：refresh 读取 850ms 后，IO 查找尚未完成期间库中已写入 950ms -> 收尾 commit 须保留 950ms（不以旧 850ms 覆盖）
                refreshStage.set(2)
                repoGated.refresh()
                withTimeout(5_000) { fsEntered2.await() }
                dao.offset(song.id, 950L)
                fsRelease2.complete(Unit)
                withTimeout(5_000) {
                    repoGated.state.first { it.songId == song.id && !it.loading && it.offsetMs == 950L }
                }
                assertEquals(950L, repoGated.state.value.offsetMs)
                assertEquals(950L, dao.row(song.id)?.offsetMs)

                // 加载完成后继续调节 -> 换歌再切回及重启均保留 1050ms
                repoGated.offsetBy(100L)
                awaitCondition { dao.row(song.id)?.offsetMs == 1_050L }
                currentSong.value = song2
                withTimeout(5_000) { repoGated.state.first { it.songId == song2.id && !it.loading } }
                assertEquals(0L, repoGated.state.value.offsetMs)

                scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repoRestart =
                    createRepo(
                        scope = scope2,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = { MemoryTagFs(mapOf("race.mp3" to mp3Bytes)) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val restarted = withTimeout(5_000) { repoRestart.state.first { it.songId == song.id && !it.loading } }
                assertEquals(1_050L, restarted.offsetMs)
            } finally {
                scope2?.cancel()
                scope.cancel()
            }
        }

    @Test
    fun firstLoadQueuedOffsetsInitializeRowWithPerStepClampAndDoNotLeakAcrossSongSwitch(): Unit =
        runBlocking {
            val mp3Bytes = mp3WithId3Uslt("首行")
            val songA = testSong(id = 401L, path = "a.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val songB = testSong(id = 402L, path = "b.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val enteredA = CompletableDeferred<Unit>()
            val holdA = CompletableDeferred<Unit>()
            val currentSong = MutableStateFlow<SongEntity?>(songA)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = currentSong,
                        dao = dao,
                        openTagFs = { song ->
                            if (song.id == songA.id && !enteredA.isCompleted) {
                                enteredA.complete(Unit)
                                holdA.await()
                            }
                            MemoryTagFs(mapOf("a.mp3" to mp3Bytes, "b.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { enteredA.await() }
                // 首次建行加载中连续增减（验证超越 30_000 后回退 -100ms 得到 29_900，按步夹取）
                repo.offsetBy(30_500L)
                repo.offsetBy(-100L)
                holdA.complete(Unit)
                val settledA = withTimeout(5_000) { repo.state.first { it.songId == songA.id && !it.loading } }
                assertEquals(29_900L, settledA.offsetMs)
                assertEquals(29_900L, dao.row(songA.id)?.offsetMs)

                // 切到 songB 时加载期调 B 的偏移不会与 A 混淆
                val enteredB = CompletableDeferred<Unit>()
                val holdB = CompletableDeferred<Unit>()
                val flow2 = MutableStateFlow<SongEntity?>(songA)
                val repo2 =
                    createRepo(
                        scope = scope,
                        songFlow = flow2,
                        dao = dao,
                        openTagFs = { s ->
                            if (s.id == songB.id) {
                                enteredB.complete(Unit)
                                holdB.await()
                            }
                            MemoryTagFs(mapOf("a.mp3" to mp3Bytes, "b.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { repo2.state.first { it.songId == songA.id && !it.loading } }
                flow2.value = songB
                withTimeout(5_000) { enteredB.await() }
                repo2.offsetBy(400L)
                holdB.complete(Unit)
                val settledB = withTimeout(5_000) { repo2.state.first { it.songId == songB.id && !it.loading } }
                assertEquals(400L, settledB.offsetMs)
                assertEquals(400L, dao.row(songB.id)?.offsetMs)
                assertEquals(29_900L, dao.row(songA.id)?.offsetMs)
            } finally {
                holdA.complete(Unit)
                scope.cancel()
            }
        }

    @Test
    fun transientIoFailureDoesNotPoisonPlaceholderOrClobberValidCache(): Unit =
        runBlocking {
            val hugeLyrics = (1..20_000).joinToString("\n") { "第${it}行 临时离线断开恢复测试" }
            val hugeBytes = mp3WithId3Uslt(hugeLyrics)
            val hugeSong = testSong(id = 501L, path = "smb_huge.mp3", size = hugeBytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            dao.save(
                LyricsEntity(
                    songId = hugeSong.id,
                    fingerprint = "",
                    documents = "",
                    selected = 0,
                    offsetMs = 700L,
                    updatedAt = 0L,
                ),
            )
            val failSource = AtomicBoolean(true)
            val sourceOpenAttempts = AtomicInteger(0)
            val currentSong = MutableStateFlow<SongEntity?>(hugeSong)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var scope2: CoroutineScope? = null
            try {
                val repo1 =
                    createRepo(
                        scope = scope,
                        songFlow = currentSong,
                        dao = dao,
                        openTagFs = {
                            sourceOpenAttempts.incrementAndGet()
                            if (failSource.get()) throw IOException("SMB offline")
                            MemoryTagFs(mapOf("smb_huge.mp3" to hugeBytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val failedState = withTimeout(5_000) { repo1.state.first { it.songId == hugeSong.id && !it.loading } }
                assertTrue(failedState.lyrics.lines.isEmpty())
                assertEquals(700L, failedState.offsetMs)
                assertEquals("内嵌歌词读取失败", failedState.message)
                assertEquals(1, sourceOpenAttempts.get())
                // 验证 DB 没有被写成带匹配指纹的 "[]" 负缓存，且保留 700ms 偏移
                assertEquals("", dao.row(hugeSong.id)?.documents)
                assertEquals("", dao.row(hugeSong.id)?.fingerprint)
                assertEquals(0L, dao.row(hugeSong.id)?.updatedAt)
                assertEquals(700L, dao.row(hugeSong.id)?.offsetMs)

                // 源恢复后直接重进同一首歌（非手动 refresh），必须再次读取源并恢复完整歌词与 700ms 偏移
                failSource.set(false)
                scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repoReenter =
                    createRepo(
                        scope = scope2,
                        songFlow = MutableStateFlow(hugeSong),
                        dao = dao,
                        openTagFs = {
                            sourceOpenAttempts.incrementAndGet()
                            MemoryTagFs(mapOf("smb_huge.mp3" to hugeBytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val recovered = withTimeout(5_000) { repoReenter.state.first { it.songId == hugeSong.id && !it.loading } }
                assertEquals(2, sourceOpenAttempts.get())
                assertEquals(20_000, recovered.lyrics.lines.size)
                assertEquals(700L, recovered.offsetMs)

                // 已有有效小缓存时 refresh 遭遇 IOException：应保留原有歌词与偏移并给出失败提示
                val smallBytes = mp3WithId3Uslt("正常第一句\n正常第二句")
                val smallSong = testSong(id = 502L, path = "small_cached.mp3", size = smallBytes.size.toLong(), hasLyrics = true)
                val smallFail = AtomicBoolean(false)
                val repoSmall =
                    createRepo(
                        scope = scope2,
                        songFlow = MutableStateFlow(smallSong),
                        dao = dao,
                        openTagFs = {
                            if (smallFail.get()) throw IOException("temporary read failure")
                            MemoryTagFs(mapOf("small_cached.mp3" to smallBytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { repoSmall.state.first { it.songId == smallSong.id && !it.loading } }
                repoSmall.offsetBy(400L)
                awaitCondition { dao.row(smallSong.id)?.offsetMs == 400L }

                smallFail.set(true)
                repoSmall.refresh()
                repoSmall.offsetBy(100L)
                val afterFailedRefresh =
                    withTimeout(5_000) {
                        repoSmall.state.first { it.songId == smallSong.id && !it.loading && it.message != null }
                    }
                assertEquals(listOf("正常第一句", "正常第二句"), afterFailedRefresh.lyrics.lines.map { it.text })
                assertEquals(500L, afterFailedRefresh.offsetMs)
                assertEquals("内嵌歌词读取失败", afterFailedRefresh.message)
                assertEquals(500L, dao.row(smallSong.id)?.offsetMs)
                assertTrue(dao.row(smallSong.id)!!.documents.contains("正常第一句"))

                // 在线来源首载遇 500/IOException 时同样不得写成 "[]" 负缓存，恢复后重进应重新抓取成功
                val server = MockWebServer()
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(500)
                        .body("server error")
                        .build(),
                )
                server.enqueue(
                    MockResponse
                        .Builder()
                        .body("""[{"id":"601","trackName":"Twin","artistName":"","duration":180}]""")
                        .build(),
                )
                server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"","plainLyrics":"Recovered Online"}""").build())
                server.start()
                try {
                    val onlineSong = testSong(id = 503L, path = "online.mp3", size = 321L, hasLyrics = false, artist = null)
                    val repoOnlineFail =
                        createRepo(
                            scope = scope2,
                            songFlow = MutableStateFlow(onlineSong),
                            dao = dao,
                            openTagFs = { MemoryTagFs(emptyMap()) },
                            settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                            online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                        )
                    val firstFail = withTimeout(5_000) { repoOnlineFail.state.first { it.songId == 503L && !it.loading } }
                    assertEquals("部分在线来源暂不可用", firstFail.message)
                    assertEquals("", dao.row(503L)?.documents)
                    assertEquals("", dao.row(503L)?.fingerprint)

                    val repoOnlineRetry =
                        createRepo(
                            scope = scope2,
                            songFlow = MutableStateFlow(onlineSong),
                            dao = dao,
                            openTagFs = { MemoryTagFs(emptyMap()) },
                            settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = setOf("lrclib")),
                            online = OnlineLyrics(OkHttpClient(), lrclib = server.url("/").toString()),
                        )
                    val retried = withTimeout(5_000) { repoOnlineRetry.state.first { it.songId == 503L && !it.loading } }
                    assertEquals(listOf("Recovered Online"), retried.lyrics.lines.map { it.text })
                } finally {
                    server.close()
                }
            } finally {
                scope2?.cancel()
                scope.cancel()
            }
        }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(5_000) {
            while (!condition()) {
                delay(5)
            }
        }
    }

    private fun createRepo(
        scope: CoroutineScope,
        songFlow: MutableStateFlow<SongEntity?>,
        dao: FakeLyricsDao,
        openTagFs: suspend (SongEntity) -> SourceFs,
        settings: SettingsState,
        online: OnlineLyrics = OnlineLyrics(OkHttpClient()),
        warnLog: (String, String) -> Unit = { _, _ -> },
    ): LyricsRepository =
        LyricsRepository(
            scope = scope,
            songFlow = songFlow,
            currentSong = { songFlow.value },
            openTagFs = openTagFs,
            dao = dao,
            currentSettings = { settings },
            online = online,
            isBlobTooBig = { it is OversizedCacheRowException },
            warnLog = warnLog,
        )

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
                    write(3)
                    write("chi".toByteArray(Charsets.ISO_8859_1))
                    write(0)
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

    companion object {
        private const val POISONED_BLOB_SENTINEL = "HUGE_POISONED_BLOB"
    }
}
