@file:Suppress("unused")

package io.github.wfly.loader

import android.app.Application
import android.os.Build
import android.util.Log
import androidx.annotation.Keep
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.wfly.core.xposed.XposedBridge

/**
 * libxposed API 100 模块入口（LSPosed 1.9.x / Vector 2.x 兼容）。
 *
 * API 100 通过 (XposedInterface, ModuleLoadedParam) 构造入口，包加载完成时回调
 * onPackageLoaded；没有 API 102 的热重载生命周期。
 */
@Keep
class Api100HookEntry(
    base: XposedInterface,
    param: ModuleLoadedParam
) : XposedModule(base, param) {
    init {
        XposedBridge.initModern(this)
        val modulePath = runCatching { applicationInfo?.sourceDir }.getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (!modulePath.isNullOrBlank()) {
            ModulePathHolder.modulePath = modulePath
            io.github.wfly.core.utils.ModuleResources.modulePath = modulePath
        }
        Log.e(
            TAG,
            "libxposed api100 module loaded path=${ModulePathHolder.modulePath} " +
                "process=${runCatching { param.processName }.getOrNull()} " +
                "framework=${runCatching { getFrameworkName() }.getOrNull()} " +
                "${runCatching { getFrameworkVersion() }.getOrNull()}"
        )
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (param.packageName != WECHAT_PACKAGE) return

        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()?.takeIf { it.isNotBlank() }
        } else {
            null
        } ?: runCatching { param.applicationInfo.processName }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: param.packageName

        Log.e(
            TAG,
            "libxposed api100 package loaded package=${param.packageName} " +
                "process=$processName first=${param.isFirstPackage}"
        )

        HookInstaller.handlePackage(
            packageName = param.packageName,
            processName = processName,
            isFirstApplication = param.isFirstPackage,
            classLoader = param.classLoader,
            modulePath = ModulePathHolder.modulePath,
            source = "libxposed-100"
        )
    }

    private companion object {
        const val TAG = "WFly-LibXposed100"
        const val WECHAT_PACKAGE = "com.tencent.mm"
    }
}
