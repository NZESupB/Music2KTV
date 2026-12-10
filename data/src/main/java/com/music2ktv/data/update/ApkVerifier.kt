package com.music2ktv.data.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** APK 四重完整性与签名校验结果。 */
sealed interface ApkVerifyResult {
    data class Verified(
        val archiveVersionCode: Long,
        val verifiedByDigest: Boolean,
        val actualSha256: String,
    ) : ApkVerifyResult

    /** 摘要或文件损坏（允许删除坏包后切换下一镜像重下）。 */
    data class DigestOrFileCorrupted(
        val reason: String,
    ) : ApkVerifyResult

    /** 签名证书或包名/版本码不兼容（不可通过换镜像解决，需明确提示用户）。 */
    data class IncompatiblePackage(
        val reason: String,
    ) : ApkVerifyResult
}

/**
 * APK 四重校验器：
 * 1. 非空、体积与 ZIP 魔数 `50 4B 03 04`；
 * 2. 流式 SHA-256 常量时间比对（优先 GitHub API 原生 `assets[].digest`）；
 * 3. `PackageManager.getPackageArchiveInfo` 校验包名一致且 `archiveVersionCode > installedVersionCode`；
 * 4. 当前签名者的 SHA-256 指纹集合与已安装应用完全比对（防恶意镜像同时伪造 JSON 与 APK）。
 * 公开 SigningInfo 不暴露轮换证书的安装授权能力，因此暂不接受当前签名者发生变化的轮换；
 * 历史证书交集无法证明可覆盖安装，也不能用于放行旧密钥或共享祖先的分叉。
 */
internal open class ApkVerifier(
    private val context: Context,
) {
    open fun verify(
        apkFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String?,
        installedVersionCode: Long,
    ): ApkVerifyResult {
        if (!apkFile.exists() || !apkFile.isFile) {
            return ApkVerifyResult.DigestOrFileCorrupted("安装包文件不存在")
        }
        val length = apkFile.length()
        if (length <= 0L || length > UpdateClient.MAX_APK_BYTES) {
            return ApkVerifyResult.DigestOrFileCorrupted("安装包体积异常（$length 字节）")
        }
        if (expectedSizeBytes > 0L && length != expectedSizeBytes) {
            return ApkVerifyResult.DigestOrFileCorrupted("安装包大小不匹配（实得 $length / 预期 $expectedSizeBytes 字节）")
        }
        if (!hasZipMagic(apkFile)) {
            return ApkVerifyResult.DigestOrFileCorrupted("下载文件不是有效的 APK 安装包")
        }

        val actualSha256 =
            try {
                sha256File(apkFile)
            } catch (e: Exception) {
                return ApkVerifyResult.DigestOrFileCorrupted("计算安装包摘要失败：${e.message}")
            }

        val normalizedExpected = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val verifiedByDigest = normalizedExpected != null
        if (normalizedExpected != null) {
            val expectedBytes = normalizedExpected.toByteArray(Charsets.US_ASCII)
            val actualBytes = actualSha256.lowercase().toByteArray(Charsets.US_ASCII)
            if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
                return ApkVerifyResult.DigestOrFileCorrupted("安装包 SHA-256 摘要校验不通过，文件可能损坏或被篡改")
            }
        }

        val archiveInfo =
            readArchivePackageInfo(apkFile)
                ?: return ApkVerifyResult.DigestOrFileCorrupted("无法解析安装包信息，文件可能不完整")

        if (archiveInfo.packageName != context.packageName) {
            return ApkVerifyResult.IncompatiblePackage("安装包应用标识不匹配（${archiveInfo.packageName}）")
        }
        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
        if (archiveVersionCode <= installedVersionCode) {
            return ApkVerifyResult.IncompatiblePackage(
                "安装包版本码（$archiveVersionCode）不高于当前已安装版本（$installedVersionCode），无法覆盖安装",
            )
        }

        val installedCerts = readInstalledCertFingerprints()
        val archiveCerts = extractCertFingerprints(archiveInfo)
        if (installedCerts.isEmpty() || archiveCerts.isEmpty() || archiveCerts != installedCerts) {
            return ApkVerifyResult.IncompatiblePackage(
                "安装包签名与当前版本不一致（需使用同签名版本；签名轮换暂不支持自动更新）",
            )
        }

        return ApkVerifyResult.Verified(
            archiveVersionCode = archiveVersionCode,
            verifiedByDigest = verifiedByDigest,
            actualSha256 = actualSha256,
        )
    }

    /** 仅读取本地 APK 的 versionCode，供冷启动缓存清理判断旧版安装包。 */
    open fun readArchiveVersionCode(apkFile: File): Long? {
        val info = readArchivePackageInfo(apkFile) ?: return null
        if (info.packageName != context.packageName) return null
        return PackageInfoCompat.getLongVersionCode(info)
    }

    @Suppress("DEPRECATION")
    private fun readArchivePackageInfo(apkFile: File): PackageInfo? {
        val pm = context.packageManager
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun readInstalledCertFingerprints(): Set<String> {
        val pm = context.packageManager
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
        val info =
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
                } else {
                    pm.getPackageInfo(context.packageName, flags)
                }
            }.getOrNull() ?: return emptySet()
        return extractCertFingerprints(info)
    }

    @Suppress("DEPRECATION")
    private fun extractCertFingerprints(info: PackageInfo): Set<String> {
        val rawSigs =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }
            } else {
                info.signatures?.map { it.toByteArray() }
            }
        if (rawSigs.isNullOrEmpty()) return emptySet()
        return rawSigs.map(::sha256Bytes).toSet()
    }

    private fun hasZipMagic(file: File): Boolean =
        runCatching {
            FileInputStream(file).use { input ->
                val header = ByteArray(4)
                val n = input.read(header)
                n == 4 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        }.getOrDefault(false)

    companion object {
        fun sha256File(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(32 * 1024)
            FileInputStream(file).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) md.update(buf, 0, n)
                }
            }
            return md.digest().toHex()
        }

        fun sha256Bytes(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

        private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}
