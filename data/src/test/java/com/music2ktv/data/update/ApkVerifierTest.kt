package com.music2ktv.data.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPackageManager
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * 文件与摘要检查运行真实逻辑，PackageManager shadow 仅注入平台解析后的包与签名信息。
 * ZIP 头和证书字节均为测试数据；这些用例不验证真实 APK 解析、签名轮换证明或设备安装。
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    manifest = Config.NONE,
    shadows = [ApkVerifierTest.ArchivePackageManager::class],
)
class ApkVerifierTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var packageManager: ShadowPackageManager
    private lateinit var verifier: ApkVerifier
    private lateinit var apk: File

    @Before
    fun setUp() {
        ArchivePackageManager.archiveFailure = null
        context = RuntimeEnvironment.getApplication()
        packageManager = shadowOf(context.packageManager)
        verifier = ApkVerifier(context)
        apk = temporaryFolder.newFile("update.apk").apply { writeBytes(ZIP_BYTES) }
        installPackage()
        archivePackage()
    }

    @After
    fun tearDown() {
        ArchivePackageManager.archiveFailure = null
    }

    @Test
    fun `missing file is rejected`() {
        assertTrue(apk.delete())
        assertCorrupted("安装包文件不存在")
    }

    @Test
    fun `directory is rejected`() {
        assertTrue(apk.delete())
        assertTrue(apk.mkdir())
        assertCorrupted("安装包文件不存在")
    }

    @Test
    fun `empty file is rejected`() {
        apk.writeBytes(byteArrayOf())
        assertCorrupted("安装包体积异常（0 字节）")
    }

    @Test
    fun `file above size limit is rejected before reading payload`() {
        val length = UpdateClient.MAX_APK_BYTES + 1L
        RandomAccessFile(apk, "rw").use { it.setLength(length) }
        assertCorrupted("安装包体积异常（$length 字节）")
    }

    @Test
    fun `declared size mismatch is rejected`() {
        val expected = apk.length() + 1L
        assertEquals(
            ApkVerifyResult.DigestOrFileCorrupted("安装包大小不匹配（实得 ${apk.length()} / 预期 $expected 字节）"),
            verify(expectedSize = expected),
        )
    }

    @Test
    fun `non ZIP response is rejected despite matching size and digest`() {
        apk.writeText("<html>mirror error</html>")
        assertEquals(ApkVerifyResult.DigestOrFileCorrupted("下载文件不是有效的 APK 安装包"), verify())
    }

    @Test
    fun `truncated ZIP magic is rejected`() {
        apk.writeBytes(ZIP_BYTES.copyOf(3))
        assertCorrupted("下载文件不是有效的 APK 安装包")
    }

    @Test
    fun `incorrect digest is rejected despite compatible package`() {
        assertEquals(
            ApkVerifyResult.DigestOrFileCorrupted("安装包 SHA-256 摘要校验不通过，文件可能损坏或被篡改"),
            verify(expectedSha256 = "0".repeat(64)),
        )
    }

    @Test
    fun `platform archive parse failure is rejected`() {
        packageManager.setPackageArchiveInfo(apk.absolutePath, null)
        assertNull(
            context.packageManager.getPackageArchiveInfo(
                apk.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            ),
        )
        assertCorrupted("无法解析安装包信息，文件可能不完整")
    }

    @Test
    fun `platform archive parser exception is rejected`() {
        ArchivePackageManager.archiveFailure = IllegalArgumentException("测试解析异常")
        assertCorrupted("无法解析安装包信息，文件可能不完整")
    }

    @Test
    fun `different package name is rejected despite matching signer`() {
        archivePackage(packageName = "com.example.other")
        assertEquals(
            ApkVerifyResult.IncompatiblePackage("安装包应用标识不匹配（com.example.other）"),
            verify(),
        )
    }

    @Test
    fun `same version code is rejected`() {
        archivePackage(versionCode = INSTALLED_VERSION)
        assertVersionRejected(INSTALLED_VERSION)
    }

    @Test
    fun `lower version code is rejected`() {
        archivePackage(versionCode = INSTALLED_VERSION - 1L)
        assertVersionRejected(INSTALLED_VERSION - 1L)
    }

    @Test
    fun `matching signer and normalized digest succeed`() {
        assertEquals(
            ApkVerifyResult.Verified(NEXT_VERSION, true, digest()),
            verify(expectedSha256 = "  ${digest().uppercase()}  "),
        )
    }

    @Test
    fun `matching signer without published digest still computes actual digest`() {
        for (expected in listOf(null, "", "  ")) {
            assertEquals(
                ApkVerifyResult.Verified(NEXT_VERSION, false, digest()),
                verify(expectedSha256 = expected),
            )
        }
    }

    @Test
    fun `long version code is compared without truncation`() {
        val archiveVersion = (1L shl 32) + 1L
        archivePackage(versionCode = archiveVersion)
        assertEquals(ApkVerifyResult.Verified(archiveVersion, true, digest()), verify())
        assertVersionRejected(archiveVersion, installedVersion = archiveVersion + 1L)
    }

    @Test
    fun `different signer is rejected even with matching digest`() {
        archivePackage(signers = listOf("other"))
        assertSignatureRejected()
    }

    @Test
    fun `different signer is rejected without published digest`() {
        archivePackage(signers = listOf("other"))
        assertSignatureRejected(expectedSha256 = null)
    }

    @Test
    fun `matching multiple signer sets succeed regardless of ordering`() {
        installPackage(signers = listOf("release", "partner"))
        archivePackage(signers = listOf("partner", "release"))
        assertEquals(ApkVerifyResult.Verified(NEXT_VERSION, true, digest()), verify())
    }

    @Test
    fun `partial overlap between multiple signer sets is rejected`() {
        installPackage(signers = listOf("release", "partner"))
        archivePackage(signers = listOf("release", "other"))
        assertSignatureRejected()
    }

    @Test
    fun `removing a signer is rejected`() {
        installPackage(signers = listOf("release", "partner"))
        assertSignatureRejected()
    }

    @Test
    fun `adding a signer is rejected`() {
        archivePackage(signers = listOf("release", "other"))
        assertSignatureRejected()
    }

    @Test
    fun `missing archive signing info is rejected without legacy fallback`() {
        val info = archivePackage()
        info.signingInfo = null
        assertSignatureRejected()
    }

    @Test
    fun `missing installed signing info is rejected without legacy fallback`() {
        val info = packageInfo(INSTALLED_VERSION)
        info.signingInfo = null
        packageManager.installPackage(info)
        assertSignatureRejected()
    }

    @Test
    fun `empty current signers cannot be replaced by matching history`() {
        archivePackage(signers = emptyList(), history = listOf("release"))
        assertSignatureRejected()
    }

    @Test
    fun `empty installed current signers cannot be replaced by matching history`() {
        installPackage(signers = emptyList(), history = listOf("release"))
        assertSignatureRejected()
    }

    @Test
    fun `missing installed package fails closed`() {
        packageManager.removePackage(context.packageName)
        assertSignatureRejected()
    }

    @Test
    fun `unchanged current signer succeeds after earlier rotation`() {
        installPackage(signers = listOf("current"), history = listOf("old", "current"))
        archivePackage(signers = listOf("current"), history = listOf("old", "current"))
        assertEquals(ApkVerifyResult.Verified(NEXT_VERSION, true, digest()), verify())
    }

    @Test
    fun `old key cannot update an already rotated installation`() {
        installPackage(signers = listOf("current"), history = listOf("old", "current"))
        archivePackage(signers = listOf("old"))
        assertSignatureRejected()
    }

    @Test
    fun `divergent current keys sharing an ancestor are rejected`() {
        installPackage(signers = listOf("current"), history = listOf("old", "current"))
        archivePackage(signers = listOf("other"), history = listOf("old", "other"))
        assertSignatureRejected()
    }

    @Test
    fun `forward rotation is conservatively rejected without platform capability verification`() {
        // 即使 history 表示向前轮换，公开 API 也无法证明旧证书授予了 INSTALLED_DATA 能力。
        installPackage(signers = listOf("old"))
        archivePackage(signers = listOf("current"), history = listOf("old", "current"))
        assertSignatureRejected()
    }

    private fun verify(
        expectedSize: Long = apk.length(),
        expectedSha256: String? = digest(),
        installedVersion: Long = INSTALLED_VERSION,
    ): ApkVerifyResult = verifier.verify(apk, expectedSize, expectedSha256, installedVersion)

    private fun assertCorrupted(reason: String) {
        assertEquals(ApkVerifyResult.DigestOrFileCorrupted(reason), verify(expectedSha256 = null))
    }

    private fun assertVersionRejected(
        archiveVersion: Long,
        installedVersion: Long = INSTALLED_VERSION,
    ) {
        assertEquals(
            ApkVerifyResult.IncompatiblePackage(
                "安装包版本码（$archiveVersion）不高于当前已安装版本（$installedVersion），无法覆盖安装",
            ),
            verify(installedVersion = installedVersion),
        )
    }

    private fun assertSignatureRejected(expectedSha256: String? = digest()) {
        val result = verify(expectedSha256 = expectedSha256)
        assertTrue("预期签名拒绝，实得 $result", result is ApkVerifyResult.IncompatiblePackage)
        assertTrue((result as ApkVerifyResult.IncompatiblePackage).reason.contains("签名与当前版本不一致"))
    }

    private fun installPackage(
        signers: List<String> = listOf("release"),
        history: List<String>? = null,
    ) {
        packageManager.installPackage(packageInfo(INSTALLED_VERSION, signers, history))
    }

    private fun archivePackage(
        versionCode: Long = NEXT_VERSION,
        signers: List<String> = listOf("release"),
        history: List<String>? = null,
        packageName: String = context.packageName,
    ): PackageInfo =
        packageInfo(versionCode, signers, history, packageName).also {
            packageManager.setPackageArchiveInfo(apk.absolutePath, it)
        }

    @Suppress("DEPRECATION")
    private fun packageInfo(
        versionCode: Long,
        signers: List<String> = listOf("release"),
        history: List<String>? = null,
        packageName: String = context.packageName,
    ): PackageInfo =
        PackageInfo().apply {
            this.packageName = packageName
            longVersionCode = versionCode
            signatures = signers.map { Signature(it.toByteArray()) }.toTypedArray()
            signingInfo =
                SigningInfo().also {
                    shadowOf(it).setSignatures(signatures)
                    history?.let { history ->
                        shadowOf(it).setPastSigningCertificates(history.map { Signature(it.toByteArray()) }.toTypedArray())
                    }
                }
        }

    private fun digest(): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(apk.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    // Robolectric 4.16.1 的默认 archive shadow 仅覆盖 int flags 重载，补上 API 33+ 的入口。
    @Implements(PackageManager::class)
    class ArchivePackageManager : ShadowPackageManager() {
        companion object {
            var archiveFailure: RuntimeException? = null

            @JvmStatic
            @Implementation(minSdk = 33)
            fun getPackageArchiveInfo(
                archiveFilePath: String,
                flags: PackageManager.PackageInfoFlags,
            ): PackageInfo? {
                archiveFailure?.let { throw it }
                return ArchivePackageManager().getShadowPackageArchiveInfo(archiveFilePath, flags.value.toInt())
            }
        }
    }

    private companion object {
        const val INSTALLED_VERSION = 6L
        const val NEXT_VERSION = 7L
        val ZIP_BYTES = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x01, 0x02, 0x03, 0x04)
    }
}
