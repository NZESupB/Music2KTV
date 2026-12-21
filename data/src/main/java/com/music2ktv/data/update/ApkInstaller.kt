package com.music2ktv.data.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * 封装 Android 8+ 未知来源安装权限检查/跳转（含精简 TV ROM 回退）与 `FileProvider` 安全调起系统安装器。
 */
internal open class ApkInstaller(
    private val context: Context,
) : AppInstaller {
    override fun canRequestPackageInstalls(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    /**
     * 打开系统「允许安装未知应用」授权页；部分精简 TV ROM 裁剪了独立入口时自动回退至应用详情页。
     *
     * @return true 表示已成功拉起系统设置页；false 表示系统无可用设置入口。
     */
    override fun openUnknownSourcesSettings(): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val primary =
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (tryStartActivity(primary)) return true
        }
        val fallback =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        return tryStartActivity(fallback)
    }

    /**
     * 通过 `FileProvider`（绝不暴露 `file://` URI）调起系统包安装器。
     *
     * @return null 表示拉起成功；非空字符串为可读错误提示。
     */
    override fun launchInstall(apkFile: File): String? {
        if (!apkFile.exists()) return "安装包文件不存在，请重新下载"
        val uri =
            try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            } catch (e: Exception) {
                return "无法生成安装包访问路径：${e.message ?: e.javaClass.simpleName}"
            }
        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        return try {
            context.startActivity(intent)
            null
        } catch (_: ActivityNotFoundException) {
            "当前系统未找到安装包安装器，请通过文件管理器或 ADB 手动安装"
        } catch (e: SecurityException) {
            "系统拒绝调起安装器（请确认已允许安装未知应用）：${e.message}"
        }
    }

    private fun tryStartActivity(intent: Intent): Boolean =
        try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }

    companion object {
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    }
}
