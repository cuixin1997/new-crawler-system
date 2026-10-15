plugins {
    id("com.android.application")
}

android {
    namespace = "com.crawler.executor.hook"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.crawler.executor.hook"
        // libxposed-api-100 的 AAR 要求 minSdk 26
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Xposed API 由框架在运行时注入，仅编译期可见（libxposed API 102，Maven Central）
    compileOnly("io.github.libxposed:api:102.0.0")
    // 只为编译 OkHttp 镜像拦截器（目标 App 自带 OkHttp，运行时用它的类）
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
}
