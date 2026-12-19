package io.github.wfly.core.hooks

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.wfly.core.compat.DexKitSupport
import io.github.wfly.core.xposed.XC_MethodHook
import io.github.wfly.core.xposed.XposedBridge
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 朋友圈视频不自动播放。
 *
 * 参考 WeKit（`DisableVideosAutoPlay`），但**不能照抄它的类名**：
 * WeKit 用 `usingEqStrings("checkAutoPlay", "com.tencent.mm.plugin.sns.util.SnsAutoPlayUtil")`
 * 在 dex 里找方法 —— 这两个串是微信自己写进 dex 的字符串常量（日志 tag / 方法名字面量），
 * 类本身的名字在 8.0.79 上已经对不上了。1.2.80 直接 `findClass(FQN)` 必然 not found，
 * 日志里就是 `SnsAutoPlayUtil not found` + `hooked points=0`，功能等于没装。
 *
 * 现在改为与 WeKit 同源的定位方式：
 *  1. `DexKit.findMethod(usingStrings("checkAutoPlay", ...))` → 直接拿到真实方法再 hook；
 *  2. `DexKit.findMethod(usingStrings("invoke", "ImproveAutoPlayManager"))` → 改进版朋友圈
 *     自动播放协程体；
 *  3. 都拿不到时按类名反射兜底（类名未被混淆的版本）；
 *  4. 仍然拿不到就延时重试（插件 dex 可能晚于模块 bootstrap 加载）。
 *
 * 命中即拦：boolean 返回写 false；void 提前返回；
 * 声明返回 `Object` 的 lambda **先探针取真实返回类型**再决定 —— 真返回 Boolean 的换成 false
 * （这是 8.0.79 的真实开关），真返回 `uo` 管理器的原样放过（替换必崩，详见 [patchRefType]）。
 *
 * 配置：`disable_moments_video_autoplay`，默认开启。
 */
object MomentsAutoPlayOffHook {
    private const val TAG = "WFly-NoAutoPlay"
    private const val KEY = "disable_moments_video_autoplay"

    private const val ANCHOR_CHECK = "checkAutoPlay"
    private const val ANCHOR_SNS_TAG = "SnsAutoPlayUtil"
    private const val ANCHOR_IMPROVE_TAG = "ImproveAutoPlayManager"
    private const val ANCHOR_INVOKE = "invoke"

    /** 老版本（类名未被混淆）可直接反射到的锚点 */
    private const val FQ_SNS_UTIL = "com.tencent.mm.plugin.sns.util.SnsAutoPlayUtil"
    private const val FQ_IMPROVE_MGR = "com.tencent.mm.plugin.sns.ui.improve.util.ImproveAutoPlayManager"

    private val installed = AtomicBoolean(false)
    private val blocked = AtomicInteger(0)
    private val disabledHits = AtomicInteger(0)
    private val hookedSigs: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** 探针结果日志去重（每个 lambda 只打一次） */
    private val probeLogged: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    private var retries = 0

    fun install(context: Context, classLoader: ClassLoader, modulePath: String? = null) {
        if (!installed.compareAndSet(false, true)) return
        xlog("install enabled=${isEnabled()}")
        val n = hookAll(context, classLoader, modulePath)
        xlog("hooked points=$n")
        if (n > 0) {
            report(true, "已拦截 $n 处自动播放判定")
        } else {
            report(false, "未定位到自动播放锚点")
            scheduleRetry(context, classLoader, modulePath)
        }
    }

    /** 热重载时允许重新安装 */
    fun resetForHotReload() {
        installed.set(false)
        retries = 0
        hookedSigs.clear()
    }

    private fun hookAll(context: Context, classLoader: ClassLoader, modulePath: String?): Int {
        var n = 0
        n += hookCheckAutoPlay(context, classLoader, modulePath)
        n += hookImproveAutoPlay(context, classLoader, modulePath)
        if (n == 0) n += hookByClassName(classLoader)
        return n
    }

    // ── 锚点 1：自动播放判定 ───────────────────────────────────────
    private fun hookCheckAutoPlay(context: Context, cl: ClassLoader, mp: String?): Int {
        // 由宽到窄逐条查、**不提前返回**：每条查询命中的是不同的方法，
        // 多挂一处就多一层保险（1.2.81 日志里只挂了 1 处且从未被调用）。
        // 单串查询放宽到只剩 "checkAutoPlay" 时只收 boolean 方法，避免误伤 void 日志方法。
        val queries = listOf(
            arrayOf(ANCHOR_CHECK, ANCHOR_SNS_TAG) to true,
            arrayOf(ANCHOR_SNS_TAG) to true,
            arrayOf(ANCHOR_CHECK) to false
        )
        var n = 0
        for ((q, allowVoid) in queries) {
            val methods = queryMethods(context, cl, mp, *q)
            xlog("dexkit[${q.joinToString("+")}] hits=${methods.size}" +
                if (methods.isEmpty()) "" else ": " + methods.joinToString { sigOf(it) })
            for (m in methods) {
                val boolRet = isBool(m.returnType)
                val voidRet = m.returnType == Void.TYPE
                if (!boolRet && !(voidRet && allowVoid)) continue
                if (hookGate(m, "checkAutoPlay")) n++
            }
        }
        return n
    }

