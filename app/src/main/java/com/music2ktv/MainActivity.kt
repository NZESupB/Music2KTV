package com.music2ktv

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import com.music2ktv.ui.AppShell
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.theme.Music2KtvTheme

/** 唯一 Activity；界面全部在 [AppShell] 内用 Compose 切换。 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val pm = LocalContext.current.packageManager
            val isTouch =
                pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
                    !pm.hasSystemFeature("android.software.leanback")
            CompositionLocalProvider(LocalIsTouch provides isTouch) {
                Music2KtvTheme { AppShell() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val container = (application as Music2KtvApp).container
        container.storage.refresh()
        // 仅在 Activity 回到前台后按设置拉起，遵守 Android 12+ 后台禁止启动前台服务的限制
        if (container.preferences.state.value.lanAutoStart) {
            container.lan.start()
        }
    }

    override fun onStop() {
        (application as Music2KtvApp).container.microphone.stop()
        super.onStop()
    }
}
