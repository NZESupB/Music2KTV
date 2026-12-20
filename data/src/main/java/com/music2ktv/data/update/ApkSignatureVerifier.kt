package com.music2ktv.data.update

import java.io.File

interface ApkSignatureVerifier {
    fun verify(
        apkFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String?,
        installedVersionCode: Long,
    ): ApkVerifyResult

    fun readArchiveVersionCode(apkFile: File): Long?
}
