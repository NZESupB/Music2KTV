package com.music2ktv.data.lyrics

import com.music2ktv.data.core.HttpClients
import com.music2ktv.engine.lyrics.LyricCandidate
import com.music2ktv.engine.lyrics.LyricDocument
import com.music2ktv.engine.lyrics.SongQuery
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class OnlineLyrics(
    client: OkHttpClient =
        HttpClients
            .shared()
            .newBuilder()
            .callTimeout(10, TimeUnit.SECONDS)
            .build(),
    userAgent: String = "Music2KTV",
    netease: String = "https://music.163.com/",
    qq: String = "https://c.y.qq.com/",
    lrclib: String = "https://lrclib.net/",
    providers: List<LyricProvider>? = null,
) {
    private val providers =
        (
            providers ?: listOf(
                NeteaseLyricProvider(LyricHttpTransport(client, userAgent, netease, "https://music.163.com/")),
                QqLyricProvider(LyricHttpTransport(client, userAgent, qq, "https://y.qq.com/")),
                LrclibLyricProvider(LyricHttpTransport(client, userAgent, lrclib, null)),
            )
        ).also { adapters ->
            require(adapters.all { it.id.isNotBlank() } && adapters.map { it.id }.distinct().size == adapters.size) { "歌词来源标识必须非空且唯一" }
        }.associateBy { it.id }

    fun search(
        provider: String,
        query: SongQuery,
    ): List<LyricCandidate> = (providers[provider] ?: throw IllegalArgumentException("未知歌词来源：$provider")).search(query)

    fun fetch(candidate: LyricCandidate): LyricDocument? = providers[candidate.provider]?.fetch(candidate)
}
