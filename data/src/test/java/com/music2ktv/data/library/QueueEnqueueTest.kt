package com.music2ktv.data.library

import androidx.room.Room
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.db.SourceEntity
import com.music2ktv.data.db.SourceType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QueueEnqueueTest {
    private lateinit var database: MusicDatabase
    private lateinit var library: Library

    @Before
    fun setUp() =
        runBlocking(Dispatchers.IO) {
            database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), MusicDatabase::class.java).build()
            library = Library(database) { 1L }
            val source =
                database.sourceDao().insert(
                    SourceEntity(
                        type = SourceType.LOCAL,
                        name = "测试曲库",
                        location = "/music",
                        createdAt = 1L,
                    ),
                )
            database.songDao().upsert(
                (1L..8L).map { id ->
                    SongEntity(
                        id = id,
                        sourceId = source,
                        path = "$id.mp3",
                        size = 1024L,
                        modifiedMs = 1L,
                        title = "测试歌曲 $id",
                        artist = "测试歌手",
                        album = null,
                        durationMs = 60_000L,
                        format = "MP3",
                        titleInitials = "CSGQ$id",
                        artistInitials = "CSGS",
                        hasLyrics = false,
                        coverOffset = null,
                        coverLength = null,
                        coverMime = null,
                        addedAt = id,
                    )
                },
            )
        }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `concurrent unconfirmed requests for the same song insert only once`() =
        runBlocking(Dispatchers.IO) {
            val positions = enqueueTogether(List(24) { 1L })
            assertEquals(listOf(1), positions.filterNotNull())
            assertEquals(23, positions.count { it == null })
            assertEquals(listOf(1L), library.queue().first().map { it.songId })
        }

    @Test
    fun `concurrent unconfirmed requests for different songs all succeed`() =
        runBlocking(Dispatchers.IO) {
            val songs = (1L..8L).toList()
            val positions = enqueueTogether(songs)
            assertEquals((1..8).toList(), positions.filterNotNull().sorted())
            val queue = library.queue().first()
            assertEquals(songs.toSet(), queue.map { it.songId }.toSet())
            assertEquals(8, queue.size)
        }

    @Test
    fun `another device enqueue is detected before the caller receives a new snapshot`() =
        runBlocking(Dispatchers.IO) {
            val staleSnapshot = library.queue().first()
            assertTrue(staleSnapshot.isEmpty())
            assertEquals(1, library.enqueue(1L, "另一台手机"))
            assertNull(library.enqueueIfAbsent(1L))
            val queue = library.queue().first()
            assertEquals(1, queue.size)
            assertEquals("另一台手机", queue.single().singer)
        }

    @Test
    fun `explicit confirmation still allows a duplicate queue entry`() =
        runBlocking(Dispatchers.IO) {
            assertEquals(1, library.enqueueIfAbsent(1L))
            assertEquals(2, library.enqueue(1L))
            assertNull(library.enqueueIfAbsent(1L))
            val queue = library.queue().first()
            assertEquals(listOf(1L, 1L), queue.map { it.songId })
            assertEquals(2, queue.map { it.queueId }.toSet().size)
        }

    // 所有调用均抵达起点后再放行，直接验证 Room 事务而不依赖 UI 刷新时序。
    private suspend fun enqueueTogether(songs: List<Long>): List<Int?> =
        withTimeout(10_000L) {
            coroutineScope {
                val ready = Channel<Unit>(Channel.UNLIMITED)
                val start = CompletableDeferred<Unit>()
                val requests =
                    songs.map { song ->
                        async(Dispatchers.Default) {
                            ready.send(Unit)
                            start.await()
                            library.enqueueIfAbsent(song)
                        }
                    }
                repeat(songs.size) { ready.receive() }
                start.complete(Unit)
                requests.awaitAll()
            }
        }
}