    private fun sigOf(m: Method): String =
        "${m.declaringClass.simpleName}#${m.name}(${m.parameterTypes.size}):${m.returnType.simpleName}"

    private fun hookGate(m: Method, where: String): Boolean {
        val boolRet = isBool(m.returnType)
        val voidRet = m.returnType == Void.TYPE
        val sig = "${m.declaringClass.name}#${m.name}(${m.parameterTypes.joinToString(",") { it.name }})"
        if (!hookedSigs.add(sig)) return false
        return runCatching {
            m.isAccessible = true
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) {
                        noteDisabled("$where@${m.declaringClass.simpleName}#${m.name}")
                        return
                    }
                    when {
                        boolRet -> {
                            param.result = false
                            note("$where@${m.declaringClass.simpleName}#${m.name}(boolean)")
                        }
                        voidRet -> {
                            param.result = null
                            note("$where@${m.declaringClass.simpleName}#${m.name}(void)")
                        }
                        else -> patchRefType(m, where, param)
                    }
                }
            })
            xlog("hooked $sig ret=${m.returnType.name}")
            true
        }.onFailure {
            hookedSigs.remove(sig)
            xlog("hook fail $sig: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * 声明返回 `Object` 的 lambda —— **先问原方法要真实返回类型，再决定替不替**。
     *
     * 8.0.79 的 `ImproveAutoPlayManager$autoPlay$2` 在 dex 里被内联成同包两个壳：
     *  `gl4.c#invoke()` 真正返回 **Boolean**，由 `gl4.d.c()` 在
     *      `ImproveMainUIC.onScrollStateChangedInMain` 里读取 —— **这就是自动播放开关**；
     *  `gl4.b#invoke()` 真正返回 **`com.tencent.mm.plugin.sns.ui.uo`** 管理器实例，
     *      由 `gl4.d.b()` 在 `onDestroy` 里强转使用。
     *
     * 两者签名都是 `invoke(): Object`，光看反射签名分不出来。踩过的两个坑：
     *  · 都给 `false` → `gl4.d.b()` 里 `(uo) false` → 退出朋友圈 CCE 闪退；
     *  · 都给 `uo` 替身 → `gl4.d.c()` 里 `(Boolean) uo` → 滚动时 CCE 闪退。
     *
     * 所以用 [XposedBridge.invokeOriginalMethod] 把原方法跑一次拿到真实返回类型：
     * Boolean → 换成 `false`（关掉自动播放）；其它（`uo` 管理器）→ **原样放过**，
     * 替换它只会让 onDestroy / 滚动的类型强转再崩一次。
     */
    private fun patchRefType(m: Method, where: String, param: XC_MethodHook.MethodHookParam) {
        val probed = runCatching {
            XposedBridge.invokeOriginalMethod(m, param.thisObject, param.args)
        }
        if (probed.isFailure) {
            // 探针失败：不设 result，让框架按原逻辑再执行一次（等价于没拦）
            val e = probed.exceptionOrNull()
            xlog("probe fail ${sigOf(m)}: ${e?.javaClass?.simpleName}: ${e?.message} (pass through)")
            return
        }
        val real = probed.getOrNull()
        if (real is Boolean) {
            param.result = false
            note("$where@${m.declaringClass.simpleName}#${m.name}(bool-lambda)")
            if (probeLogged.add(m.name)) xlog("boolean lambda -> false: ${sigOf(m)}")
        } else {
            param.result = real
            if (probeLogged.add(m.name)) {
                xlog("pass through ${sigOf(m)} real=${real?.javaClass?.name}")
            }
        }
    }
    /**
     * 直接走进程级 DexKit bridge 查方法，**不经过 DexKitCache**。
     *
     * 原因：`DexKitSupport.findMethodsByStrings` 会把「空结果」也写进缓存（EMPTY），
     * 一旦首次在错误的时机查空，后面的延时重试就永远读到空结果，重试成了摆设。
     */
    private fun queryMethods(
        context: Context,
        cl: ClassLoader,
        mp: String?,
        vararg strings: String
    ): List<Method> {
        val key = strings.joinToString("|")
        memo[key]?.let { return it }
        val list = DexKitSupport.withBridge(context, cl, mp) { bridge ->
            runCatching {
                bridge.findMethod {
                    matcher {
                        usingStrings(*strings)
                    }
                }.mapNotNull { it.getMethodInstance(cl) }
            }.getOrDefault(emptyList())
        }.orEmpty()
        if (list.isNotEmpty()) memo[key] = list
        return list
    }

    private val memo = java.util.concurrent.ConcurrentHashMap<String, List<Method>>()

    // ── 锚点 2：改进版朋友圈的自动播放协程体 ─────────────────────────
    private fun hookImproveAutoPlay(context: Context, cl: ClassLoader, mp: String?): Int {
        val queries = listOf(
            arrayOf(ANCHOR_INVOKE, "$ANCHOR_IMPROVE_TAG\$autoPlay\$2"),
            arrayOf("autoPlay\$2", ANCHOR_IMPROVE_TAG),
            arrayOf(ANCHOR_INVOKE, ANCHOR_IMPROVE_TAG)
        )
        var n = 0
        for (q in queries) {
            val methods = queryMethods(context, cl, mp, *q)
            if (methods.isEmpty()) {
                xlog("dexkit[${q.joinToString("+")}] hits=0")
                continue
            }
            xlog("dexkit[${q.joinToString("+")}] hits=${methods.size}: " + methods.joinToString { sigOf(it) })
            for (m in methods) {
                // 关键：**不能按类名/内部类名筛选**。8.0.79 里这个协程体的壳类被混淆成
                // `l3$b` 这种，`contains('$')` / `contains("autoPlay")` 全不成立，
                // 1.2.80/1.2.81 就是这样把唯一命中的 invoke 过滤掉、hook 数恒为 0。
                // DexKit 的字符串锚点已经是强约束（同时用到 "invoke" 与 ImproveAutoPlayManager），
                // 命中即 hook —— 与 WeKit 的 usingEqStrings 行为一致。
                if (!isLambdaInvoke(m)) {
                    xlog("skip non-lambda ${sigOf(m)}")
                    continue
                }
                if (hookGate(m, "improveAutoPlay")) n++
            }
        }
        return n
    }

    /** lambda 的入口方法：名字含 invoke，且无参（协程体/Function 实现） */
    private fun isLambdaInvoke(m: Method): Boolean =
        m.name.startsWith(ANCHOR_INVOKE) && m.parameterTypes.isEmpty()

    // ── 兜底：类名反射（类名未被混淆的版本） ────────────────────────
    private fun hookByClassName(cl: ClassLoader): Int {
        var n = 0
        runCatching {
            val util = Class.forName(FQ_SNS_UTIL, false, cl)
            for (m in util.declaredMethods) {
                if (m.name != ANCHOR_CHECK) continue
                if (hookGate(m, "checkAutoPlayClass")) n++
            }
        }.onFailure { xlog("$FQ_SNS_UTIL not found (fallback)") }
        runCatching {
            val mgr = Class.forName(FQ_IMPROVE_MGR, false, cl)
            for (inner in mgr.declaredClasses) {
                if (!inner.simpleName.contains("autoPlay", ignoreCase = true)) continue
                for (m in inner.declaredMethods) {
                    if (m.name != ANCHOR_INVOKE) continue
                    if (hookGate(m, "improveAutoPlayClass")) n++
                }
            }
        }.onFailure { xlog("$FQ_IMPROVE_MGR not found (fallback)") }
        xlog("class-name fallback hooked=$n")
        return n
    }

    // ── 延时重试：插件 dex / 朋友圈模块可能晚于 bootstrap 加载 ─────────
    private fun scheduleRetry(context: Context, cl: ClassLoader, mp: String?) {
        if (retries >= 3) return
        val delay = when (retries) {
            0 -> 8_000L
            1 -> 25_000L
            else -> 60_000L
        }
        retries++
        runCatching {
            val app = context.applicationContext ?: context
            Handler(Looper.getMainLooper()).postDelayed({
                if (hookedSigs.isNotEmpty()) return@postDelayed
                xlog("retry #$retries (delay=${delay}ms)")
                val n = hookAll(app, cl, mp)
                xlog("retry #$retries hooked=$n")
                if (n > 0) {
                    installed.set(true)
                    report(true, "延时重试命中 $n 处")
                } else {
                    scheduleRetry(app, cl, mp)
                }
            }, delay)
        }.onFailure { xlog("schedule retry fail: ${it.message}") }
    }

    private fun isEnabled(): Boolean = runCatching {
        PublicConfigStore.getBoolean(KEY, true)
    }.getOrDefault(true)

    private fun isBool(t: Class<*>?): Boolean =
        t == Boolean::class.javaPrimitiveType || t == Boolean::class.javaObjectType

    private fun note(where: String) {
        val c = blocked.incrementAndGet()
        if (c <= 3 || c % 100 == 0) xlog("blocked #$c via $where")
    }

    /** 命中但开关关闭：只打前几次，用于区分「hook 没被调用」和「开关没开」 */
    private fun noteDisabled(where: String) {
        val c = disabledHits.incrementAndGet()
        if (c <= 3) xlog("hit but disabled #$c via $where")
    }

    private fun report(ok: Boolean, detail: String) {
        runCatching {
            io.github.wfly.core.startup.FeatureHookRegistry
                .reportRuntime("朋友圈视频不自动播放", ok, detail)
        }
    }

    private fun xlog(msg: String) {
        runCatching { Log.i(TAG, msg) }
        runCatching { XposedBridge.log("[$TAG] $msg") }
    }
}
