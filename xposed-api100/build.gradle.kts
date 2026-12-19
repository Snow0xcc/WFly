plugins {
    id("com.android.library")
}

// 仅提供 libxposed API 100（LSPosed 1.9.x / 2023-10 版）编译期类型，不打包进模块 APK。
android {
    namespace = "io.github.libxposed.api"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
