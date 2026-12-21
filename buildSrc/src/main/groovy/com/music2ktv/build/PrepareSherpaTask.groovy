package com.music2ktv.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

import java.net.URI
import java.net.URLConnection
import java.security.MessageDigest
import java.util.zip.ZipFile

@CacheableTask
abstract class PrepareSherpaTask extends DefaultTask {
    @Input
    abstract Property<String> getArchiveUrl()

    @Input
    abstract Property<String> getArchiveSha256()

    @Input
    abstract ListProperty<String> getSupportedAbis()

    @OutputFile
    abstract RegularFileProperty getArchiveFile()

    @OutputDirectory
    abstract DirectoryProperty getExtractedDirectory()

    @TaskAction
    void prepare() {
        File archive = archiveFile.get().asFile
        File destination = archive.parentFile
        destination.mkdirs()

        if (!archive.isFile() || digest(archive) != archiveSha256.get()) {
            File temporary = new File(destination, "download.part")
            try {
                URLConnection connection = new URI(archiveUrl.get()).toURL().openConnection()
                connection.connectTimeout = 30_000
                connection.readTimeout = 30_000
                connection.inputStream.withCloseable { input ->
                    temporary.withOutputStream { output -> input.transferTo(output) }
                }
                if (digest(temporary) != archiveSha256.get()) {
                    throw new GradleException("sherpa-onnx AAR SHA-256 不匹配")
                }
                if (archive.exists() && !archive.delete()) {
                    throw new GradleException("无法替换 sherpa-onnx AAR")
                }
                if (!temporary.renameTo(archive)) {
                    throw new GradleException("无法提交 sherpa-onnx AAR")
                }
            } finally {
                temporary.delete()
            }
        }

        File extracted = extractedDirectory.get().asFile
        extracted.mkdirs()
        new ZipFile(archive).withCloseable { zip ->
            supportedAbis.get().each { abi ->
                ["libsherpa-onnx-c-api.so", "libonnxruntime.so"].each { name ->
                    String path = "jni/${abi}/${name}"
                    def entry = zip.getEntry(path)
                    if (entry == null) throw new GradleException("sherpa-onnx AAR 缺少 ${path}")
                    File output = new File(extracted, "${abi}/${name}")
                    output.parentFile.mkdirs()
                    zip.getInputStream(entry).withCloseable { input ->
                        output.withOutputStream { target -> input.transferTo(target) }
                    }
                }
            }
        }
    }

    private static String digest(File file) {
        MessageDigest hash = MessageDigest.getInstance("SHA-256")
        file.withInputStream { input ->
            byte[] buffer = new byte[64 * 1024]
            int count
            while ((count = input.read(buffer)) >= 0) hash.update(buffer, 0, count)
        }
        hash.digest().collect { String.format("%02x", it & 0xff) }.join()
    }
}
