package io.github.lovkem1.okk.core.utils

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build

/**
 * 模块自身版本（versionName / versionCode）。
 *
 * 模块设置页跑在微信进程里，`context.packageName` 是 com.tencent.mm，
 * 直接读会拿到微信版本（图里的 "Build 3200" 就是这么来的）。
 * 必须从模块 APK 路径解析，才能跟随每次发版自动更新。
 *
 * 只读一次并缓存；读取失败时用 [FALLBACK_NAME]/[FALLBACK_CODE] 兜底，
 * 兜底值随发版同步修改即可，正常路径不会走到。
 */
object ModuleVersion {
    private const val FALLBACK_NAME = "1.2.87"
    private const val FALLBACK_CODE = 43L

    @Volatile private var cachedName: String? = null
    @Volatile private var cachedCode: Long? = null
    @Volatile private var cachedPath: String? = null

    fun name(context: Context, modulePath: String?): String = resolve(context, modulePath).first

    fun code(context: Context, modulePath: String?): Long = resolve(context, modulePath).second

    fun resolve(context: Context, modulePath: String?): Pair<String, Long> {
        val path = modulePath
        if (!path.isNullOrBlank()) {
            if (path == cachedPath && cachedName != null && cachedCode != null) {
                return cachedName!! to cachedCode!!
            }
            val pi = readArchive(context, path)
            if (pi != null) {
                val name = pi.versionName?.takeIf { it.isNotBlank() } ?: FALLBACK_NAME
                val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
                cachedName = name
                cachedCode = code
                cachedPath = path
                return name to code
            }
        }
        return (cachedName ?: FALLBACK_NAME) to (cachedCode ?: FALLBACK_CODE)
    }

    /** 发版后强制重读（模块热重载/升级场景） */
    fun invalidate() {
        cachedName = null
        cachedCode = null
        cachedPath = null
    }

    private fun readArchive(context: Context, path: String): PackageInfo? = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path, 0)
        }
    }.getOrNull()
}
