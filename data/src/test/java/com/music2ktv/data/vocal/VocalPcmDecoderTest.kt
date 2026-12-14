@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.vocal

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InterruptedIOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VocalPcmDecoderTest {
    @Test
    fun `extractor sequential reads reuse one source and seek closes old source`() {
        val factory = MemoryFactory()
        val reader = VocalPcmDecoder.ExtractorSource(factory, "ktv://song/1", { false })
        val output = ByteArray(4)
        try {
            assertEquals(16L, reader.size)
            assertEquals(4, reader.readAt(0L, output, 0, output.size))
            assertArrayEquals(byteArrayOf(0, 1, 2, 3), output)
            assertEquals(4, reader.readAt(4L, output, 0, output.size))
            assertEquals(listOf(0L), factory.openedAt)
            assertEquals(0, factory.closed)
            assertEquals(4, reader.readAt(12L, output, 0, output.size))
            assertArrayEquals(byteArrayOf(12, 13, 14, 15), output)
            assertEquals(listOf(0L, 12L), factory.openedAt)
            assertEquals(1, factory.closed)
            assertEquals(C.RESULT_END_OF_INPUT, reader.readAt(16L, output, 0, output.size))
        } finally {
            reader.close()
        }
        assertEquals(2, factory.closed)
    }

    @Test
    fun `cancellation refuses read before opening a source`() {
        val factory = MemoryFactory()
        val reader = VocalPcmDecoder.ExtractorSource(factory, "ktv://song/1", { true })
        try {
            assertThrows(InterruptedIOException::class.java) { reader.readAt(0, ByteArray(4), 0, 4) }
            assertEquals(emptyList<Long>(), factory.openedAt)
        } finally {
            reader.close()
        }
    }

    @Test
    fun `oversized decode window fails before touching source`() {
        val factory = MemoryFactory()
        assertThrows(IllegalArgumentException::class.java) {
            VocalPcmDecoder.decode(factory, "ktv://song/1", 0, 15_000_001L)
        }
        assertEquals(emptyList<Long>(), factory.openedAt)
    }

    private class MemoryFactory : DataSource.Factory {
        val openedAt = mutableListOf<Long>()
        var closed = 0

        override fun createDataSource(): DataSource =
            object : DataSource {
                private var position = 0
                private var opened = false

                override fun addTransferListener(transferListener: TransferListener) = Unit

                override fun open(dataSpec: DataSpec): Long {
                    position = dataSpec.position.toInt()
                    openedAt += dataSpec.position
                    opened = true
                    return (16 - position).toLong()
                }

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    if (position >= 16) return C.RESULT_END_OF_INPUT
                    val count = minOf(length, 16 - position)
                    repeat(count) { buffer[offset + it] = (position + it).toByte() }
                    position += count
                    return count
                }

                override fun getUri(): Uri = Uri.parse("ktv://song/1")

                override fun close() {
                    if (opened) closed++
                    opened = false
                }
            }
    }
}
