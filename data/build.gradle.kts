import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

// 原生制品留在 build/，固定版本与摘要保证本地、CI 使用同一份公开上游库。
val sherpaRoot = layout.buildDirectory.dir("sherpa-onnx/2.0.4")
val prepareSherpa by tasks.registering {
    val destination = sherpaRoot.get().asFile
    outputs.dir(destination.resolve("jni"))
    doLast {
        destination.mkdirs()
        val archive = destination.resolve("sherpa-onnx-2.0.4.aar")
        val expected = "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"

        fun digest(file: File): String =
            MessageDigest.getInstance("SHA-256").let { hash ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var count = input.read(buffer)
                    while (count >= 0) {
                        hash.update(buffer, 0, count)
                        count = input.read(buffer)
                    }
                }
                hash.digest().joinToString("") { "%02x".format(it) }
            }
        if (!archive.isFile || digest(archive) != expected) {
            val temporary = destination.resolve("download.part")
            try {
                URI(
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar",
                ).toURL()
                    .openConnection()
                    .apply {
                        connectTimeout = 30_000
                        readTimeout = 30_000
                    }.getInputStream()
                    .use { input -> temporary.outputStream().use { output -> input.copyTo(output) } }
                check(digest(temporary) == expected) { "sherpa-onnx AAR SHA-256 不匹配" }
                check(temporary.renameTo(archive)) { "无法提交 sherpa-onnx AAR" }
            } finally {
                temporary.delete()
            }
        }
        ZipFile(archive).use { zip ->
            listOf("arm64-v8a", "armeabi-v7a").forEach { abi ->
                listOf("libsherpa-onnx-c-api.so", "libonnxruntime.so").forEach { name ->
                    val path = "jni/$abi/$name"
                    val entry = checkNotNull(zip.getEntry(path)) { "sherpa-onnx AAR 缺少 $path" }
                    val output = destination.resolve(path)
                    output.parentFile.mkdirs()
                    zip.getInputStream(entry).use { input -> output.outputStream().use { target -> input.copyTo(target) } }
                }
            }
        }
    }
}

android {
    namespace = "com.music2ktv.data"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 24
        ndk {
            abiFilters += setOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DSHERPA_ROOT=${sherpaRoot.get().asFile.absolutePath}"
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(prepareSherpa)
}

kotlin {
    jvmToolchain(17)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    api(project(":engine"))
    implementation(libs.androidx.core.ktx)
    api(libs.kotlinx.coroutines.android)
    api(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.okhttp)
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation(libs.smbj)
    api(libs.media3.exoplayer)
    api(libs.media3.session)
    api(libs.media3.datasource)
    implementation(libs.media3.database)
    implementation(libs.media3.ffmpeg)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.nanohttpd)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
}
