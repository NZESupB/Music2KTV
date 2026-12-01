package com.music2ktv.ui.components

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.music2ktv.data.source.StorageVolumes

/**
 * 本地/U 盘读取权限。Android 7–10 为运行时读取权限；11+ 需要「所有文件访问」，
 * 部分电视系统没有该设置页，此时 [StoragePermissionState.request] 返回 false，需用 adb 授权：
 * `adb shell appops set <包名> MANAGE_EXTERNAL_STORAGE allow`。
 */
class StoragePermissionState internal constructor(
    private val grantedState: MutableState<Boolean>,
    private val launch: () -> Boolean,
) {
    val granted: Boolean get() = grantedState.value

    internal fun refresh(context: Context) {
        grantedState.value = StorageVolumes.hasAccess(context)
    }

    /** 打开授权界面；返回 false 表示系统没有对应设置页。 */
    fun request(): Boolean = launch()
}

@Composable
fun rememberStoragePermission(): StoragePermissionState {
    val context = LocalContext.current
    val granted = remember { mutableStateOf(StorageVolumes.hasAccess(context)) }
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted.value = it }
    val state =
        remember {
            StoragePermissionState(granted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    openAllFilesAccessSettings(context)
                } else {
                    legacy.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                    true
                }
            }
        }
    // 从系统设置页返回时刷新
    LifecycleResumeEffect(Unit) {
        state.refresh(context)
        onPauseOrDispose { }
    }
    return state
}

private fun openAllFilesAccessSettings(context: Context): Boolean {
    val intents =
        listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
        )
    for (intent in intents) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        } catch (_: ActivityNotFoundException) {
            continue
        }
    }
    return false
}
