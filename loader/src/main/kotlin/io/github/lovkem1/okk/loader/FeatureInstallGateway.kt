package io.github.lovkem1.okk.loader

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.lovkem1.okk.core.compat.CompatReportStore
import io.github.lovkem1.okk.core.hooks.AntiMomentsCommentHook
import io.github.lovkem1.okk.core.hooks.AntiMomentsDeleteHook
import io.github.lovkem1.okk.core.hooks.AntiRevokeHook
import io.github.lovkem1.okk.core.hooks.AutoLoginWinHook
import io.github.lovkem1.okk.core.hooks.BlockTypingReportHook
import io.github.lovkem1.okk.core.hooks.ChatToolbarHook
import io.github.lovkem1.okk.core.hooks.SystemCameraHook
import io.github.lovkem1.okk.core.hooks.RemoveLimitsDuringCallsHook
import io.github.lovkem1.okk.core.hooks.BottomTabFloatingHook
import io.github.lovkem1.okk.core.hooks.BottomTabIconHook
import io.github.lovkem1.okk.core.hooks.ChatEnhanceHook
import io.github.lovkem1.okk.core.hooks.ConversationGroupingHook
import io.github.lovkem1.okk.core.hooks.ConversationListStyleHook
import io.github.lovkem1.okk.core.hooks.DisableHotUpdateHook
import io.github.lovkem1.okk.core.hooks.DownloadRedirectHook
import io.github.lovkem1.okk.core.hooks.EditMessageHook
import io.github.lovkem1.okk.core.hooks.ForwardEnhanceHook
import io.github.lovkem1.okk.core.hooks.FoldBannerPinHook
import io.github.lovkem1.okk.core.hooks.HideHomeDividerHook
import io.github.lovkem1.okk.core.hooks.FloatingQuickEntryHook
import io.github.lovkem1.okk.core.hooks.FinderVideoDownloadHook
import io.github.lovkem1.okk.core.hooks.HomeDrawerBridge
import io.github.lovkem1.okk.loader.ui.OKKSettingsDialog
import io.github.lovkem1.okk.core.hooks.InputStatsHook
import io.github.lovkem1.okk.core.hooks.MemberTitleHook
import io.github.lovkem1.okk.core.hooks.MomentsAdBlockHook
import io.github.lovkem1.okk.core.hooks.ProfileIdHook
import io.github.lovkem1.okk.core.hooks.SwipeDeleteKeepHook
import io.github.lovkem1.okk.core.hooks.CloseFriendHook
import io.github.lovkem1.okk.core.hooks.QuoteDeleteClearHook
import io.github.lovkem1.okk.core.hooks.RealNameTailHook
import io.github.lovkem1.okk.core.hooks.RoundAvatarHook
import io.github.lovkem1.okk.core.hooks.ThemeWallpaperHook
import io.github.lovkem1.okk.core.hooks.VirtualLocationHook
import io.github.lovkem1.okk.core.hooks.WeChatMapPickBridge
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XposedBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 业务 Hook 安装网关：探针结束后按结果安装；FAIL 不装。
 */
object FeatureInstallGateway {
    private const val TAG = "OKK-FeatureGate"
    private val featuresInstalled = AtomicBoolean(false)

    @Volatile private var appContext: Context? = null
    @Volatile private var classLoader: ClassLoader? = null
    @Volatile private var modulePath: String? = null

    fun prepare(context: Context, cl: ClassLoader, mp: String?) {
        appContext = context.applicationContext ?: context
        classLoader = cl
        modulePath = mp
    }

    fun isFeaturesInstalled(): Boolean = featuresInstalled.get()

    /** 热重载时由 ModernHookEntry 调用：清掉一次性标志，允许在新代码代际中重新安装。 */
    fun resetForHotReload() {
        appContext = null
        classLoader = null
        featuresInstalled.set(false)
        // 旧代际遗留的分片队列必须丢弃，否则新代际会拿到旧 ClassLoader 的闭包
        pending.clear()
        draining = false
        xlog("reset for hot reload")
    }

