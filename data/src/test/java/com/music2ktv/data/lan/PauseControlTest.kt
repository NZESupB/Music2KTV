package com.music2ktv.data.lan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseControlTest {
    private var playing = true

    private fun send(body: String) {
        Json.parseToJsonElement(body).jsonObject.applyPause(
            pause = { playing = false },
            toggle = { playing = !playing },
        )
    }

    @Test
    fun `two phones pausing from the same playing snapshot leave playback paused`() {
        send("""{"paused":true}""")
        assertFalse(playing)
        send("""{"paused":true}""")
        assertFalse(playing)
    }

    @Test
    fun `legacy requests still toggle playback`() {
        send("{}")
        assertFalse(playing)
        send("{}")
        assertTrue(playing)
    }

    @Test
    fun `a malformed explicit request never toggles playback`() {
        for (value in listOf("false", "null", "1", "\"true\"", "{}", "[]")) {
            assertThrows(IllegalArgumentException::class.java) { send("""{"paused":$value}""") }
            assertTrue(playing)
        }
    }
}
