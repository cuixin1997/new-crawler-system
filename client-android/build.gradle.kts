plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    // Chaquopy：APK 内嵌 CPython（MIT 开源），插件与依赖都在 mavenCentral
    id("com.chaquo.python") version "17.1.0" apply false
}
