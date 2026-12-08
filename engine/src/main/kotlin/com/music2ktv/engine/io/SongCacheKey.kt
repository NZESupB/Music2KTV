package com.music2ktv.engine.io

/**
 * 播放磁盘缓存的稳定 key：由播放地址派生，忽略每次打开都变化的加载令牌。
 *
 * 地址形如 `ktv://song/{歌曲id}?load={令牌}&v={大小}x{修改时间}`；版本标签随文件内容变化，
 * 因此内容被替换（大小或修改时间不同）时会换 key，不会读到过期缓存。
 */
object SongCacheKey {
    const val SCHEME_PREFIX = "ktv://song/"

    /** [key] 用于缓存寻址，[contentBytes] 为该版本的文件长度（未知时为 -1）。 */
    data class Descriptor(
        val key: String,
        val contentBytes: Long,
    )

    /** 由文件大小与修改时间生成内容版本标签。 */
    fun version(
        size: Long,
        modifiedMs: Long,
    ): String = "${size}x$modifiedMs"

    /** 由歌曲与内容版本生成缓存 key，与 [describe] 对同一地址得出的一致。 */
    fun keyFor(
        songId: Long,
        size: Long,
        modifiedMs: Long,
    ): String = "song-$songId@${version(size, modifiedMs)}"

    /** 派生缓存描述；不是本应用播放地址或缺少版本标签时返回 null（此时不缓存）。 */
    fun describe(uri: String): Descriptor? {
        if (!uri.startsWith(SCHEME_PREFIX)) return null
        val rest = uri.substring(SCHEME_PREFIX.length)
        val id = rest.substringBefore('?').takeIf { part -> part.isNotEmpty() && part.all(Char::isDigit) } ?: return null
        val versionTag =
            rest.substringAfter('?', "").split('&').firstNotNullOfOrNull { param ->
                val idx = param.indexOf('=')
                if (idx > 0 && param.substring(0, idx) == "v") param.substring(idx + 1).takeIf { it.isNotEmpty() } else null
            } ?: return null
        return Descriptor(key = "song-$id@$versionTag", contentBytes = versionTag.substringBefore('x').toLongOrNull() ?: -1L)
    }

    /**
     * 请求携带的版本是否仍是当前文件版本。
     *
     * 播放地址里的 `v=<size>x<mtime>` 在开播时固定；若期间文件被替换并重扫（同一 songId 换了
     * size/mtime），继续用旧地址读新文件就会把 B 的字节写进 A 的缓存 key。因此打开时必须比对，
     * 不一致就明确中止而不是混流。
     */
    fun matches(
        uri: String,
        size: Long,
        modifiedMs: Long,
    ): Boolean {
        if (!uri.startsWith(SCHEME_PREFIX)) return true
        val descriptor = describe(uri) ?: return true
        val expectedTag =
            uri.substringAfter('?', "").split('&').firstNotNullOfOrNull { param ->
                val idx = param.indexOf('=')
                if (idx > 0 && param.substring(0, idx) == "v") param.substring(idx + 1) else null
            } ?: return true
        return descriptor.contentBytes == size && expectedTag == version(size, modifiedMs)
    }
}
