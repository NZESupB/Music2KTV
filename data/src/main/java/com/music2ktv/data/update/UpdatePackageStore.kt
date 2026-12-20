package com.music2ktv.data.update

import com.music2ktv.engine.update.UpdateAsset
import java.io.File

internal class UpdatePackageStore(
    cacheDir: File,
    private val verifier: ApkSignatureVerifier,
    private val currentVersionCode: Long,
    private val clockMs: () -> Long,
) {
    private val directory = File(cacheDir, UpdateManager.UPDATES_DIR_NAME)

    fun finalFile(asset: UpdateAsset): File = File(directory, sanitizeFileName(asset.name))

    fun partFile(asset: UpdateAsset): File = File(directory, "${sanitizeFileName(asset.name)}.part")

    fun prepare(asset: UpdateAsset) {
        directory.mkdirs()
        val retainedNames = setOf(finalFile(asset).name, partFile(asset).name)
        directory.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in retainedNames) file.delete()
        }
    }

    fun cleanup() {
        if (!directory.exists() || !directory.isDirectory) return
        val now = clockMs()
        directory.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            when {
                file.name.endsWith(".part") -> {
                    if (now - file.lastModified() >= UpdateManager.STALE_PART_TTL_MS) file.delete()
                }
                file.name.endsWith(".apk") -> {
                    val code = verifier.readArchiveVersionCode(file)
                    if (code == null || code <= currentVersionCode) file.delete()
                }
            }
        }
    }

    private fun sanitizeFileName(raw: String): String = raw.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
}
