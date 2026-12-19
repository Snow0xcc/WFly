package io.github.wfly.core.nativehook

import android.content.Context
import android.os.Process
import android.util.Log
import io.github.wfly.core.hooks.PublicConfigStore
import io.github.wfly.core.xposed.XposedBridge
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * Native 隐藏层加载入口。
 *
 * 通过 ShadowHook 在微信进程内拦截 libc 的系统属性读取与 root 路径探测，
 * 补齐 Java Hook 覆盖不到的 native 层检测面。
 */
object NativeHider {
    const val KEY_ENABLED = "native_hide_enabled"

    private const val TAG = "WFly-Native"
    private const val LIBRARY_NAME = "wflyhide"
    private const val SHADOWHOOK_LIBRARY_NAME = "shadowhook"

    private val loaded = AtomicBoolean(false)
    private val disabledLogged = AtomicBoolean(false)

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY_ENABLED, true) }.getOrDefault(true)

    /**
     * 幂等加载 libwflyhide.so。优先走 LSPosed 模块 classloader 的库搜索路径，
     * 失败时从模块 APK 中释放对应 ABI 的 so 到微信 cacheDir 再加载。
     */
    @JvmStatic
    fun install(context: Context? = null, modulePath: String? = null) {
        if (loaded.get()) return
        if (!isEnabled()) {
            if (disabledLogged.compareAndSet(false, true)) {
                log("native hide disabled by config ($KEY_ENABLED=false)")
            }
            return
        }

        val shadowhookLoadedByPath = runCatching {
            System.loadLibrary(SHADOWHOOK_LIBRARY_NAME)
            true
        }.getOrDefault(false)
        val loadedByPath = runCatching {
            System.loadLibrary(LIBRARY_NAME)
            true
        }.getOrDefault(false)

        if (loadedByPath) {
            loaded.set(true)
            log("libwflyhide.so loaded from library path (shadowhook=$shadowhookLoadedByPath)")
            return
        }

        if (loadFromApk(context, modulePath)) {
            loaded.set(true)
            log("libwflyhide.so loaded from module apk")
            return
        }

        log("libwflyhide.so load failed; keep Java-only hiding")
    }

    private fun loadFromApk(context: Context?, modulePath: String?): Boolean {
        val ctx = context ?: return false
        val apkPath = modulePath?.takeIf { it.isNotBlank() } ?: return false
        return runCatching {
            val abi = if (Process.is64Bit()) "arm64-v8a" else "armeabi-v7a"
            val outDir = File(ctx.cacheDir, "wfly-native").apply { mkdirs() }
            ZipFile(apkPath).use { zip ->
                val shadowhookFile = extractLib(zip, abi, "libshadowhook.so", outDir)
                val wflyhideFile = extractLib(zip, abi, "libwflyhide.so", outDir) ?: return false
                if (shadowhookFile != null) {
                    runCatching { System.load(shadowhookFile.absolutePath) }
                }
                System.load(wflyhideFile.absolutePath)
                true
            }
        }.getOrElse {
            log("native apk fallback failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    private fun extractLib(zip: ZipFile, abi: String, name: String, outDir: File): File? {
        val entry = zip.getEntry("lib/$abi/$name") ?: return null
        val outFile = File(outDir, "$abi-$name")
        if (!outFile.exists() || outFile.length() == 0L) {
            zip.getInputStream(entry).use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return outFile
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        runCatching { XposedBridge.log("[$TAG] $message") }
    }
}
