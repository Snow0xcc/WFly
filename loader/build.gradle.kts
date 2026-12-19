plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "io.github.wfly.loader"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
        // 定制版：允许自定义签名注入（默认 false，本定制版在 gradle.properties 打开）
        val allowCustomSignature = project.findProperty("wfly.allowCustomSignature")?.toString()
            ?: "false"
        buildConfigField(
            "boolean",
            "ALLOW_CUSTOM_SIGNATURE",
            allowCustomSignature
        )
        // 可选：精确可信签名 SHA256（留空则配合上面的开关放行任意自定义签名）
        val customSignSha256 = project.findProperty("wfly.customSignSha256")?.toString()
            ?: ""
        buildConfigField(
            "String",
            "CUSTOM_SIGN_SHA256",
            "\"$customSignSha256\""
        )
        // 正式证书 SHA256：由环境变量 WFLY_EXPECTED_SHA256 注入（不写死进源码，避免与 keystore 漂移）。
        // 优先级：环境变量 > gradle 属性 wfly.expectedSignSha256 > 空。
        // 为空时 LegitCheck 跳过官方证书比对（仅靠 ALLOW_CUSTOM_SIGNATURE / CUSTOM_SIGN_SHA256 判定）。
        val expectedSignSha256 = project.providers.environmentVariable("WFLY_EXPECTED_SHA256").orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: project.providers.gradleProperty("wfly.expectedSignSha256").orNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                .orEmpty()
        buildConfigField(
            "String",
            "EXPECTED_SIGN_SHA256",
            "\"${expectedSignSha256.replace("\"", "")}\""
        )
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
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
    }
}
dependencies {
    add("api100CompileOnly", project(":xposed-api100"))
    add("api102CompileOnly", "io.github.libxposed:api:102.0.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(project(":core"))

    // ── Compose 基座（对齐 wcx：Compose Multiplatform + MIUIX）──
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    // Dialog Compose 需要 ViewTreeLifecycleOwner / ViewTreeViewModelStoreOwner
    implementation("androidx.lifecycle:lifecycle-runtime-android:2.9.4")

    // MIUIX-KMP 0.9.3（对齐 wcx 视觉体系：毛玻璃/squircle/preference）
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-shader-android:0.9.3")

    // Material Symbols 图标（对齐 wcx 2.2.1）
    implementation("com.composables:icons-material-symbols-outlined-cmp:2.2.1")
    implementation("com.composables:icons-material-symbols-outlined-filled-cmp:2.2.1")

    // materialkolor 主题取色（对齐 wcx 5.0.0）
    implementation("com.materialkolor:material-kolor:5.0.0")
}
