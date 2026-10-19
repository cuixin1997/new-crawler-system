plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    id("com.chaquo.python")
}

android {
    namespace = "com.crawler.executor"
    compileSdk = 35

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    defaultConfig {
        applicationId = "com.crawler.executor"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        // Platform Instrumentation runner: no AndroidX/JUnit dependency is required.
        testInstrumentationRunner = "com.crawler.executor.NativeCommandSmokeRunner"
        // arm64-v8a=真机，x86_64=模拟器
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    // Bundled offline Chinese recognizer also recognizes Latin text; no Play Services model download.
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}

// 内嵌 Python：设备端 3.12（与构建机 buildPython 大版本须一致）；buildPython 仅构建期使用
chaquopy {
    defaultConfig {
        version = "3.12"
        buildPython("C:/Users/24434/AppData/Local/Programs/Python/Python312/python.exe")
        pip {
            install("requests")
        }
    }
}
