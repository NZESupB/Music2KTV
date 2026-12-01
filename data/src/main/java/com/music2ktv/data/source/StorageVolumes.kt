package com.music2ktv.data.source

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import java.io.File

/** 可扫描的存储卷（内部存储、U 盘、SD 卡）。 */
data class StorageVolumeInfo(
    val label: String,
    val path: String,
    val removable: Boolean,
)

object StorageVolumes {
    /** 共享存储访问权限，UI 与扫描入口使用同一判断。 */
    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    /**
     * 通过各卷上的应用专属目录（`<卷>/Android/data/<包名>/files`）反推卷根目录，
     * 只用公开 API，Android 7 起可用，不依赖 `StorageVolume.getPath` 等隐藏接口。
     */
    fun list(context: Context): List<StorageVolumeInfo> {
        val primary = Environment.getExternalStorageDirectory().absolutePath
        val roots =
            context
                .getExternalFilesDirs(null)
                .filterNotNull()
                .mapNotNull { dir -> dir.absolutePath.substringBefore("/Android/data/", "").ifEmpty { null } }
                .distinct()
        return roots
            .filter { File(it).canRead() }
            .map { root ->
                if (root == primary) {
                    StorageVolumeInfo("内部存储", root, removable = false)
                } else {
                    StorageVolumeInfo("U 盘 / 存储卡（${root.substringAfterLast('/')}）", root, removable = true)
                }
            }
    }
}
