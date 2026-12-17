package com.music2ktv

import android.app.UiModeManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.music2ktv.ui.AppShell
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.theme.Music2KtvTheme
import kotlinx.coroutines.delay

/** 唯一 Activity；界面全部在 [AppShell] 内用 Compose 切换。 */
class MainActivity : ComponentActivity() {
    private val isTouchDevice: Boolean by lazy {
        val uiMode = getSystemService(UiModeManager::class.java)?.currentModeType
        val isTv =
            uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
                packageManager.hasSystemFeature("android.software.leanback") ||
                @Suppress("DEPRECATION")
                packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        !isTv && packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveFullscreen()
        setContent {
            if (isTouchDevice) {
                val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                var wasImeVisible by remember { mutableStateOf(false) }
                LaunchedEffect(imeVisible) {
                    if (wasImeVisible && !imeVisible) {
                        window.decorView.post { applyImmersiveFullscreen() }
                        // 等待部分系统版本输入法退出动画结束后再补一次，避免导航栏残留
                        delay(160)
                        if (hasWindowFocus()) applyImmersiveFullscreen()
                    }
                    wasImeVisible = imeVisible
                }
            }
            CompositionLocalProvider(LocalIsTouch provides isTouchDevice) {
                Music2KtvTheme { AppShell() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        val container = (application as Music2KtvApp).container
        container.storage.refresh()
        // 仅在 Activity 回到前台后按设置拉起，遵守 Android 12+ 后台禁止启动前台服务的限制
        if (container.preferences.state.value.lanAutoStart) {
            container.lan.start()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    override fun onStop() {
        (application as Music2KtvApp).container.microphone.stop()
        super.onStop()
    }

    private fun applyImmersiveFullscreen() {
        if (!isTouchDevice) return
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
