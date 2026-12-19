plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "io.github.wfly.core"
    compileSdk = 37
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 26
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    flavorDimensions += "xposedApi"
    productFlavors {
        // LSPosed 1.9.x（libxposed API 100）
        create("api100") { dimension = "xposedApi" }
        // LSPosed 2.0.3+ / Vector 2.2+（libxposed API 102）
        create("api102") { dimension = "xposedApi" }
    }
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-opt-in=androidx.compose.material3.ExperimentalMaterial3Api")
        freeCompilerArgs.add("-opt-in=androidx.compose.foundation.ExperimentalFoundationApi")
    }
}
dependencies {
    // 模块自有兼容层按风味分别对接 libxposed API 100 / API 102，不引用任何 legacy API。
    add("api100CompileOnly", project(":xposed-api100"))
    add("api102CompileOnly", "io.github.libxposed:api:102.0.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.luckypray:dexkit:2.0.6")
    // Native 隐藏层：ShadowHook 提供 arm64-v8a / armeabi-v7a 的 inline Hook 库与 Prefab 头文件
    implementation("com.bytedance.android:shadowhook:2.0.1")

    // ── Compose 基座（WeKit 悬浮底栏，对齐 wcx/loader 版本）──
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.runtime:runtime")
    // 注入式 ComposeView 需要 ViewTree Lifecycle/ViewModel/SavedState owners
    implementation("androidx.lifecycle:lifecycle-runtime-android:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-android:2.9.4")

    // MIUIX 毛玻璃（WeKit 底栏 backdrop/blur/lens）
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.3")

    // Material Symbols 图标（对齐 wcx 2.2.1）
    implementation("com.composables:icons-material-symbols-outlined-cmp:2.2.1")
    implementation("com.composables:icons-material-symbols-outlined-filled-cmp:2.2.1")
    
    // Java Plugin Dependencies
    implementation(project(":bsh"))
    implementation("com.jakewharton.android.repackaged:dalvik-dx:16.0.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.alibaba.fastjson2:fastjson2:2.0.47")

    testImplementation("junit:junit:4.13.2")
}
