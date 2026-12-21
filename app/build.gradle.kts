plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val supportedAbis = rootProject.extra["supportedAbis"] as List<*>

android {
    namespace = "com.music2ktv"
    compileSdk = 36

    // 签名信息由 CI（或本地显式导出的环境变量）提供；缺失时不创建该配置，release 保持未签名可用
    signingConfigs {
        val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        applicationId = "com.music2ktv"
        minSdk = 24
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 12
        versionName = "0.6.2"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*supportedAbis.map { it as String }.toTypedArray())
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    if (providers.gradleProperty("tvBenchmark").isPresent) {
        sourceSets.getByName("test").java.srcDir("src/benchmark/java")
        testOptions.unitTests.isIncludeAndroidResources = true
        testOptions.unitTests.all {
            // 固定 JVM 可见核数和编译层级，减少采样中途切换到 C2 带来的漂移。
            it.jvmArgs("-XX:ActiveProcessorCount=4", "-XX:TieredStopAtLevel=1")
            it.maxHeapSize = "2g"
            it.testLogging.showStandardStreams = true
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
    implementation(project(":data"))
    implementation(project(":engine"))
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.tv.material)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.zxing.core)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
    if (providers.gradleProperty("tvBenchmark").isPresent) {
        testImplementation(libs.robolectric)
    }
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.junit)
}
