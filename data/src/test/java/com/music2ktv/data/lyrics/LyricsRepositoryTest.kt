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
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.LyricDocumentCodec
import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.Lyrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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
        val offsetCallCount = AtomicInteger(0)
        val saveCallCount = AtomicInteger(0)
        var failNextGetWith: Throwable? = null
        var beforeSave: (suspend (LyricsEntity) -> Unit)? = null
        var beforeOffset: (suspend (Long, Long) -> Unit)? = null
        var beforeSelect: (suspend (Long, Int) -> Unit)? = null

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
            saveCallCount.incrementAndGet()
            beforeSave?.invoke(entity)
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
            offsetCallCount.incrementAndGet()
            beforeOffset?.invoke(id, offset)
            synchronized(lock) {
                rowsMap[id]?.let { rowsMap[id] = it.copy(offsetMs = offset) }
            }
        }

        override suspend fun select(
            id: Long,
            selected: Int,
        ) {
            beforeSelect?.invoke(id, selected)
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
                // 2) 解析抛可恢复异常时终止本次任务：不泄漏未捕获异常，失败状态可见，偏移仍留在库中
                val leaked = CopyOnWriteArrayList<Throwable>()
                val failFlow = MutableStateFlow<SongEntity?>(song)
                failScope =
                    CoroutineScope(
                        SupervisorJob() + Dispatchers.IO +
                            CoroutineExceptionHandler { _, throwable ->
                                if (throwable !is CancellationException) leaked += throwable
                            },
                    )
                val repoFail =
                    createRepo(
                        scope = failScope,
                        songFlow = failFlow,
                        dao = dao,
                        openTagFs = { throw IllegalStateException("tag read crash") },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val failedState = withTimeout(5_000) { repoFail.state.first { it.songId == song.id && !it.loading } }
                assertEquals("歌词加载失败", failedState.message)
                assertTrue(failScope.isActive)
                assertEquals(emptyList<Throwable>(), leaked)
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
                val leaked = CopyOnWriteArrayList<Throwable>()
                failScope =
                    CoroutineScope(
                        SupervisorJob() + Dispatchers.IO +
                            CoroutineExceptionHandler { _, throwable ->
                                if (throwable !is CancellationException) leaked += throwable
                            },
                    )
                val repoFail =
                    createRepo(
                        scope = failScope,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = { throw IllegalStateException("network or fs boom") },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val failedState = withTimeout(5_000) { repoFail.state.first { it.songId == song.id && !it.loading } }
                assertEquals("歌词加载失败", failedState.message)
                assertTrue(failScope.isActive)
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals(700L, dao.row(song.id)?.offsetMs)
                assertEquals("", dao.row(song.id)?.documents)
            } finally {
                failScope?.cancel()
            }
        }

    @Test
    fun unexpectedDatabaseFailureAtResolveBoundaryIsReportedWithoutCrashingAndRetriesCleanly() =
        runBlocking {
            val song = testSong(id = 9L, path = "err.mp3", size = 100L, hasLyrics = false)
            val dao = FakeLyricsDao().apply { failNextGetWith = IllegalStateException("database disk malformed") }
            val leaked = CopyOnWriteArrayList<Throwable>()
            val currentSong = MutableStateFlow<SongEntity?>(null)
            val scope =
                CoroutineScope(
                    SupervisorJob() + Dispatchers.IO +
                        CoroutineExceptionHandler { _, throwable ->
                            if (throwable !is CancellationException) leaked += throwable
                        },
                )
            try {
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = currentSong,
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                currentSong.value = song
                val failed = withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading } }
                assertEquals("歌词加载失败", failed.message)
                assertTrue("无关 DB 错误不能当作坏 JSON 清掉缓存", dao.clearedIds.isEmpty())
                assertTrue(scope.isActive)
                assertEquals(emptyList<Throwable>(), leaked)

                // 同曲重试：失败不会卡住 loading，控制入口仍可恢复
                repo.refresh()
                val retried =
                    withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading && it.message != "歌词加载失败" } }
                assertEquals("未找到匹配歌词", retried.message)
                assertTrue(retried.lyrics.lines.isEmpty())
                assertTrue(dao.clearedIds.isEmpty())
                assertEquals(emptyList<Throwable>(), leaked)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun corruptCacheJsonIsInvalidatedInPlaceThenRecoveredKeepingOffsetAndRetriedAfterSourceFailure(): Unit =
        runBlocking {
            val bytes = mp3WithId3Uslt("坏缓存恢复第一行\n坏缓存恢复第二行")
            val song = testSong(id = 811L, path = "corrupt.mp3", size = bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            dao.save(
                LyricsEntity(
                    songId = song.id,
                    fingerprint = "${song.size}:${song.modifiedMs}",
                    documents = """{"candidate":"oops"}""",
                    selected = 1,
                    offsetMs = 900L,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            val leaked = CopyOnWriteArrayList<Throwable>()
            val warnings = CopyOnWriteArrayList<String>()
            val failSource = AtomicBoolean(false)
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO + leakRecorder(leaked))
            var scope2: CoroutineScope? = null
            try {
                val repo =
                    createRepo(
                        scope = scope1,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = {
                            if (failSource.get()) throw IOException("source offline")
                            MemoryTagFs(mapOf("corrupt.mp3" to bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                        warnLog = { tag, message -> warnings += "$tag:$message" },
                    )
                // 1) 坏 JSON 首次命中：原地失效正文、保住 offset，并重新从源解析成功
                val recovered = withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading } }
                assertEquals(emptyList<Throwable>(), leaked)
                assertTrue("坏正文必须被原地清除", song.id in dao.clearedIds)
                assertTrue(warnings.any { "corrupt cache json" in it })
                assertEquals(listOf("坏缓存恢复第一行", "坏缓存恢复第二行"), recovered.lyrics.lines.map { it.text })
                assertEquals(null, recovered.message)
                assertEquals(900L, recovered.offsetMs)
                val repairedRow = dao.row(song.id)!!
                assertEquals(900L, repairedRow.offsetMs)
                assertTrue(repairedRow.documents.contains("坏缓存恢复第一行"))

                // 2) 再次损坏（指纹匹配但已过 TTL，走失败后复用缓存的第二条解码路径）+ 来源失败：显示真实原因、保留 offset 与重试入口
                dao.save(
                    LyricsEntity(
                        songId = song.id,
                        fingerprint = "${song.size}:${song.modifiedMs}",
                        documents = "not-a-json",
                        selected = 0,
                        offsetMs = 900L,
                        updatedAt = 0L,
                    ),
                )
                failSource.set(true)
                scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO + leakRecorder(leaked))
                val failRepo =
                    createRepo(
                        scope = scope2,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = {
                            if (failSource.get()) throw IOException("source offline")
                            MemoryTagFs(mapOf("corrupt.mp3" to bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val failed = withTimeout(5_000) { failRepo.state.first { it.songId == song.id && !it.loading } }
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals("内嵌歌词读取失败", failed.message)
                assertTrue(failed.lyrics.lines.isEmpty())
                assertEquals(900L, failed.offsetMs)
                assertEquals("", dao.row(song.id)?.documents)
                assertEquals("", dao.row(song.id)?.fingerprint)
                assertEquals(900L, dao.row(song.id)?.offsetMs)

                // 3) 源恢复后重进同曲（仍为同一个 scope 的失败态 repo）：重试可拿回歌词且无遗留错误
                failSource.set(false)
                failRepo.refresh()
                val retried =
                    withTimeout(5_000) {
                        failRepo.state.first { it.songId == song.id && !it.loading && it.documents.isNotEmpty() }
                    }
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals(null, retried.message)
                assertEquals(listOf("坏缓存恢复第一行", "坏缓存恢复第二行"), retried.lyrics.lines.map { it.text })
                assertEquals(900L, retried.offsetMs)
            } finally {
                scope2?.cancel()
                scope1.cancel()
            }
        }

    @Test
    fun corruptCacheWithoutAnyRecoverableSourceReportsReasonKeepsOffsetAndRecoversOnRetry(): Unit =
        runBlocking {
            val bytes = mp3WithId3Uslt("恢复后的歌词行")
            val song = testSong(id = 812L, path = "corrupt_nosource.mp3", size = bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            dao.save(
                LyricsEntity(
                    songId = song.id,
                    fingerprint = "${song.size}:${song.modifiedMs}",
                    documents = "[{\"candidate\":\"oops\"}]",
                    selected = 0,
                    offsetMs = 1_200L,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            val leaked = CopyOnWriteArrayList<Throwable>()
            val sourceAvailable = AtomicBoolean(false)
            val songFlow = MutableStateFlow<SongEntity?>(song)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + leakRecorder(leaked))
            try {
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = songFlow,
                        dao = dao,
                        openTagFs = {
                            if (!sourceAvailable.get()) throw IOException("source offline")
                            MemoryTagFs(mapOf("corrupt_nosource.mp3" to bytes))
                        },
                        settings = SettingsState(providerOrder = emptyList(), enabledProviders = emptySet()),
                    )
                // 坏正文 + 来源不可用 + 无可用在线源：必须提示可重试原因、保住偏移且不写 24h 负缓存。
                val failed = withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading } }
                assertEquals(emptyList<Throwable>(), leaked)
                assertTrue("坏正文必须被原地清除", song.id in dao.clearedIds)
                assertEquals(1_200L, failed.offsetMs)
                assertTrue(failed.lyrics.lines.isEmpty())
                assertEquals("内嵌歌词读取失败", failed.message)
                assertEquals("", dao.row(song.id)?.documents)
                assertEquals("", dao.row(song.id)?.fingerprint)
                assertEquals(1_200L, dao.row(song.id)?.offsetMs)

                // 来源恢复后 refresh：重试可恢复歌词且不再保留错误
                sourceAvailable.set(true)
                repo.refresh()
                val recovered =
                    withTimeout(5_000) {
                        repo.state.first { it.songId == song.id && !it.loading && it.documents.isNotEmpty() }
                    }
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals(null, recovered.message)
                assertEquals(listOf("恢复后的歌词行"), recovered.lyrics.lines.map { it.text })
                assertEquals(1_200L, recovered.offsetMs)

                // 坏正文 + 无内嵌歌词且无在线源：没有其他失败原因时提示缓存损坏而非空结果
                val plainSong = testSong(id = 814L, path = "corrupt_nolyric.mp3", size = 500L, hasLyrics = false)
                dao.save(
                    LyricsEntity(
                        songId = plainSong.id,
                        fingerprint = "${plainSong.size}:${plainSong.modifiedMs}",
                        documents = "not-a-json",
                        selected = 0,
                        offsetMs = 0L,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                songFlow.value = plainSong
                val plainFailed =
                    withTimeout(5_000) { repo.state.first { it.songId == plainSong.id && !it.loading } }
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals("歌词缓存已损坏，暂时无法恢复歌词", plainFailed.message)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun cacheSaveFailureAtResolveCommitIsReportedWithoutCrashingAndRetryPersists(): Unit =
        runBlocking {
            val bytes = mp3WithId3Uslt("收尾写库失败行")
            val song = testSong(id = 813L, path = "commit_fail.mp3", size = bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val leaked = CopyOnWriteArrayList<Throwable>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + leakRecorder(leaked))
            try {
                val failOnce = AtomicBoolean(true)
                dao.beforeSave = { entity ->
                    if (entity.songId == song.id && entity.documents.isNotEmpty() && failOnce.getAndSet(false)) {
                        throw IllegalStateException("disk full on cache save")
                    }
                }
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = { MemoryTagFs(mapOf("commit_fail.mp3" to bytes)) },
                        settings = SettingsState(providerOrder = emptyList(), enabledProviders = emptySet()),
                    )
                // 收尾写缓存失败：任务边界吸收异常、退出 loading 并发布错误，不终止 appScope。
                val failed = withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading } }
                assertEquals(emptyList<Throwable>(), leaked)
                assertTrue(scope.isActive)
                assertEquals("歌词加载失败", failed.message)
                assertEquals(null, dao.row(song.id))

                // 失败后控制入口仍可用，重试能写入缓存并清除错误
                repo.refresh()
                val recovered =
                    withTimeout(5_000) {
                        repo.state.first { it.songId == song.id && !it.loading && it.documents.isNotEmpty() }
                    }
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals(null, recovered.message)
                assertTrue(dao.row(song.id)!!.documents.contains("收尾写库失败行"))
            } finally {
                dao.beforeSave = null
                scope.cancel()
            }
        }

    @Test
    fun nextCandidateDbWriteFailureIsVisibleRevertsSelectionAndSucceedsOnRetry(): Unit =
        runBlocking {
            val song = testSong(id = 821L, path = "cand.mp3", size = 400L, hasLyrics = false)
            val dao = FakeLyricsDao()
            dao.save(
                LyricsEntity(
                    songId = song.id,
                    fingerprint = "${song.size}:${song.modifiedMs}",
                    documents = cachedDocumentsJson("候选一", "候选二"),
                    selected = 0,
                    offsetMs = 0L,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            val leaked = CopyOnWriteArrayList<Throwable>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + leakRecorder(leaked))
            try {
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading } }
                val failOnce = AtomicBoolean(true)
                dao.beforeSelect = { id, _ ->
                    if (id == song.id && failOnce.getAndSet(false)) {
                        throw IllegalStateException("select write failed")
                    }
                }
                repo.nextCandidate()
                awaitCondition { repo.state.value.message == "歌词切换保存失败" }
                assertEquals(emptyList<Throwable>(), leaked)
                assertTrue(scope.isActive)
                assertEquals(0, repo.state.value.selected)
                assertEquals(0, dao.row(song.id)?.selected)

                // 失败后重试：切换成功并清除历史错误提示
                repo.nextCandidate()
                awaitCondition { dao.row(song.id)?.selected == 1 }
                val switched = repo.state.value
                assertEquals(1, switched.selected)
                assertEquals(null, switched.message)
                assertEquals(emptyList<Throwable>(), leaked)
            } finally {
                dao.beforeSelect = null
                scope.cancel()
            }
        }

    @Test
    fun firstPlaceholderSaveFailureKeepsAcceptedOffsetVisibleAndAppliesItOnceOnRetry(): Unit =
        runBlocking {
            val bytes = mp3WithId3Uslt("首次占位失败行")
            val song = testSong(id = 831L, path = "first.mp3", size = bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val leaked = CopyOnWriteArrayList<Throwable>()
            val tagReadEntered = CompletableDeferred<Unit>()
            val holdTagRead = CompletableDeferred<Unit>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + leakRecorder(leaked))
            try {
                val failOnce = AtomicBoolean(true)
                dao.beforeSave = { entity ->
                    if (entity.songId == song.id && entity.fingerprint.isEmpty() && failOnce.getAndSet(false)) {
                        throw IllegalStateException("disk full on save")
                    }
                }
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = {
                            tagReadEntered.complete(Unit)
                            holdTagRead.await()
                            MemoryTagFs(mapOf("first.mp3" to bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { tagReadEntered.await() }
                repo.offsetBy(300L)
                awaitCondition { repo.state.value.message == "歌词偏移保存失败" }
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals(300L, repo.state.value.offsetMs)
                assertTrue(scope.isActive)

                // 首次占位行 save 失败后仍未建行；重试调解必须只落一次库并使 UI 与库一致
                holdTagRead.complete(Unit)
                repo.offsetBy(250L)
                awaitCondition { dao.row(song.id)?.offsetMs == 550L }
                awaitCondition { repo.state.value.message == null }
                assertEquals(550L, repo.state.value.offsetMs)
                assertEquals(emptyList<Throwable>(), leaked)
            } finally {
                dao.beforeSave = null
                scope.cancel()
            }
        }

    @Test
    fun cancellationPropagatesWithoutLeakingBoundaryErrorsAndNextSongLoadsCleanly(): Unit =
        runBlocking {
            val bytes = mp3WithId3Uslt("取消测试行")
            val songA = testSong(id = 841L, path = "cancel_a.mp3", size = bytes.size.toLong(), hasLyrics = true)
            val songB = testSong(id = 842L, path = "cancel_b.mp3", size = bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val leaked = CopyOnWriteArrayList<Throwable>()
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val flow = MutableStateFlow<SongEntity?>(songA)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + leakRecorder(leaked))
            try {
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = flow,
                        dao = dao,
                        openTagFs = { s ->
                            if (s.id == songA.id) {
                                entered.complete(Unit)
                                hold.await()
                            }
                            MemoryTagFs(mapOf("cancel_b.mp3" to bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { entered.await() }
                flow.value = songB
                val loadedB = withTimeout(5_000) { repo.state.first { it.songId == songB.id && !it.loading } }
                hold.complete(Unit)
                assertEquals(emptyList<Throwable>(), leaked)
                assertEquals(listOf("取消测试行"), loadedB.lyrics.lines.map { it.text })
                assertEquals(null, loadedB.message)
                assertTrue(scope.isActive)
            } finally {
                scope.cancel()
            }
        }

    private fun leakRecorder(leaked: MutableList<Throwable>): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, throwable -> if (throwable !is CancellationException) leaked += throwable }

    private fun cachedDocumentsJson(vararg texts: String): String =
        LyricDocumentCodec.encode(
            texts.mapIndexed { index, text ->
                LyricDocument(
                    LyricCandidate("embedded", "doc$index", "Twin", "Singer", 180_000L),
                    Lyrics(listOf(LyricLine(0L, 1_000L, text)), synced = false),
                )
            },
        )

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
                // 状态先响应用户操作，偏移通过独立写链异步落盘。
                awaitCondition { dao.row(smallSong.id)?.offsetMs == 500L }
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

    @Test
    fun offsetAppliedOnceAcrossPreviewAndFinalCommitInterleavingWithControllableScheduler(): Unit =
        runBlocking {
            val dispatcher = StandardTestDispatcher()
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val mp3Bytes = mp3WithId3Uslt("测试行")
                val song = testSong(id = 601L, path = "single.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
                val dao = FakeLyricsDao()
                dao.save(
                    LyricsEntity(
                        songId = song.id,
                        fingerprint = "${song.size}:${song.modifiedMs}",
                        documents = "[]",
                        selected = 0,
                        offsetMs = 700L,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                val openEntered = CompletableDeferred<Unit>()
                val releaseOpen = CompletableDeferred<Unit>()
                val flow = MutableStateFlow<SongEntity?>(song)
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = flow,
                        dao = dao,
                        openTagFs = {
                            openEntered.complete(Unit)
                            releaseOpen.await()
                            MemoryTagFs(mapOf("single.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                        ioDispatcher = dispatcher,
                    )
                // 1) 在 refresh 加载刚入队尚未调度 persist 任务前，preview 与 offsetBy 交错：不得重复叠加
                dispatcher.scheduler.runCurrent()
                repo.refresh()
                // offsetBy 与 refresh 同时挂起，待 dispatcher 推演 preview/persist/commit
                repo.offsetBy(100L)
                dispatcher.scheduler.runCurrent()
                openEntered.await()
                // IO 等待期再次连续调用（期间 persist + preview 可能以任意顺序运行）
                repo.offsetBy(200L)
                repo.offsetBy(-50L)
                assertEquals(950L, repo.state.value.offsetMs)
                dispatcher.scheduler.runCurrent()
                assertEquals(950L, repo.state.value.offsetMs)
                assertEquals(950L, dao.row(song.id)?.offsetMs)

                // IO 完成，commit 收尾前追加一笔未落盘 delta
                repo.offsetBy(50L)
                releaseOpen.complete(Unit)
                dispatcher.scheduler.advanceUntilIdle()
                assertFalse(repo.state.value.loading)
                assertEquals(1_000L, repo.state.value.offsetMs)
                assertEquals(1_000L, dao.row(song.id)?.offsetMs)

                // 下一次普通 offset 必须从正确基准 1000L 继续，仅应用一次
                repo.offsetBy(100L)
                dispatcher.scheduler.advanceUntilIdle()
                assertEquals(1_100L, repo.state.value.offsetMs)
                assertEquals(1_100L, dao.row(song.id)?.offsetMs)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun acceptedOffsetsPersistIndependentlyAcrossPausedSqlResolveCancelSwitchStopAndDbErrors(): Unit =
        runBlocking {
            val mp3Bytes = mp3WithId3Uslt("独立持久化测试")
            val songA = testSong(id = 611L, path = "a.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val songB = testSong(id = 612L, path = "b.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val hugeSong = testSong(id = 613L, path = "huge.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var restartScope: CoroutineScope? = null
            try {
                // 1) 首次无行建占位行时在 SQL save 前暂停：连续 refresh + 切至 songB + stop(null) 取消解析不得丢失 songA 的偏移
                val savePaused = CompletableDeferred<Unit>()
                val saveRelease = CompletableDeferred<Unit>()
                dao.beforeSave = { entity ->
                    if (entity.songId == songA.id && !savePaused.isCompleted) {
                        savePaused.complete(Unit)
                        saveRelease.await()
                    }
                }
                val flow = MutableStateFlow<SongEntity?>(songA)
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = flow,
                        dao = dao,
                        openTagFs = {
                            delay(20)
                            MemoryTagFs(mapOf("a.mp3" to mp3Bytes, "b.mp3" to mp3Bytes, "huge.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                repo.offsetBy(300L)
                withTimeout(5_000) { savePaused.await() }
                // 在首次 SQL save 挂起期间：追加新增量 -> 连续 refresh -> 切至 songB -> 停播(null)
                repo.offsetBy(150L)
                repo.refresh()
                repo.refresh()
                flow.value = songB
                withTimeout(5_000) { repo.state.first { it.songId == songB.id && !it.loading } }
                flow.value = null
                awaitCondition { repo.state.value.songId == null }
                assertEquals(null, repo.state.value.songId)
                saveRelease.complete(Unit)
                awaitCondition { dao.row(songA.id)?.offsetMs == 450L }
                assertEquals("", dao.row(songA.id)?.documents)

                // 2) 解析进行中（openTagFs 前/中）取消 + dao.offset SQL 前暂停：既覆盖普通小缓存行，也覆盖超大占位行
                dao.beforeSave = null
                flow.value = songA
                withTimeout(5_000) { repo.state.first { it.songId == songA.id && !it.loading } }
                assertTrue(dao.row(songA.id)!!.documents.startsWith("["))

                val offsetPaused = CompletableDeferred<Unit>()
                val offsetRelease = CompletableDeferred<Unit>()
                dao.beforeOffset = { id, _ ->
                    if (id == songA.id && !offsetPaused.isCompleted) {
                        offsetPaused.complete(Unit)
                        offsetRelease.await()
                    }
                }
                repo.offsetBy(100L)
                withTimeout(5_000) { offsetPaused.await() }
                repo.offsetBy(-50L)
                flow.value = songB
                offsetRelease.complete(Unit)
                awaitCondition { dao.row(songA.id)?.offsetMs == 500L }

                // 预置超大占位行：在 dao.save(docs) 前被暂停并由 stop(null) 取消解析，offset 仍必须保住
                dao.beforeOffset = null
                dao.save(LyricsEntity(hugeSong.id, "", "", 0, 250L, 0L))
                val hugeFsEntered = CompletableDeferred<Unit>()
                val hugeFsRelease = CompletableDeferred<Unit>()
                val hugeSavePaused = CompletableDeferred<Unit>()
                val hugeSaveRelease = CompletableDeferred<Unit>()
                val flowHuge = MutableStateFlow<SongEntity?>(hugeSong)
                dao.beforeSave = { entity ->
                    if (entity.songId == hugeSong.id && entity.documents.isNotEmpty() && !hugeSavePaused.isCompleted) {
                        hugeSavePaused.complete(Unit)
                        hugeSaveRelease.await()
                    }
                }
                val repoHuge =
                    createRepo(
                        scope = scope,
                        songFlow = flowHuge,
                        dao = dao,
                        openTagFs = {
                            if (!hugeFsEntered.isCompleted) {
                                hugeFsEntered.complete(Unit)
                                hugeFsRelease.await()
                            }
                            MemoryTagFs(mapOf("huge.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                withTimeout(5_000) { hugeFsEntered.await() }
                hugeFsRelease.complete(Unit)
                withTimeout(5_000) { hugeSavePaused.await() }
                repoHuge.offsetBy(125L)
                flowHuge.value = null // stop 取消 resolveJob（含正在挂起的 save(docs)）
                hugeSaveRelease.complete(Unit)
                awaitCondition { dao.row(hugeSong.id)?.offsetMs == 375L }

                // 3) 解析尚在调度器队列未开始就被切换/停止取消，已接受偏移仍按原 songId 持久化并可重启恢复
                dao.beforeSave = null
                val dispatcher = StandardTestDispatcher()
                val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
                try {
                    val songPreCancel = testSong(id = 614L, path = "a.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
                    val preFlow = MutableStateFlow<SongEntity?>(songPreCancel)
                    val repoCtrl =
                        createRepo(
                            scope = ctrlScope,
                            songFlow = preFlow,
                            dao = dao,
                            openTagFs = { MemoryTagFs(mapOf("a.mp3" to mp3Bytes)) },
                            settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                            ioDispatcher = dispatcher,
                        )
                    dispatcher.scheduler.runCurrent()
                    repoCtrl.offsetBy(600L)
                    preFlow.value = null
                    dispatcher.scheduler.advanceUntilIdle()
                    assertEquals(600L, dao.row(songPreCancel.id)?.offsetMs)
                } finally {
                    ctrlScope.cancel()
                }

                // 4) 重启恢复核验：songA 与 songPreCancel 的偏移完整可读
                restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repoRestart =
                    createRepo(
                        scope = restartScope,
                        songFlow = MutableStateFlow(songA),
                        dao = dao,
                        openTagFs = { MemoryTagFs(mapOf("a.mp3" to mp3Bytes)) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val restarted = withTimeout(5_000) { repoRestart.state.first { it.songId == songA.id && !it.loading } }
                assertEquals(500L, restarted.offsetMs)

                // 5) 真实 DB 失败时在任务边界显式报错（不泄漏未捕获异常）且不静默丢失队列中增量
                val leaked = CopyOnWriteArrayList<Throwable>()
                val errScope =
                    CoroutineScope(
                        SupervisorJob() + Dispatchers.IO +
                            CoroutineExceptionHandler { _, throwable ->
                                if (throwable !is CancellationException) leaked += throwable
                            },
                    )
                try {
                    val failOnce = AtomicBoolean(true)
                    dao.beforeOffset = { id, _ ->
                        if (id == songA.id && failOnce.getAndSet(false)) {
                            throw IllegalStateException("disk full on offset")
                        }
                    }
                    val repoErr =
                        createRepo(
                            scope = errScope,
                            songFlow = MutableStateFlow(songA),
                            dao = dao,
                            openTagFs = { MemoryTagFs(mapOf("a.mp3" to mp3Bytes)) },
                            settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                        )
                    withTimeout(5_000) { repoErr.state.first { it.songId == songA.id && !it.loading } }
                    repoErr.offsetBy(100L)
                    awaitCondition { repoErr.state.value.message == "歌词偏移保存失败" }
                    assertEquals(600L, repoErr.state.value.offsetMs)
                    assertEquals(emptyList<Throwable>(), leaked)
                    assertTrue(errScope.isActive)
                    // 重试一次普通调节，上次失败未落盘的 +100L 仍一并生效且只应用一次（500 + 100 + 50 = 650）
                    repoErr.offsetBy(50L)
                    awaitCondition { dao.row(songA.id)?.offsetMs == 650L }
                    awaitCondition { repoErr.state.value.message == null }
                    assertEquals(650L, repoErr.state.value.offsetMs)
                } finally {
                    dao.beforeOffset = null
                    errScope.cancel()
                }
            } finally {
                dao.beforeSave = null
                dao.beforeOffset = null
                restartScope?.cancel()
                scope.cancel()
            }
        }

    @Test
    fun cacheHitPersistsNetDeltaEvenWhenOffsetCancelsBackToOldCachedSnapshotValue(): Unit =
        runBlocking {
            val dispatcher = StandardTestDispatcher()
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val song = testSong(id = 621L, path = "cached.mp3", size = 200L, hasLyrics = false)
                val dao = FakeLyricsDao()
                val cachedDocsJson =
                    "[" +
                        """{"candidate":{"provider":"lrclib","id":"1","title":"Twin","artist":"Singer","durationMs":180000},""" +
                        """"lrc":"[00:01.00]Cached line"}]"""
                val cachedEntity =
                    LyricsEntity(
                        songId = song.id,
                        fingerprint = "${song.size}:${song.modifiedMs}",
                        documents = cachedDocsJson,
                        selected = 0,
                        offsetMs = 700L,
                        updatedAt = System.currentTimeMillis(),
                    )
                dao.save(cachedEntity)

                // 先在 DB 中更新到 900ms（模拟早期并发写入已改库，而 cache 快照为 700ms），再通过 -200ms 抵消回 700ms
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = MutableStateFlow(song),
                        dao = dao,
                        openTagFs = { MemoryTagFs(emptyMap()) },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                        ioDispatcher = dispatcher,
                    )
                dispatcher.scheduler.runCurrent()
                dao.offset(song.id, 900L)
                val offsetBefore = dao.offsetCallCount.get()
                repo.offsetBy(-200L)
                dispatcher.scheduler.advanceUntilIdle()
                assertFalse(repo.state.value.loading)
                assertEquals(700L, repo.state.value.offsetMs)
                assertEquals(700L, dao.row(song.id)?.offsetMs)
                assertTrue(dao.offsetCallCount.get() > offsetBefore)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun resolveUnknownExceptionExitsLoadingAllowsRecoveryAndIsolatesOlderGenerations(): Unit =
        runBlocking {
            val mp3Bytes = mp3WithId3Uslt("异常恢复第一行\n异常恢复第二行")
            val song1 = testSong(id = 631L, path = "err1.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val song2 = testSong(id = 632L, path = "ok2.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
            val dao = FakeLyricsDao()
            val caughtErrors = CopyOnWriteArrayList<Throwable>()
            val scope =
                CoroutineScope(
                    SupervisorJob() + Dispatchers.IO +
                        CoroutineExceptionHandler { _, throwable ->
                            if (throwable !is CancellationException) caughtErrors += throwable
                        },
                )
            try {
                // 1) resolve 抛未知异常时必须退出 loading=false 并显式暴露错误，后续 offsetBy 与 refresh 可恢复
                val throwBoom = AtomicBoolean(true)
                val flow = MutableStateFlow<SongEntity?>(song1)
                val repo =
                    createRepo(
                        scope = scope,
                        songFlow = flow,
                        dao = dao,
                        openTagFs = {
                            if (throwBoom.get()) throw IllegalStateException("unexpected fs crash")
                            MemoryTagFs(mapOf("err1.mp3" to mp3Bytes, "ok2.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                    )
                val failed = withTimeout(5_000) { repo.state.first { it.songId == song1.id && !it.loading } }
                assertEquals("歌词加载失败", failed.message)
                // 生产语义：appScope 无 CoroutineExceptionHandler，普通异常必须被任务边界吸收，不得泄漏
                assertEquals(emptyList<Throwable>(), caughtErrors)

                // 失败退出 loading 后：offsetBy 与 nextCandidate/refresh 都可用（不因 loading=true 死锁）
                repo.offsetBy(150L)
                assertEquals(150L, repo.state.value.offsetMs)
                awaitCondition { dao.row(song1.id)?.offsetMs == 150L }

                throwBoom.set(false)
                repo.refresh()
                val recovered =
                    withTimeout(5_000) { repo.state.first { it.songId == song1.id && !it.loading && it.documents.isNotEmpty() } }
                assertEquals(150L, recovered.offsetMs)
                assertEquals(listOf("异常恢复第一行", "异常恢复第二行"), recovered.lyrics.lines.map { it.text })

                // 2) generation 隔离：旧任务在阻塞调用后延迟抛未知异常，不得覆盖新曲/新 refresh 状态
                val songIsoOld = testSong(id = 633L, path = "err_iso.mp3", size = mp3Bytes.size.toLong(), hasLyrics = true)
                val gen1Entered = CompletableDeferred<Unit>()
                val gen1CrashNow = CompletableDeferred<Unit>()
                val flowIso = MutableStateFlow<SongEntity?>(songIsoOld)
                val isoWarnings = CopyOnWriteArrayList<String>()
                val repoIso =
                    createRepo(
                        scope = scope,
                        songFlow = flowIso,
                        dao = dao,
                        openTagFs = { s ->
                            if (s.id == songIsoOld.id) {
                                gen1Entered.complete(Unit)
                                runBlocking(NonCancellable) { gen1CrashNow.await() }
                                throw IllegalStateException("late stale failure")
                            }
                            MemoryTagFs(mapOf("ok2.mp3" to mp3Bytes))
                        },
                        settings = SettingsState(providerOrder = listOf("lrclib"), enabledProviders = emptySet()),
                        warnLog = { tag, message -> isoWarnings += "$tag:$message" },
                    )
                withTimeout(5_000) { gen1Entered.await() }
                flowIso.value = song2
                val settled2 = withTimeout(5_000) { repoIso.state.first { it.songId == song2.id && !it.loading } }
                assertEquals(listOf("异常恢复第一行", "异常恢复第二行"), settled2.lyrics.lines.map { it.text })
                gen1CrashNow.complete(Unit)
                awaitCondition { isoWarnings.any { it.contains("resolve failed for song=${songIsoOld.id}") } }
                // 确认 song2 的状态未被旧任务 gen1 污染，且旧代失败同样不泄漏到 scope
                assertEquals(emptyList<Throwable>(), caughtErrors)
                assertEquals(song2.id, repoIso.state.value.songId)
                assertFalse(repoIso.state.value.loading)
                assertEquals(null, repoIso.state.value.message)
                assertEquals(2, repoIso.state.value.lyrics.lines.size)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun malformedOnlineSchemaHandledAsFormatErrorAndSyncedCachePreservedOverPlainFallbackWhenOffline(): Unit =
        runBlocking {
            val plainEmbeddedBytes = mp3WithId3Uslt("内嵌纯文本第一句\n内嵌纯文本第二句")
            val song = testSong(id = 641L, path = "hybrid.mp3", size = plainEmbeddedBytes.size.toLong(), hasLyrics = true, artist = null)
            val updatedSong = song.copy(size = song.size + 10L)
            val dao = FakeLyricsDao()
            val server = MockWebServer()
            // 1) netease 返回错误元素类型([null])，lrclib 返回同步歌词 -> 自动分类格式异常并回落到 lrclib，同步结果入库
            server.enqueue(MockResponse.Builder().body("""{"result":{"songs":[null]}}""").build())
            server.enqueue(MockResponse.Builder().body("""[{"id":"701","trackName":"Twin","artistName":"","duration":180}]""").build())
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"[00:01.00]在线同步歌词","plainLyrics":""}""").build())
            // 2) 离线 refresh（两个源均 HTTP 500 -> IOException）
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(500)
                    .body("offline")
                    .build(),
            )
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(500)
                    .body("offline")
                    .build(),
            )
            // 3) 恢复网络后 refresh（netease 仍格式坏，lrclib 返回新版同步歌词）
            server.enqueue(
                MockResponse.Builder().body("""{"result":{"songs":[{"id":"1","name":"Twin","artists":[null],"duration":1000}]}}""").build(),
            )
            server.enqueue(MockResponse.Builder().body("""[{"id":"702","trackName":"Twin","artistName":"","duration":180}]""").build())
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"[00:01.00]网络恢复新版同步","plainLyrics":""}""").build())
            // 4) 指纹变化(updatedSong)后离线：不能沿用旧指纹同步缓存，应显示新内嵌纯文本并给出错误提示，且写占位不清掉重试能力
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(500)
                    .body("offline2")
                    .build(),
            )
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(500)
                    .body("offline2")
                    .build(),
            )
            // 5) 恢复网络再次进入 updatedSong：应重新成功联网抓取同步歌词
            server.enqueue(MockResponse.Builder().body("""{"result":{"songs":[]}}""").build())
            server.enqueue(MockResponse.Builder().body("""[{"id":"703","trackName":"Twin","artistName":"","duration":180}]""").build())
            server.enqueue(MockResponse.Builder().body("""{"syncedLyrics":"[00:01.00]新指纹恢复同步","plainLyrics":""}""").build())
            // 6) 纯无内嵌歌词 + 全部启用在线源都返回格式错误元素：暴露“在线歌词响应格式已变化”且不写 "[]" 负缓存
            server.enqueue(MockResponse.Builder().body("""{"result":{"songs":["bad"]}}""").build())
            server.enqueue(MockResponse.Builder().body("""[{"id":1,"trackName":"Twin","artistName":"S","duration":180},null]""").build())
            server.start()

            val serverUrl = server.url("/").toString()
            var currentSettings =
                SettingsState(
                    providerOrder = listOf("netease", "lrclib"),
                    enabledProviders = setOf("netease", "lrclib"),
                )
            val currentSong = MutableStateFlow<SongEntity?>(song)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val warnings = CopyOnWriteArrayList<String>()
            val scopeReload: CoroutineScope? = null
            var scopeReloadVar: CoroutineScope? = scopeReload
            var scopeChangedFp: CoroutineScope? = null
            try {
                val repo =
                    LyricsRepository(
                        scope = scope,
                        songFlow = currentSong,
                        currentSong = { currentSong.value },
                        openTagFs = { MemoryTagFs(mapOf("hybrid.mp3" to plainEmbeddedBytes)) },
                        dao = dao,
                        currentSettings = { currentSettings },
                        online = OnlineLyrics(OkHttpClient(), netease = serverUrl, qq = serverUrl, lrclib = serverUrl),
                        warnLog = { tag, msg -> warnings += "$tag:$msg" },
                    )
                val initial = withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading } }
                assertTrue(warnings.any { "netease format: IllegalArgumentException" in it })
                assertTrue("expected synced initial=$initial", initial.lyrics.synced)
                assertEquals(listOf("在线同步歌词"), initial.lyrics.lines.map { it.text })
                assertEquals("lrclib", initial.document?.candidate?.provider)

                // 离线 refresh（内嵌仅为纯文本）：不得覆盖已有在线同步缓存为 24h 纯文本
                repo.refresh()
                val afterOfflineRefresh =
                    withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading && it.message != null } }
                assertTrue(afterOfflineRefresh.lyrics.synced)
                assertEquals(listOf("在线同步歌词"), afterOfflineRefresh.lyrics.lines.map { it.text })
                assertEquals("部分在线来源暂不可用", afterOfflineRefresh.message)
                assertTrue(dao.row(song.id)!!.documents.contains("在线同步歌词"))

                // 在线恢复并 refresh -> 更新为新版在线同步歌词并清除失败提示
                repo.refresh()
                val afterOnlineRecover =
                    withTimeout(5_000) {
                        repo.state.first {
                            it.songId == song.id &&
                                !it.loading &&
                                it.lyrics.lines
                                    .firstOrNull()
                                    ?.text == "网络恢复新版同步"
                        }
                    }
                assertEquals(null, afterOnlineRecover.message)

                // 关闭所有在线来源后 refresh -> 尊重用户设置切换为内嵌纯文本
                currentSettings = currentSettings.copy(enabledProviders = emptySet())
                repo.refresh()
                val disabledOnline =
                    withTimeout(5_000) { repo.state.first { it.songId == song.id && !it.loading && !it.lyrics.synced } }
                assertEquals(listOf("内嵌纯文本第一句", "内嵌纯文本第二句"), disabledOnline.lyrics.lines.map { it.text })
                assertEquals("embedded", disabledOnline.document?.candidate?.provider)
                assertEquals(null, disabledOnline.message)

                // 指纹变化后开启在线来源却离线 -> 不得沿用旧缓存，应呈现新内嵌纯文本+失败提示并写入失效占位以便联网恢复
                currentSettings = currentSettings.copy(enabledProviders = setOf("netease", "lrclib"))
                scopeReloadVar = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repoChangedOffline =
                    LyricsRepository(
                        scope = scopeReloadVar,
                        songFlow = MutableStateFlow(updatedSong),
                        currentSong = { updatedSong },
                        openTagFs = { MemoryTagFs(mapOf("hybrid.mp3" to plainEmbeddedBytes)) },
                        dao = dao,
                        currentSettings = { currentSettings },
                        online = OnlineLyrics(OkHttpClient(), netease = serverUrl, qq = serverUrl, lrclib = serverUrl),
                        warnLog = { tag, msg -> warnings += "$tag:$msg" },
                    )
                val changedOfflineState =
                    withTimeout(5_000) { repoChangedOffline.state.first { it.songId == updatedSong.id && !it.loading } }
                assertFalse(changedOfflineState.lyrics.synced)
                assertEquals(listOf("内嵌纯文本第一句", "内嵌纯文本第二句"), changedOfflineState.lyrics.lines.map { it.text })
                assertEquals("部分在线来源暂不可用", changedOfflineState.message)
                assertEquals("", dao.row(updatedSong.id)?.fingerprint)
                assertEquals("", dao.row(updatedSong.id)?.documents)

                scopeChangedFp = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repoChangedOnline =
                    LyricsRepository(
                        scope = scopeChangedFp,
                        songFlow = MutableStateFlow(updatedSong),
                        currentSong = { updatedSong },
                        openTagFs = { MemoryTagFs(mapOf("hybrid.mp3" to plainEmbeddedBytes)) },
                        dao = dao,
                        currentSettings = { currentSettings },
                        online = OnlineLyrics(OkHttpClient(), netease = serverUrl, qq = serverUrl, lrclib = serverUrl),
                        warnLog = { tag, msg -> warnings += "$tag:$msg" },
                    )
                val changedRecovered =
                    withTimeout(5_000) { repoChangedOnline.state.first { it.songId == updatedSong.id && !it.loading } }
                assertTrue(changedRecovered.lyrics.synced)
                assertEquals(listOf("新指纹恢复同步"), changedRecovered.lyrics.lines.map { it.text })
                assertEquals(null, changedRecovered.message)

                val noEmbeddedSong = testSong(id = 642L, path = "no_emb.mp3", size = 123L, hasLyrics = false, artist = null)
                val scopeBadFormat = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                try {
                    val repoBadFormat =
                        LyricsRepository(
                            scope = scopeBadFormat,
                            songFlow = MutableStateFlow(noEmbeddedSong),
                            currentSong = { noEmbeddedSong },
                            openTagFs = { MemoryTagFs(emptyMap()) },
                            dao = dao,
                            currentSettings = { currentSettings },
                            online = OnlineLyrics(OkHttpClient(), netease = serverUrl, qq = serverUrl, lrclib = serverUrl),
                            warnLog = { tag, msg -> warnings += "$tag:$msg" },
                        )
                    val badFormatState =
                        withTimeout(5_000) { repoBadFormat.state.first { it.songId == noEmbeddedSong.id && !it.loading } }
                    assertEquals("在线歌词响应格式已变化", badFormatState.message)
                    assertTrue(badFormatState.lyrics.lines.isEmpty())
                    assertEquals("", dao.row(noEmbeddedSong.id)?.fingerprint)
                    assertEquals("", dao.row(noEmbeddedSong.id)?.documents)
                } finally {
                    scopeBadFormat.cancel()
                }
            } finally {
                scopeChangedFp?.cancel()
                scopeReloadVar?.cancel()
                scope.cancel()
                server.close()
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
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
            ioDispatcher = ioDispatcher,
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
