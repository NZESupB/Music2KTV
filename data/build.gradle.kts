import com.music2ktv.build.PrepareSherpaTask

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val sherpaVersion = "2.0.4"
val supportedAbiFilters = (rootProject.extra["supportedAbis"] as List<*>).map { it as String }
val sherpaRoot = layout.buildDirectory.dir("sherpa-onnx/$sherpaVersion")
val prepareSherpa by tasks.registering(PrepareSherpaTask::class) {
    archiveUrl.set("https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar")
    archiveSha256.set("1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc")
    supportedAbis.set(supportedAbiFilters)
    archiveFile.set(sherpaRoot.map { it.file("sherpa-onnx-$sherpaVersion.aar") })
    extractedDirectory.set(sherpaRoot.map { it.dir("jni") })
}

android {
    namespace = "com.music2ktv.data"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 24
        ndk {
            abiFilters += supportedAbiFilters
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
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.okhttp)
    implementation(libs.commons.compress)
    implementation(libs.smbj)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource)
    implementation(libs.media3.database)
    implementation(libs.media3.ffmpeg)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.nanohttpd)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
}
