package com.music2ktv.data.library

import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.source.FsEntry
import com.music2ktv.data.source.FsPaths
import com.music2ktv.data.source.SourceFs
import com.music2ktv.engine.io.ByteArraySource
import com.music2ktv.engine.io.RandomAccessSource
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LibraryScannerTest {
    /** 内存文件系统：路径 → 字节；目录由路径推导。 */
    private class FakeFs : SourceFs {
        val files = LinkedHashMap<String, Pair<ByteArray, Long>>()
        val brokenDirs = HashSet<String>()
        val brokenFiles = HashSet<String>()

        /** 列目录时出现、但被服务器拒绝访问的条目。 */
        val deniedPaths = HashSet<String>()
        val opened = ArrayList<String>()

        fun put(
            path: String,
            bytes: ByteArray = ByteArray(10),
            mtime: Long = 1,
        ) {
            files[path] = bytes to mtime
        }

        override fun list(path: String): List<FsEntry> {
            if (path in brokenDirs) throw IOException("无法读取 $path")
            val prefix = if (path.isEmpty()) "" else "$path/"
            val children = LinkedHashMap<String, FsEntry>()
            for ((p, v) in files) {
                if (!p.startsWith(prefix)) continue
                val rest = p.removePrefix(prefix)
                val name = rest.substringBefore('/')
                val child = FsPaths.child(path, name)
                children[name] =
                    when {
                        child in deniedPaths -> FsEntry(child, name, false, -1, 0, accessible = false)
                        '/' in rest -> FsEntry(child, name, true, 0, 0)
                        else -> FsEntry(child, name, false, v.first.size.toLong(), v.second)
                    }
            }
            if (children.isEmpty() && path.isNotEmpty()) throw IOException("目录不存在 $path")
            return children.values.toList()
        }

        override fun openRandomAccess(
            path: String,
            size: Long,
        ): RandomAccessSource {
            if (path in brokenFiles) throw IOException("读取失败 $path")
            opened += path
            return ByteArraySource(files.getValue(path).first)
        }

        override fun close() = Unit
    }

    private class MemoryStore : SongStore {
        val songs = LinkedHashMap<Long, SongEntity>()
        private var nextId = 1L

        override suspend fun known(sourceId: Long) =
            songs.values.filter { it.sourceId == sourceId }.map { KnownSong(it.id, it.path, it.size, it.modifiedMs, it.addedAt) }

        override suspend fun apply(
            upserts: List<SongEntity>,
            deletes: List<Long>,
        ) {
            upserts.forEach { s ->
                val id = if (s.id == 0L) nextId++ else s.id
                songs[id] = s.copy(id = id)
            }
            deletes.forEach { songs.remove(it) }
        }

        fun byPath(path: String) = songs.values.single { it.path == path }
    }

    private val fs = FakeFs()
    private val store = MemoryStore()
    private var now = 1000L
    private val scanner = LibraryScanner(store, clock = { now }, batchSize = 2)

    @Test
    fun firstScanAddsOnlyAudioFilesRecursively() =
        runTest {
            fs.put("林夏 - 城市晚风.mp3")
            fs.put("流行/周屿 - 春天的信.FLAC")
            fs.put("流行/深/更深/回声.mp3")
            fs.put("流行/cover.jpg")
            fs.put("歌词.lrc")
            fs.put(".hidden/x.mp3")
            val r = scanner.scan(1, fs)
            assertEquals(3, r.added)
            assertEquals(3, store.songs.size)
            val s = store.byPath("林夏 - 城市晚风.mp3")
            assertEquals("城市晚风", s.title)
            assertEquals("林夏", s.artist)
            assertEquals("CSWF", s.titleInitials)
            assertEquals("LX", s.artistInitials)
            assertEquals("FLAC", store.byPath("流行/周屿 - 春天的信.FLAC").format)
            assertEquals("回声", store.byPath("流行/深/更深/回声.mp3").title)
            assertEquals(1000L, s.addedAt)
        }

    @Test
    fun rescanIsIncremental() =
        runTest {
            fs.put("a.mp3")
            fs.put("b.mp3")
            fs.put("c.mp3")
            scanner.scan(1, fs)
            val idB = store.byPath("b.mp3").id
            fs.opened.clear()
            now = 5000L
            fs.put("b.mp3", ByteArray(20), mtime = 2)
            fs.files.remove("c.mp3")
            fs.put("d.mp3")
            val r = scanner.scan(1, fs)
            assertEquals(ScanResult(added = 1, updated = 1, unchanged = 1, removed = 1, failedFiles = 0, failedDirs = emptyList()), r)
            assertEquals(listOf("b.mp3", "d.mp3"), fs.opened)
            assertEquals(idB, store.byPath("b.mp3").id)
            assertEquals("更新不改变入库时间", 1000L, store.byPath("b.mp3").addedAt)
            assertEquals(5000L, store.byPath("d.mp3").addedAt)
        }

    @Test
    fun failedSubdirectoryKeepsItsSongs() =
        runTest {
            fs.put("ok/a.mp3")
            fs.put("nas/b.mp3")
            scanner.scan(1, fs)
            fs.brokenDirs += "nas"
            val r = scanner.scan(1, fs)
            assertEquals(listOf("nas"), r.failedDirs)
            assertEquals(0, r.removed)
            assertEquals(2, store.songs.size)
        }

    @Test
    fun inaccessibleEntriesKeepTheirSongs() =
        runTest {
            fs.put("a.mp3")
            fs.put("私密/b.mp3")
            fs.put("ok/c.mp3")
            scanner.scan(1, fs)
            fs.deniedPaths += setOf("a.mp3", "私密")
            fs.opened.clear()
            val r = scanner.scan(1, fs)
            assertEquals(listOf("a.mp3", "私密"), r.failedDirs)
            assertEquals(0, r.removed)
            assertEquals(3, store.songs.size)
            assertTrue("被拒绝的条目不应尝试读取", fs.opened.isEmpty())
        }

    @Test
    fun failedFileIsSkippedButNotRemoved() =
        runTest {
            fs.put("a.mp3")
            scanner.scan(1, fs)
            fs.put("a.mp3", ByteArray(30), mtime = 9)
            fs.put("b.mp3")
            fs.brokenFiles += setOf("a.mp3", "b.mp3")
            val r = scanner.scan(1, fs)
            assertEquals(2, r.failedFiles)
            assertEquals(0, r.removed)
            assertEquals(listOf("a.mp3"), store.songs.values.map { it.path })
        }

    @Test(expected = IOException::class)
    fun rootFailureThrows() =
        runTest {
            fs.brokenDirs += ""
            scanner.scan(1, fs)
        }

    @Test
    fun scanIsScopedToSourceAndRootPath() =
        runTest {
            store.apply(listOf(store.songsOf(2, "other.mp3")), emptyList())
            fs.put("music/a.mp3")
            fs.put("other/b.mp3")
            val progress = ArrayList<ScanProgress>()
            scanner.scan(1, fs, rootPath = "music") { progress += it }
            assertEquals(
                setOf("other.mp3", "music/a.mp3"),
                store.songs.values
                    .map { it.path }
                    .toSet(),
            )
            assertEquals(listOf(ScanProgress(1, "music/a.mp3")), progress)
            assertTrue(store.songs.values.any { it.sourceId == 2L })
        }

    private fun MemoryStore.songsOf(
        sourceId: Long,
        path: String,
    ) = SongEntity(
        sourceId = sourceId,
        path = path,
        size = 1,
        modifiedMs = 1,
        title = path,
        artist = null,
        album = null,
        durationMs = null,
        format = "MP3",
        titleInitials = "",
        artistInitials = "",
        hasLyrics = false,
        coverOffset = null,
        coverLength = null,
        coverMime = null,
        addedAt = 0,
    )
}
