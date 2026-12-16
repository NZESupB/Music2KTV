package com.music2ktv

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.music2ktv.data.vocal.SherpaSeparator
import com.music2ktv.data.vocal.VocalModelRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class VocalFirstInstallTest {
    @Test
    fun downloadExtractVerifyAndInferFromEmptyDirectory() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(target.cacheDir, "vocal-install-${System.nanoTime()}")
        val isolated =
            object : ContextWrapper(target) {
                override fun getFilesDir(): File = directory
            }
        try {
            val models = VocalModelRepository(isolated)
            var downloaded = 0L
            val installed = runBlocking { models.ensureReady { bytes, _ -> downloaded = bytes } }
            assertTrue(downloaded > 0)
            assertEquals(installed, runBlocking { models.ensureReady { _, _ -> error("不应重复下载") } })
            val input = FloatArray(52_411) { (0.2 * sin(2 * PI * 440 * it / 44_100)).toFloat() }
            SherpaSeparator(installed).use { separator ->
                val result = separator.separate(input, input)
                assertEquals(2, result.size)
                result.forEach { channel ->
                    assertEquals(input.size, channel.size)
                    assertTrue(channel.all(Float::isFinite))
                    assertTrue(channel.any { it != 0f })
                }
            }
        } finally {
            check(directory.deleteRecursively())
        }
    }
}
