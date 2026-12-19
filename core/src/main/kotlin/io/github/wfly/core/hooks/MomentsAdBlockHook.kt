package io.github.wfly.core.hooks

import android.content.Context
import android.util.Log
import io.github.wfly.core.xposed.XC_MethodHook
import io.github.wfly.core.xposed.XposedBridge
import io.github.wfly.core.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 去除朋友圈广告。
 *
 * 做法与 WeKit 的 `RemoveMomentsAds` 一致：hook `ADInfo` 的构造器，**跳过构造体**
 * （before 里写 `result = null`），让广告字段全部保持默认空值。
 *
 * 为什么不是「构造后清字段」：
 * 8.0.79 的 `ADInfo` 字段名已被混淆成 `a` / `b` / `c`，按名字匹配 `ad` / `uxinfo`
 * 一个都清不到，构造体解析出来的广告数据原样留着 → 广告照常显示（旧版本的实测结论：
 * 日志里 `neutralized ADInfo #1..#5` 有，但界面广告没消失）。
 * 跳过构造体则连解析都不发生，字段天然为空。
 *
 * 配置：`remove_moments_ads` 默认 false
 */
object MomentsAdBlockHook {
    private const val TAG = "WFly-MomentsAd"
    private const val KEY = "remove_moments_ads"
    private const val AD_INFO = "com.tencent.mm.plugin.sns.storage.ADInfo"

    private val installed = AtomicBoolean(false)
    private val blocked = AtomicInteger(0)

    fun install(context: Context, classLoader: ClassLoader, modulePath: String? = null) {
        if (!installed.compareAndSet(false, true)) return
        xlog("install enabled=${isEnabled()} apk=${apkStamp(modulePath)}")
        runCatching {
            val clazz = XposedHelpers.findClass(AD_INFO, classLoader)
            var n = 0
            for (ctor in clazz.declaredConstructors) {
                val sig = ctor.parameterTypes.joinToString(",") { it.simpleName }
                XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        // 跳过构造体：不解析广告 XML，ADInfo 内所有字段保持默认空值
                        param.result = null
                        val c = blocked.incrementAndGet()
                        if (c <= 3 || c % 100 == 0) {
                            xlog("skip ADInfo ctor body($sig) #$c")
                        }
                    }
                })
                n++
            }
            xlog("hooked ADInfo ctors=$n")
        }.onFailure {
            xlog("ADInfo hook fail: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY, false) }.getOrDefault(false)

    /**
     * 模块 APK 的指纹（大小@修改时间）。
     *
     * 版本号没升时，光看 versionName 分不出「装的是新包还是老包」——上一轮就因此白跑了一趟：
     * 日志里出现的是旧代码才有的字符串。打指纹后一眼能对上是哪次构建。
     */
    private fun apkStamp(modulePath: String?): String = runCatching {
        val f = modulePath?.let { java.io.File(it) } ?: return@runCatching "n/a"
        if (!f.exists()) return@runCatching "n/a"
        "${f.length()}B@${java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US).format(java.util.Date(f.lastModified()))}"
    }.getOrDefault("n/a")

    private fun xlog(msg: String) {
        Log.e(TAG, msg)
        try {
            XposedBridge.log("[$TAG] $msg")
        } catch (_: Throwable) {
        }
    }
}
