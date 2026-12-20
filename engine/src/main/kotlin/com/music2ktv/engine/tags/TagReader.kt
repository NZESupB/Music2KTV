package com.music2ktv.engine.tags

import com.music2ktv.engine.io.CachedSource
import com.music2ktv.engine.io.RandomAccessSource
import java.io.ByteArrayOutputStream
import java.io.EOFException

/** 标签读取入口：按文件魔数分派，并在标题/歌手缺失时回退到文件名解析。 */
object TagReader {
    fun read(
        source: RandomAccessSource,
        fileName: String,
    ): AudioTags {
        val src = CachedSource(source)
        val id3 = Id3Reader.tagSize(src)
        val tags =
            when {
                FlacReader.isFlac(src, 0) -> FlacReader.read(src, 0)
                // 少数 FLAC 前面带 ID3v2 标签
                id3 > 0 && FlacReader.isFlac(src, id3) -> FlacReader.read(src, id3)
                id3 > 0 || fileName.endsWith(".mp3", ignoreCase = true) -> Id3Reader.read(src)
                else -> AudioTags(AudioFormat.UNKNOWN)
            }
        val fallback = FileNameParser.parse(fileName)
        return tags.copy(
            title = tags.title?.takeIf { it.isNotBlank() } ?: fallback.title,
            artist = tags.artist?.takeIf { it.isNotBlank() } ?: fallback.artist,
        )
    }

    /** 按 [CoverRef] 顺序直读封面字节（按实读增长不预分配大数组，避免 64KiB 向下对齐浪费）。 */
    fun readCover(
        source: RandomAccessSource,
        ref: CoverRef,
    ): ByteArray {
        require(ref.offset >= 0L && ref.length >= 0) { "非法封面范围：offset=${ref.offset} length=${ref.length}" }
        val out = ByteArrayOutputStream(minOf(ref.length, COVER_CHUNK_BYTES))
        val chunk = ByteArray(minOf(ref.length, COVER_CHUNK_BYTES).coerceAtLeast(1))
        var done = 0
        while (done < ref.length) {
            val want = minOf(chunk.size, ref.length - done)
            val n = source.read(ref.offset + done, chunk, 0, want)
            if (n <= 0) break
            out.write(chunk, 0, n)
            done += n
        }
        if (done < ref.length) {
            throw EOFException("封面读取越界：offset=${ref.offset} length=${ref.length} 实得=$done")
        }
        return out.toByteArray()
    }

    private const val COVER_CHUNK_BYTES = 64 * 1024
}

internal data class ParsedName(
    val title: String,
    val artist: String?,
)

/** 文件名规则：`歌手 - 歌名`，去掉序号前缀和扩展名。 */
internal object FileNameParser {
    private val trackNo = Regex("""^\s*\d{1,3}\s*[.\-_、]\s*""")
    private val separators = listOf(" - ", " – ", " — ", "-", "_")

    fun parse(fileName: String): ParsedName {
        val base =
            fileName
                .substringAfterLast('/')
                .substringBeforeLast('.')
                .replace(trackNo, "")
                .trim()
        for (sep in separators) {
            val i = base.indexOf(sep)
            if (i > 0 && i + sep.length < base.length) {
                return ParsedName(title = base.substring(i + sep.length).trim(), artist = base.substring(0, i).trim())
            }
        }
        return ParsedName(title = base, artist = null)
    }
}
