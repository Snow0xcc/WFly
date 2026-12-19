package io.github.wfly.loader

import android.app.Application
import android.content.Context
import android.util.Log
import io.github.wfly.core.compat.CompatReportStore
import io.github.wfly.core.compat.WeChatVersion
import io.github.wfly.core.hooks.ModuleLog
import io.github.wfly.core.hooks.PublicConfigStore
import io.github.wfly.core.nativehook.NativeHider
import io.github.wfly.core.startup.FeatureHookRegistry
import io.github.wfly.core.startup.WeChatProcessPolicy
import io.github.wfly.core.xposed.XC_MethodHook
import io.github.wfly.core.xposed.XposedBridge
import io.github.wfly.core.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicBoolean

object HookInstaller {
    private const val TAG = "WFly-Loader"
    private val coreInstalled = AtomicBoolean(false)

    /** 最近一次成功安装的 context/classLoader，供热重载新代际重放。 */
    @Volatile private var lastContext: Context? = null
    @Volatile private var lastClassLoader: ClassLoader? = null

    /** 热重载时重置一次性标志，新代码代际可重新安装核心 hook。 */
    fun resetForHotReload() {
        coreInstalled.set(false)
        FeatureInstallGateway.resetForHotReload()
        XposedBridge.clearTrackedHandles()
        xlog("coreInstalled reset for hot reload")
    }

    /**
     * 热重载后重放核心安装（同进程，context/classLoader 仍有效）。
     *
     * 注意：热重载会新建模块 ClassLoader，本 object 的 [lastContext] 在新代际是
     * null，所以必须由调用方传入进程级 Application（见 [LiveProcess]）。
     */
    fun replayForHotReload(context: Context?, classLoader: ClassLoader?): Boolean {
        val ctx = (context ?: lastContext)?.let { it.applicationContext ?: it }
        if (ctx == null) {
            xlog("hot reload replay aborted: no context (ActivityThread lookup failed)")
            return false
        }
        val cl = classLoader ?: lastClassLoader ?: ctx.classLoader
        if (cl == null) {
            xlog("hot reload replay aborted: no classLoader")
            return false
        }
        xlog("hot reload replay begin ctx=${ctx.javaClass.simpleName}")
        installCoreHooks(ctx, cl, "hotReload")
        return true
    }

    fun handlePackage(
        packageName: String,
        processName: String,
        isFirstApplication: Boolean,
        classLoader: ClassLoader,
        modulePath: String?,
        source: String
    ) {
        if (!modulePath.isNullOrBlank()) {
            ModulePathHolder.modulePath = modulePath
            // core 侧的模块资源加载（收款码图片）也需要这个路径
            io.github.wfly.core.utils.ModuleResources.modulePath = modulePath
        }

        if (packageName == "com.tencent.mm") {
            xlog(
                "seen wechat source=$source process=$processName firstApp=$isFirstApplication"
            )
        }
        if (!WeChatProcessPolicy.shouldHandle(
                packageName,
                processName,
                isFirstApplication
            )
        ) {
            return
        }

        xlog("handlePackage accepted: $processName source=$source")
        hookTinkerBaseContext(classLoader)
        hookApplicationOnCreate(classLoader)
    }

    private fun hookTinkerBaseContext(classLoader: ClassLoader) {
        val tinkerClass = runCatching {
            XposedHelpers.findClass(
                "com.tencent.tinker.loader.app.TinkerApplication",
                classLoader
            )
        }.getOrNull()

        if (tinkerClass == null) {
            xlog("TinkerApplication not found; waiting for Application.onCreate")
            return
        }

        var hooked = 0
        hooked += hookBaseContextSignature(tinkerClass, classLoader, "Context") {
            XposedHelpers.findAndHookMethod(
                tinkerClass,
                "onBaseContextAttached",
                Context::class.java,
                it
            )
        }
        hooked += hookBaseContextSignature(tinkerClass, classLoader, "Context,long,long") {
            XposedHelpers.findAndHookMethod(
                tinkerClass,
                "onBaseContextAttached",
                Context::class.java,
                Long::class.javaPrimitiveType!!,
                Long::class.javaPrimitiveType!!,
                it
            )
        }
        xlog("Tinker startup hooks installed: $hooked")
    }