    /**
     * 按当前 [CompatReportStore] 报告安装全部业务功能（只一次）。
     *
     * **必须分片执行**：微信升级后（如 8.0.79 → 8.0.80）DexKit 缓存 key 含版本号会全部失效，
     * 30+ 个功能逐个全量扫 dex，累计 10s 以上。这些安装挂在 `Tinker.onBaseContextAttached`
     * 的 afterHook 上（主线程），一次跑完必然触发 "failed to complete startup" ANR，
     * 进程被杀 → 缓存没写完 → 下次启动再全扫，形成起不来的死循环。
     *
     * 所以这里把每个功能作为独立任务入队，每片只跑一个就 post 回主线程，
     * 单次阻塞压到「一个功能」的量级，让微信能继续推进启动流程。
     */
    fun installFeaturesOnce(reason: String) {
        val ctx = appContext
        val cl = classLoader
        if (ctx == null || cl == null) {
            xlog("install aborted: prepare() not called ($reason)")
            return
        }
        if (!featuresInstalled.compareAndSet(false, true)) {
            xlog("features already installed, skip ($reason)")
            return
        }
        val mp = modulePath
        xlog("install features via $reason")

        // 悬浮快捷入口 → 模块设置页（core 不依赖 loader，走桥接）
        HomeDrawerBridge.openSettings = { act ->
            OKKSettingsDialog.show(act)
        }

        installIfOk("HideHomeDivider") {
            HideHomeDividerHook.install(ctx, cl, mp)
        }
        installIfOk("FoldBannerPin") {
            FoldBannerPinHook.install(ctx, cl, mp)
        }
        installIfOk("BottomTabIcon") {
            BottomTabIconHook.install(ctx, cl, mp)
        }
        installLenient("BottomTabFloating", "探针误判时仍尝试安装，失败由隔离器兜底") {
            BottomTabFloatingHook.install(ctx, cl, mp)
        }
        installIfOk("RoundAvatar") {
            RoundAvatarHook.install(ctx, cl, mp)
        }
        installIfOk("ThemeWallpaper") {
            ThemeWallpaperHook.install(ctx, cl, mp)
        }
        installIfOk("AntiRevoke") {
            AntiRevokeHook.install(ctx, cl, mp)
        }
        installIfOk("BlockTypingReport") {
            BlockTypingReportHook.install(ctx, cl, mp)
        }
        installLenient("ChatEnhance", "探针误判时仍尝试安装，失败由隔离器兜底") {
            ChatEnhanceHook.install(ctx, cl, mp)
        }
        installIfOk("QuoteDeleteClear") {
            QuoteDeleteClearHook.install(ctx, cl, mp)
        }
        installLenient("SwipeDeleteKeep", "探针误判时仍尝试安装，失败由隔离器兜底") {
            SwipeDeleteKeepHook.install(ctx, cl, mp)
        }
        installLenient("ConversationListStyle", "会话列表卡片美化与置顶染色") {
            ConversationListStyleHook.install(ctx, cl, mp)
        }
        installLenient("CloseFriend", "探针误判时仍尝试安装，失败由隔离器兜底") {
            CloseFriendHook.install(ctx, cl, mp)
        }
        installIfOk("EditMessage") {
            EditMessageHook.install(ctx, cl, mp)
        }
        installLenient("ForwardEnhance", "转发增强依赖 DexKit 定位菜单，探针误判时仍安装，失败由隔离器兜底") {
            ForwardEnhanceHook.install(ctx, cl, mp)
        }
        installIfOk("InputStats") {
            InputStatsHook.install(ctx, cl)
        }
        installIfOk("AntiMomentsDelete") {
            AntiMomentsDeleteHook.install(ctx, cl, mp)
        }
        installIfOk("AntiMomentsComment") {
            AntiMomentsCommentHook.install(ctx, cl, mp)
        }
        installIfOk("MomentsAdBlock") {
            MomentsAdBlockHook.install(ctx, cl, mp)
        }
        installLenient("MomentsAutoPlayOff", "锚点探针误判也不影响：hook 内部按类名精确查找并自行降级") {
            io.github.lovkem1.okk.core.hooks.MomentsAutoPlayOffHook.install(ctx, cl, mp)
        }
        installIfOk("ProfileId") {
            ProfileIdHook.install(ctx, cl, mp)
        }
        installIfOk("RealNameTail") {
            RealNameTailHook.install(ctx, cl, mp)
        }
        installIfOk("MemberTitle") {
            MemberTitleHook.install(ctx, cl, mp)
        }
        installIfOk("DisableHotUpdate") {
            DisableHotUpdateHook.install(ctx, cl, mp)
        }
        installIfOk("VirtualLocation") {
            VirtualLocationHook.install(ctx, cl, mp)
        }
        installIfOk("AutoLoginWin") {
            AutoLoginWinHook.install(ctx, cl, mp)
        }
        installIfOk("SystemCamera") {
            SystemCameraHook.install(ctx, cl)
        }
        installIfOk("RemoveLimitsDuringCalls") {
            RemoveLimitsDuringCallsHook.install(ctx, cl, mp)
        }
        installIfOk("ChatToolbar") {
            ChatToolbarHook.install(ctx, cl, mp)
        }
        installIfOk("AutoDpi") {
            // DPI scaling is handled dynamically in Compose UI themes and settings
        }
        installIfOk("MapPickBridge") {
            WeChatMapPickBridge.install(cl)
        }
        installIfOk("DownloadRedirect") {
            DownloadRedirectHook.install(ctx, cl, mp)
        }
        installLenient("FinderVideoDownload", "视频号分享菜单探针特征可能随微信版本偏移，仍尝试安装，失败由隔离器兜底") {
            FinderVideoDownloadHook.install(ctx, cl, mp)
        }
        installIfOk("FloatingQuickEntry") {
            FloatingQuickEntryHook.install(ctx, cl, mp)
        }
        installLenient("ConversationGrouping", "探针误判时仍尝试安装，失败由隔离器兜底") {
            ConversationGroupingHook.install(ctx, cl, mp)
        }
        
        installLenient("JavaPlugin", "无需探针，通过动态脚本拓展核心功能") {
            io.github.lovkem1.okk.core.hooks.plugins.JavaPluginHook.install(ctx, cl, mp)
        }
        
        drainSliced()
    }

