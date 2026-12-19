package io.github.wfly.loader

import android.app.Application
import android.util.Log

/**
 * 热重载后取「当前进程真实存活」的 Application。
 *
 * 背景：API 102 热重载会为模块新建一个 ClassLoader，模块内所有 object 的静态状态
 * （HookInstaller.lastContext 等）全部归零，`HotReloadedParam` 也不提供 Context。
 * 直接重放必然 log `no cached context` 然后放弃——旧代际句柄已被框架解绑，
 * 新代际一个都没装，模块实际处于「已加载但零 hook」状态。
 *
 * 这里绕开模块类，直接用系统类 `android.app.ActivityThread.currentApplication()`
 * 拿进程级单例，跨代际恒定有效。
 */
internal object LiveProcess {
    private const val TAG = "WFly-Loader"

    fun application(): Application? = runCatching {
        val cls = Class.forName("android.app.ActivityThread")
        val method = cls.getMethod("currentApplication")
        method.isAccessible = true
        method.invoke(null) as? Application
    }.onFailure {
        Log.e(TAG, "currentApplication failed: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /** 从 PackageManager 查模块 APK 路径（热重载时 moduleApplicationInfo 可能为 null） */
    fun modulePath(): String? {
        val app = application() ?: return null
        return runCatching {
            app.packageManager.getApplicationInfo(
                "io.github.wfly", android.content.pm.PackageManager.GET_META_DATA
            ).sourceDir
        }.onFailure {
            Log.e(TAG, "modulePath lookup failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }
}
