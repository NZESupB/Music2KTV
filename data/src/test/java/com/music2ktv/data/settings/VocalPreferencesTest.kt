package com.music2ktv.data.settings

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VocalPreferencesTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `vocal mode survives preferences recreation and disabling preserves selected strength`() {
        val preferences = Preferences(context)
        assertFalse(preferences.state.value.vocalCut)
        assertEquals(1f, preferences.state.value.vocalCutStrength)

        preferences.vocalCutStrength(0.75f)
        preferences.vocalCut(true)
        val restored = Preferences(context)
        assertTrue(restored.state.value.vocalCut)
        assertEquals(0.75f, restored.state.value.vocalCutStrength)

        restored.vocalCut(false)
        val disabled = Preferences(context).state.value
        assertFalse(disabled.vocalCut)
        assertEquals(0.75f, disabled.vocalCutStrength)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `unsupported strength is rejected rather than silently selecting another mode`() {
        Preferences(context).vocalCutStrength(Float.NaN)
    }
}