    private fun hookBaseContextSignature(
        tinkerClass: Class<*>,
        classLoader: ClassLoader,
        signature: String,
        install: (XC_MethodHook) -> Unit
    ): Int {
        return try {
            install(object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val context = param.args.firstOrNull() as? Context ?: return
                    installCoreHooks(
                        context,
                        classLoader,
                        "Tinker.onBaseContextAttached($signature)"
                    )
                }
            })
            xlog("hooked ${tinkerClass.name}.onBaseContextAttached($signature)")
            1
        } catch (e: Throwable) {
            xlog("skip Tinker.onBaseContextAttached($signature): ${e.message}")
            0
        }
    }

    private fun hookApplicationOnCreate(classLoader: ClassLoader) {
        var hooked = 0
        for (className in listOf("com.tencent.mm.app.Application", "android.app.Application")) {
            try {
                XposedHelpers.findAndHookMethod(
                    className,
                    classLoader,
                    "onCreate",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val app = param.thisObject as? Application ?: return
                            if (app.packageName != "com.tencent.mm") return
                            installCoreHooks(
                                app,
                                app.classLoader ?: classLoader,
                                "$className.onCreate"
                            )
                        }
                    }
                )
                xlog("hooked $className.onCreate")
                hooked++
            } catch (e: Throwable) {
                xlog("skip $className.onCreate: ${e.message}")
            }
        }
        if (hooked == 0) xlog("WARNING: failed to hook Application.onCreate")
    }

    private fun installCoreHooks(context: Context, classLoader: ClassLoader, reason: String) {
        // 反重签校验必须在 CAS 之前：否则校验失败后标志位无法回滚，
        // 本进程后续 Application.onCreate 回调会全部跳过，模块静默失效。
        if (!LegitCheck.isLegit(context.applicationContext ?: context, ModulePathHolder.modulePath)) {
            xlog("LEGIT CHECK FAILED: module not signed by WFly release cert, abort injection")
            return
        }

        if (!coreInstalled.compareAndSet(false, true)) {
            xlog("core hooks already installed, skip ($reason)")
            return
        }

        val appContext = context.applicationContext ?: context
        lastContext = appContext
        lastClassLoader = classLoader
        xlog("install core hooks via $reason")
        // 配置初始化必须在微信进程内跑：微信对自己的 media 目录有天然写权限，
        // 不依赖模块 App 的「所有文件访问权限」。调用点放在 writeAlive 之前，
        // 否则本次启动写出的 hook_alive.txt 会把「全新安装」误判成「升级」。
        runCatching { PublicConfigStore.ensureDefaults(appContext) }
            .onFailure { xlog("config init failed: ${it.javaClass.simpleName}: ${it.message}") }
        xlog("config " + runCatching { PublicConfigStore.debugSummary() }.getOrElse { "summary failed: ${it.message}" })
        writeAlive(reason)
        FeatureHookRegistry.clear()
        runCatching { ModuleLog.bootstrap() }
        ModuleLog.i("开始加载核心 Hook · $reason")
        val mp = ModulePathHolder.modulePath
        runCatching { NativeHider.install(appContext, mp) }
            .onFailure { xlog("native hide install failed: ${it.message}") }
        FeatureInstallGateway.prepare(appContext, classLoader, mp)

        // 1) 版本
        FeatureHookRegistry.installIsolated("WeChatVersion") {
            val ver = WeChatVersion.resolve(appContext)
            xlog("wechat ${ver.summary()} range=${WeChatVersion.PRIMARY_RANGE_LABEL}")
            ModuleLog.i("当前微信: ${ver.summary()}")
        }

        // 2) 设置入口始终先装（扫适配时也能进关于页）
        FeatureHookRegistry.installIsolated("SettingsEntry") {
            SettingsEntryHook.install(classLoader, appContext)
        }

        // 3) 弹窗 / 进度 UI 钩子
        FeatureHookRegistry.installIsolated("CompatCheckUi") {
            CompatCheckUi.install(appContext, classLoader)
        }

        val ver = WeChatVersion.current() ?: WeChatVersion.resolve(appContext)
        // 指纹含安装时间：模块重装 / 微信重装 → 必弹适配窗
        val fp = CompatReportStore.fingerprint(appContext, ver, mp)
        val cached = CompatReportStore.loadReport()
        val needInteractive = CompatReportStore.needsAutoDialog(fp)
        ModuleLog.i(
            "适配指纹 needPopup=$needInteractive shown=${CompatReportStore.loadShownFingerprint()} fp=$fp"
        )

        // 全量直接静默安装，无需阻塞式弹窗
        if (needInteractive) {
            // 重装 / 换微信版本：保留交互式适配检测弹窗
            CompatReportStore.pendingDialog = true
            ModuleLog.i("版本指纹变更，将弹出适配检测")
        } else {
            CompatReportStore.pendingInteractiveScan = false
            CompatReportStore.pendingDialog = false
        }
        FeatureInstallGateway.installFeaturesOnce("direct-fast")
        ModuleLog.i("功能安装已入队（分片执行，避免启动期主线程超时）")

        FeatureHookRegistry.persist()
        xlog("bootstrap finished ${FeatureHookRegistry.summaryLine()}")
    }

    private fun writeAlive(reason: String) {
        val text =
            "alive=${System.currentTimeMillis()}\nreason=$reason\npid=${android.os.Process.myPid()}\n"
        for (path in listOf(
            "/sdcard/Android/media/com.tencent.mm/WFly/hook_alive.txt"
        )) {
            runCatching {
                val f = java.io.File(path)
                f.parentFile?.mkdirs()
                f.writeText(text)
            }
        }
    }

    private fun xlog(msg: String) {
        Log.e(TAG, msg)
        try {
            XposedBridge.log("[$TAG] $msg")
        } catch (_: Throwable) {
        }
    }
}
