plugins {
    id("com.android.application")
}

fun envOrNull(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

val releaseStoreFilePath = envOrNull("WFLY_STORE_FILE")
val releaseStorePassword = envOrNull("WFLY_STORE_PASSWORD")
val releaseKeyAlias = envOrNull("WFLY_KEY_ALIAS")
val releaseKeyPassword = envOrNull("WFLY_KEY_PASSWORD")
val hasReleaseSigning = releaseStoreFilePath != null &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null
if (gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) } && !hasReleaseSigning) {
    throw GradleException(
        "Release 构建必须设置 WFLY_STORE_FILE / WFLY_STORE_PASSWORD / WFLY_KEY_ALIAS / WFLY_KEY_PASSWORD"
    )
}

android {
    namespace = "io.github.wfly"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.wfly"
        minSdk = 26
        targetSdk = 37
        versionCode = 43
        versionName = "1.2.87"
        // 真机主流 arm64；去掉 x86 模拟器 so 减小体积
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }
    signingConfigs {
        // 正式签名不入库；发布者通过环境变量提供本地签名信息。
        create("releaseSign") {
            if (hasReleaseSigning) {
                storeFile = rootProject.file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        // 日常开发：使用 Android 默认 debug 签名，不混淆，方便 logcat
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
        }
        // 发版 / 打包：必须压缩 + 混淆 + 资源裁剪；未配置签名时配置阶段直接失败。
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("releaseSign")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    packaging {
        jniLibs {
            // 只打进 defaultConfig 过滤后的 ABI
            useLegacyPackaging = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
    }
}
dependencies {
    implementation(project(":loader"))
    implementation(project(":core"))
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("com.google.android.material:material:1.12.0")
}
