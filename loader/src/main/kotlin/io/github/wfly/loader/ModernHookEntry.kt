@file:Suppress("unused")

package io.github.wfly.loader

import android.app.Application
import android.os.Bundle
import android.util.Log
import androidx.annotation.Keep
import io.github.wfly.core.xposed.XposedBridge
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/**
 * libxposed API 102 模块入口（唯一入口类）。
 *
 * API 102 起框架禁止模块解析 de.robv.android.xposed 遗留 API，
 * 本模块通过 core.xposed 自有兼容层转发到现代 API，业务代码保持不变。
 * 同时接入 102 的热重载：onHotReloading 保存状态，onHotReloaded 重放安装。
 */
@Keep
class ModernHookEntry : XposedModule() {
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        XposedBridge.initModern(this)
        runCatching {
            ModulePathHolder.modulePath = moduleApplicationInfo.sourceDir
            io.github.wfly.core.utils.ModuleResources.modulePath = moduleApplicationInfo.sourceDir
        }
        Log.e(TAG, "libxposed module loaded path=${ModulePathHolder.modulePath} api=${apiVersion}")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != WECHAT_PACKAGE) return

        val processName = Application.getProcessName()?.takeIf { it.isNotBlank() }
            ?: param.applicationInfo.processName?.takeIf { it.isNotBlank() }
            ?: param.packageName
        Log.e(TAG, "libxposed package ready package=${param.packageName} process=$processName first=${param.isFirstPackage}")

        HookInstaller.handlePackage(
            packageName = param.packageName,
            processName = processName,
            isFirstApplication = param.isFirstPackage,
            classLoader = param.classLoader,
            modulePath = moduleApplicationInfo.sourceDir,
            source = "libxposed"
        )
    }

    /** API 102 热重载：允许并保存跨代际状态。 */
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val state = Bundle().apply {
            putString(KEY_MODULE_PATH, ModulePathHolder.modulePath)
        }
        param.setSavedInstanceState(state)
        Log.e(TAG, "hot reload approved")
        runCatching {
            XposedBridge.log("[WFly-Modern] hot reload approved path=${ModulePathHolder.modulePath}")
        }
        return true
    }

    /** API 102 热重载：新代码代际恢复状态并重新安装 hook。 */
    override fun onHotReloaded(param: HotReloadedParam) {
        XposedBridge.initModern(this)

        // 模块路径：新代际 ModulePathHolder 是 null，反重签校验依赖它。
        // 优先级：框架 ApplicationInfo > Bundle 保存值 > PackageManager 查已安装包。
        // 注意：不能让 Bundle 的旧值（可能是 null/过期）覆盖 framework 的有效值。
        val fromFramework = runCatching { moduleApplicationInfo?.sourceDir }.getOrNull()
        if (!fromFramework.isNullOrBlank()) ModulePathHolder.modulePath = fromFramework
        if (ModulePathHolder.modulePath.isNullOrBlank()) {
            (param.savedInstanceState as? Bundle)?.getString(KEY_MODULE_PATH)?.takeIf { it.isNotBlank() }?.let {
                ModulePathHolder.modulePath = it
            }
        }
        if (ModulePathHolder.modulePath.isNullOrBlank()) {
            ModulePathHolder.modulePath = LiveProcess.modulePath()
        }
        io.github.wfly.core.utils.ModuleResources.modulePath = ModulePathHolder.modulePath
        io.github.wfly.core.utils.ModuleResources.invalidate()
        runCatching {
            XposedBridge.log("[WFly-Modern] hot reload modulePath=${ModulePathHolder.modulePath}")
        }

        // 先确认能拿到进程 Application 再动旧句柄：拿不到时保持旧 hook 存活，
        // 宁可停在旧代际，也不要「旧的全解绑、新的装不上」把模块变成零 hook。
        val app = LiveProcess.application()
        if (app == null) {
            Log.e(TAG, "hot reload replay skipped: currentApplication() = null, keep old handles")
            runCatching {
                XposedBridge.log("[WFly-Modern] hot reload skipped: currentApplication() = null")
            }
            return
        }

        // 旧代际句柄由框架交回，必须显式 unhook，否则重放后每个方法会有两份回调
        val oldHandles = runCatching { param.oldHookHandles }.getOrNull().orEmpty()
        var unHooked = 0
        oldHandles.forEach { handle ->
            runCatching { handle.unhook(); unHooked++ }
        }
        Log.e(
            TAG,
            "hot reload committed oldHandles=${oldHandles.size} unhooked=$unHooked path=${ModulePathHolder.modulePath}"
        )
        runCatching {
            XposedBridge.log(
                "[WFly-Modern] hot reload committed oldHandles=${oldHandles.size} unhooked=$unHooked"
            )
        }

        HookInstaller.resetForHotReload()
        HookInstaller.replayForHotReload(app, app.classLoader)
    }

    private companion object {
        const val TAG = "WFly-Modern"
        const val WECHAT_PACKAGE = "com.tencent.mm"
        const val KEY_MODULE_PATH = "wfly.modulePath"
    }
}