    // ── 分片安装队列 ─────────────────────────────────────────────────────────

    /** 待安装功能队列；[drainSliced] 逐个取、逐个 post 回主线程。 */
    private val pending = ArrayDeque<() -> Unit>()

    @Volatile private var draining = false

    private fun drainSliced() {
        if (draining) {
            xlog("slice drain already running, ${pending.size} queued")
            return
        }
        draining = true
        val total = pending.size
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (pending.isEmpty()) {
                    draining = false
                    runCatching { FeatureHookRegistry.persist() }
                    xlog("features done (sliced, $total tasks) ${FeatureHookRegistry.summaryLine()}")
                    return
                }
                val task = pending.removeFirst()
                val started = SystemClock.uptimeMillis()
                runCatching { task() }
                val cost = SystemClock.uptimeMillis() - started
                if (cost >= 300L) {
                    xlog("slow feature slice ${cost}ms, remaining=${pending.size}")
                }
                if (pending.isNotEmpty()) handler.post(this)
                else {
                    draining = false
                    runCatching { FeatureHookRegistry.persist() }
                    xlog("features done (sliced, $total tasks) ${FeatureHookRegistry.summaryLine()}")
                }
            }
        }
        // 首片延迟：把主线程让给微信自己的启动消息，先把首帧推出来，ANR 计时才会停
        handler.postDelayed(tick, FIRST_SLICE_DELAY_MS)
    }

    private const val FIRST_SLICE_DELAY_MS = 400L

    private fun installIfOk(name: String, block: () -> Unit) {
        if (!CompatReportStore.isInstallable(name)) {
            val detail = CompatReportStore.lastReport?.byId(name)?.detail ?: "compat FAIL"
            FeatureHookRegistry.markSkip(name, "不适配: $detail")
            xlog("skip $name ($detail)")
            return
        }
        pending.addLast { FeatureHookRegistry.installIsolated(name, block) }
    }

    private fun installLenient(name: String, reason: String, block: () -> Unit) {
        if (!CompatReportStore.isInstallable(name)) {
            val detail = CompatReportStore.lastReport?.byId(name)?.detail ?: "compat FAIL"
            xlog("force install $name despite compat report ($detail): $reason")
        }
        pending.addLast { FeatureHookRegistry.installIsolated(name, block) }
    }

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { XposedBridge.log("[$TAG] $msg") }
    }
}
