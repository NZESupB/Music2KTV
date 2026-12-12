package com.music2ktv.data.vocal

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VocalModelRepositoryTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `hash failure never exposes model directory and removes temporary files`() =
        runBlocking {
            val root = temporary.newFolder("models")
            val repository = VocalModelRepository(root, client(200), "https://model.test/model")
            val failure = runCatching { repository.ensureReady() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(failure!!.message!!.contains("校验失败"))
            assertFalse(root.resolve(VocalModelRepository.MODEL_VERSION).exists())
            assertEquals(emptyList<String>(), root.listFiles()!!.map { it.name })
        }

    @Test
    fun `http failure preserves reason and removes partial download`() =
        runBlocking {
            val root = temporary.newFolder("models")
            val repository = VocalModelRepository(root, client(403), "https://model.test/model")
            val failure = runCatching { repository.ensureReady() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(failure!!.message!!.contains("HTTP 403"))
            assertEquals(emptyList<String>(), root.listFiles()!!.map { it.name })
        }

    private fun client(code: Int): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                Response
                    .Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("test")
                    .body("invalid model archive".toResponseBody())
                    .build()
            }.build()
}
