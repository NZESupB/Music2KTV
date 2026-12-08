package com.music2ktv.data.library

import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.source.FsEntry
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.SourceReadIntent
import com.music2ktv.engine.tags.AudioFormat
import com.music2ktv.engine.tags.TagReader
import com.music2ktv.engine.text.Pinyin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** 扫描比对所需的已入库信息。 */
data class KnownSong(
    val id: Long,
    val path: String,
    val size: Long,
    val modifiedMs: Long,
    val addedAt: Long,
)

/** 扫描器写库接口；生产实现为 Room，测试用内存实现。 */
interface SongStore {
    suspend fun known(sourceId: Long): List<KnownSong>

    suspend fun apply(
        upserts: List<SongEntity>,
        deletes: List<Long>,
    )
}

data class ScanProgress(
    val scannedFiles: Int,
    val currentPath: String,
)

data class ScanResult(
    val added: Int,
    val updated: Int,
    val unchanged: Int,
    val removed: Int,
    /** 读取失败、本次跳过（库中已有记录保留）的文件。 */
    val failedFiles: Int,
    /** 无法列出的子目录及被拒绝访问的条目（这些位置本身及其下已有歌曲不会被删除）。 */
    val failedDirs: List<String>,
)

/**
 * 增量扫描：遍历数据源中的 mp3/flac，按 `路径 + 大小 + 修改时间` 判断是否需要重新读取标签，
 * 删除已不存在的歌曲。根目录无法列出时抛 [IOException]；子目录、被拒绝访问的条目或单个文件失败只计数不中断。
 */
class LibraryScanner(
    private val store: SongStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val batchSize: Int = 100,
) {
    suspend fun scan(
        sourceId: Long,
        fs: SourceFs,
        rootPath: String = "",
        onProgress: (ScanProgress) -> Unit = {},
    ): ScanResult {
        val known = store.known(sourceId).associateBy { it.path }
        val seen = HashSet<String>()
        val failedDirs = ArrayList<String>()
        val pending = ArrayList<SongEntity>()
        var added = 0
        var updated = 0
        var unchanged = 0
        var failedFiles = 0
        var scanned = 0

        suspend fun flush() {
            if (pending.isNotEmpty()) {
                store.apply(pending.toList(), emptyList())
                pending.clear()
            }
        }

        val stack = ArrayDeque<Pair<String, Int>>()
        stack.addLast(rootPath to 0)
        while (stack.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (dir, depth) = stack.removeLast()
            val entries =
                try {
                    fs.list(dir)
                } catch (e: IOException) {
                    if (dir == rootPath) throw e
                    failedDirs += dir
                    continue
                }
            for (entry in entries.sortedBy { it.name }) {
                if (entry.name.startsWith(".")) continue
                if (!entry.accessible) {
                    failedDirs += entry.path
                    continue
                }
                if (entry.isDirectory) {
                    if (depth < MAX_DEPTH) stack.addLast(entry.path to depth + 1)
                    continue
                }
                if (entry.name.substringAfterLast('.', "").lowercase() !in EXTENSIONS) continue
                currentCoroutineContext().ensureActive()
                seen += entry.path
                scanned++
                onProgress(ScanProgress(scanned, entry.path))
                val old = known[entry.path]
                if (old != null && old.size == entry.size && old.modifiedMs == entry.modifiedMs) {
                    unchanged++
                    continue
                }
                val song =
                    try {
                        readSong(sourceId, fs, entry, old)
                    } catch (e: IOException) {
                        failedFiles++
                        continue
                    }
                pending += song
                if (old == null) added++ else updated++
                if (pending.size >= batchSize) flush()
            }
        }
        flush()

        val removedIds =
            known.values
                .filter { it.path !in seen && failedDirs.none { dir -> isUnder(it.path, dir) } }
                .map { it.id }
        if (removedIds.isNotEmpty()) store.apply(emptyList(), removedIds)
        return ScanResult(added, updated, unchanged, removedIds.size, failedFiles, failedDirs)
    }

    private fun readSong(
        sourceId: Long,
        fs: SourceFs,
        entry: FsEntry,
        old: KnownSong?,
    ): SongEntity {
        val tags = fs.openRandomAccess(entry.path, entry.size, SourceReadIntent.METADATA).use { TagReader.read(it, entry.name) }
        val title =
            tags.title
                ?.trim()
                .orEmpty()
                .ifEmpty { entry.name.substringBeforeLast('.') }
        val artist = tags.artist?.trim()?.ifEmpty { null }
        val format =
            when (tags.format) {
                AudioFormat.UNKNOWN -> entry.name.substringAfterLast('.').uppercase()
                else -> tags.format.name
            }
        return SongEntity(
            id = old?.id ?: 0,
            sourceId = sourceId,
            path = entry.path,
            size = entry.size,
            modifiedMs = entry.modifiedMs,
            title = title,
            artist = artist,
            album = tags.album?.trim()?.ifEmpty { null },
            durationMs = tags.durationMs,
            format = format,
            titleInitials = Pinyin.initials(title),
            artistInitials = artist?.let(Pinyin::initials).orEmpty(),
            hasLyrics = !tags.lyricsText.isNullOrBlank() || tags.syncedLyrics != null,
            coverOffset = tags.cover?.offset,
            coverLength = tags.cover?.length,
            coverMime = tags.cover?.mime,
            addedAt = old?.addedAt ?: clock(),
        )
    }

    private fun isUnder(
        path: String,
        dir: String,
    ) = dir.isEmpty() || path == dir || path.startsWith("$dir/")

    companion object {
        val EXTENSIONS = setOf("mp3", "flac")
        const val MAX_DEPTH = 16
    }
}
