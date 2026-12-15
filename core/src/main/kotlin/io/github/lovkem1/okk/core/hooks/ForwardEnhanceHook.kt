package io.github.lovkem1.okk.core.hooks

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 转发消息增强。
 *
 * 设计取舍：不重建/重发消息体（历史方案证明复杂且易闪退），而是把长按到的消息
 * 归一成 msgId + talker + type，交给微信自带的转发 Activity（MsgRetransmitUI）。
 * 由微信自己从消息库取出完整对象并完成转发，因此文本、图片、语音(34)、视频、
 * 文件、卡片、以及收藏转发进会话的语音等全类型都能被原生转发流程覆盖。
 *
 * 类定位优先用 DexKit 特征串，写死类名仅作多版本候选并包在 runCatching 内；
 * 任何反射/DEX 失败都被吞掉，绝不向宿主抛异常。
 */
object ForwardEnhanceHook {
    private const val TAG = "OKK-ForwardEnhance"
    private const val KEY = "forward_enhance"
    private const val MENU_TITLE = "\u8f6c\u53d1\u589e\u5f3a"
    /** 与 EditMessageHook 的 1212368196 等既有 id 错开，避免误触其它功能。 */
    private const val MENU_ID = 0x4F4B4644

    private val installed = AtomicBoolean(false)
    private var menuCreateHooked = false
    private var menuSelectHooked = false
    private var longPressHooked = false

    @Volatile private var activeRef: ForwardEnhanceLogic.ForwardRef? = null
    /** 长按捕获到的原始消息对象（com.tencent.mm.storage.e9），交给原生转发入口使用。 */
    @Volatile private var activeMsg: Any? = null
    @Volatile private var activeView: WeakReference<View>? = null
    @Volatile private var activeAt = 0L
    @Volatile private var addingMenu = false
    @Volatile private var pendingVoice: PendingVoice? = null
    /** 语音转发已由自定义任务接手：短时间内压制 MsgRetransmitUI.y7 的原生补发。 */
    @Volatile private var voiceForwardHandledAt = 0L

    private data class PendingVoice(
        val msgId: Long,
        val fileName: String,
        val durationSec: Int,
        val ts: Long
    )

    fun install(context: Context, classLoader: ClassLoader, modulePath: String?) {
        if (!installed.compareAndSet(false, true)) return
        xlog("install enabled=${isEnabled()}")
        hookLongPress()
        runCatching { hookLegacyMenu(classLoader) }
        runCatching { hookConcreteMenu(context, classLoader, modulePath) }
        val effective = menuCreateHooked || menuSelectHooked || longPressHooked
        FeatureHookRegistry.reportEffective(
            "ForwardEnhance",
            effective,
            if (effective) "转发增强入口已注入（create=$menuCreateHooked select=$menuSelectHooked longPress=$longPressHooked）"
            else "入口未命中（微信版本可能变化）"
        )
        xlog("install done create=$menuCreateHooked select=$menuSelectHooked longPress=$longPressHooked")
        runCatching { traceRetransmitUi(classLoader) }.onFailure { xlog("trace retransmit fail: ${it.message}") }
    }

    /** 诊断：跟踪 MsgRetransmitUI 方法调用，定位语音转发在哪一步被丢弃。 */
    private fun traceRetransmitUi(classLoader: ClassLoader) {
        val clazz = XposedHelpers.findClass("com.tencent.mm.ui.transmit.MsgRetransmitUI", classLoader)
        for (m in clazz.declaredMethods) {
            if (m.name == "<init>" || m.name == "<clinit>") continue
            runCatching {
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        xlog("MRU> ${m.name}(${param.args?.joinToString { it?.javaClass?.simpleName ?: "null" }?.take(80)})")
                        if (m.name == "onCreate") {
                            runCatching {
                                val intent = XposedHelpers.callMethod(param.thisObject, "getIntent") as? Intent
                                if (intent != null) {
                                    val user = intent.getStringExtra("Retr_MsgTalker")
                                    val keys = intent.extras?.keySet()?.joinToString(",") ?: ""
                                    xlog(
                                        "MRU extras type=${intent.getIntExtra("Retr_Msg_Type", -1)} " +
                                            "id=${intent.getLongExtra("Retr_Msg_Id", -1)} talkerLen=${user?.length ?: -1} " +
                                            "file=${intent.getStringExtra("Retr_File_Name")?.takeLast(40)} " +
                                            "contentLen=${intent.getStringExtra("Retr_Msg_content")?.length ?: -1} " +
                                            "len=${intent.getIntExtra("Retr_length", -1)} scene=${intent.getIntExtra("Retr_Scene", -1)} " +
                                            "forwardScene=${intent.getIntExtra("Retr_From_Chatting_Forward_Scene", -1)} keys=$keys"
                                    )
                                }
                            }.onFailure { xlog("MRU extras dump fail: ${it.message}") }
                        }
                        if (m.name == "o7" || m.name == "onActivityResult") {
                            runCatching {
                                val obj = param.thisObject
                                fun fi(n: String) = runCatching { XposedHelpers.getObjectField(obj, n) }.getOrNull()
                                xlog(
                                    "MRU state e=${fi("e")} f=${fi("f")} g=${fi("g")?.toString()?.takeLast(40)} " +
                                        "i=${fi("i")?.toString()?.length} h=${fi("h")} v=${fi("v")} o=${fi("o")} " +
                                        "n=${fi("n")} args=${param.args?.joinToString { it?.toString()?.take(30) ?: "null" }}"
                                )
                            }.onFailure { xlog("MRU state dump fail: ${it.message}") }
                        }
                        // 语音由自定义发送任务接手后，y7 的原生转发会按错误的 appmsg 类型
                        // 把语音补发到当前（源）会话，必须一并压制。
                        if (m.name == "y7" && System.currentTimeMillis() - voiceForwardHandledAt in 0..10_000L) {
                            xlog("voice forward: suppressed native y7 retransmit")
                            param.setResult(null)
                            return
                        }
                        if (m.name == "o7") {
                            runCatching { interceptVoiceSend(param) }.onFailure { xlog("voice intercept fail: ${it.message}") }
                        }
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        if (m.name == "onCreate" || m.name == "o7" || m.name == "y7" || m.name == "onActivityResult") {
                            xlog("MRU< ${m.name} result=${param.result}")
                            if (m.name == "o7" || m.name == "onActivityResult") {
                                runCatching {
                                    val obj = param.thisObject
                                    fun fi(n: String) = runCatching { XposedHelpers.getObjectField(obj, n) }.getOrNull()
                                    xlog("MRU state-after e=${fi("e")} f=${fi("f")} g=${fi("g")?.toString()?.takeLast(40)} h=${fi("h")}")
                                }
                            }
                        }
                    }
                })
            }
        }
        xlog("MsgRetransmitUI traced methods=${clazz.declaredMethods.size}")
        runCatching {
            val x3 = XposedHelpers.findClass("com.tencent.mm.ui.chatting.x3", classLoader)
            for (m in x3.declaredMethods) {
                if (m.name != "h" && m.name != "e" && m.name != "c") continue
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        val msgArg = param.args?.firstOrNull { it != null && it.javaClass.name.startsWith("com.tencent.mm.storage.") }
                        val t = runCatching { XposedHelpers.callMethod(msgArg, "getType") }.getOrNull()
                        val raw = runCatching { XposedHelpers.callMethod(msgArg, "j") }.getOrNull()
                        val id = runCatching { XposedHelpers.callMethod(msgArg, "getMsgId") }.getOrNull()
                        xlog("X3> ${m.name}(${param.args?.joinToString { it?.javaClass?.simpleName ?: "null" }?.take(100)}) msgType=$t rawContentLen=${(raw as? String)?.length} id=$id")
                    }
                })
            }
            val n3 = XposedHelpers.findClass("com.tencent.mm.ui.chatting.n3", classLoader)
            for (m in n3.declaredMethods) {
                if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                if (m.name.length > 2) continue
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        val arg0 = param.args?.getOrNull(0)
                        val extra = if (arg0 is String) " strLen=${arg0.length}" else ""
                        xlog("N3< ${m.name} result=${param.result}$extra")
                    }
                })
            }
            // 语音消息放行：x3.h 单条转发入口会用 n3.y/n3.j 过滤特殊卡片消息，
            // 对 type=34 语音会被误判成 0x19000031 高标志消息直接 return，导致「选择器能开但确认无反应」。
            // 这里在转发增强启用时强制放行语音消息，让语音/收藏语音走完原生 x3.h 发送流程。
            fun isVoiceMsg(arg: Any?): Boolean {
                if (arg == null) return false
                val t = runCatching { XposedHelpers.callMethod(arg, "getType") as? Int }.getOrNull() ?: return false
                return (t and 0xFFFF) == 34
            }
            n3.declaredMethods.firstOrNull { it.name == "y" && it.parameterTypes.size == 1 }?.let { my ->
                runCatching {
                    my.isAccessible = true
                    XposedBridge.hookMethod(my, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            if (isVoiceMsg(param.args.getOrNull(0))) {
                                param.result = true
                                xlog("voice pass n3.y")
                            }
                        }
                    })
                }
            }
            n3.declaredMethods.firstOrNull { it.name == "j" && it.parameterTypes.size == 1 }?.let { mj ->
                runCatching {
                    mj.isAccessible = true
                    XposedBridge.hookMethod(mj, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            if (isVoiceMsg(param.args.getOrNull(0))) {
                                param.result = false
                                xlog("voice pass n3.j")
                            }
                        }
                    })
                }
            }
            xlog("x3/n3 traced")
        }.onFailure { xlog("trace x3/n3 fail: ${it.message}") }
    }

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY, false) }.getOrDefault(false)

    // ── 1. 长按捕获任意类型的消息 ─────────────────────────────────────────────
    private fun hookLongPress() {
        runCatching {
            val method = View::class.java.getDeclaredMethod("performLongClick")
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isEnabled()) return
                        val view = param.thisObject as? View ?: return
                        if (!inChatting(view)) return
                        val message = resolveMessageFromView(view) ?: return
                        val ref = ForwardEnhanceLogic.extract(message) ?: return
                        activeRef = ref
                        activeMsg = message
                        activeView = WeakReference(view)
                        activeAt = System.currentTimeMillis()
                        xlog("long press captured msgId=${ref.msgId} talkerLen=${ref.talker.length} type=${ref.msgType}")
                    }
                }
            })
            longPressHooked = true
            xlog("long-press observer installed")
        }.onFailure { xlog("long-press observer fail: ${it.message}") }
    }

    /** 从气泡 View 的 tag / 父链 / 对象图里找消息对象，覆盖文本与语音等所有气泡。 */
    private fun resolveMessageFromView(view: View): Any? {
        runCatching {
            ForwardEnhanceLogic.messageFromTag(view.tag)?.let { return it }
            ForwardEnhanceLogic.findMessageObject(view.tag)?.let { return it }
            ForwardEnhanceLogic.findMessageObject(view)?.let { return it }
            var current: Any? = view.parent
            repeat(10) {
                if (current !is View) return@repeat
                ForwardEnhanceLogic.messageFromTag(current.tag)?.let { return it }
                ForwardEnhanceLogic.findMessageObject(current.tag)?.let { return it }
                current = current.parent
            }
        }
        return null
    }

    /**
     * 语音消息微信原生不支持转发：x3.b 会把它当未知类型（Retr_Msg_Type=12 走 appmsg 解析），
     * 确认后静默失败。这里复用原生会话选择器，用户点「发送」进入 MsgRetransmitUI.o7 时，
     * 直接用微信自己的语音发送任务（fj0.d -> nj0.x -> gj0.f.Mj）把原语音文件发给目标会话。
     */
    private fun interceptVoiceSend(param: XC_MethodHook.MethodHookParam) {
        val pv = pendingVoice ?: return
        if (System.currentTimeMillis() - pv.ts > 180_000L) {
            pendingVoice = null
            return
        }
        val obj = param.thisObject
        val users = runCatching { XposedHelpers.getObjectField(obj, "h") as? List<*> }.getOrNull() ?: return
        val names = users.mapNotNull { it as? String }.filter { it.isNotBlank() }
        if (names.isEmpty()) return
        val msgId = runCatching {
            XposedHelpers.findField(obj.javaClass, "f").getLong(obj)
        }.getOrDefault(-1L)
        if (msgId > 0L && msgId != pv.msgId) return
        val ctx = obj as? Context ?: return
        var okCount = 0
        for (u in names) {
            val ok = runCatching { sendVoiceToUser(ctx, u, pv.fileName, pv.durationSec) }
                .onFailure { xlog("sendVoiceToUser fail talkerLen=${u.length}: ${it.message}") }
                .getOrDefault(false)
            if (ok) okCount++
        }
        pendingVoice = null
        voiceForwardHandledAt = System.currentTimeMillis()
        xlog("voice forward sent ok=$okCount/${names.size} talkers=$names file=${pv.fileName.takeLast(48)} dur=${pv.durationSec}")
        // Mj(sendSync) 在 LifecycleScope 上启动发送协程，立即 finish 会取消任务，
        // 使消息永远停在「正在发送中」。延迟关闭 Activity，给发送任务启动/落库留出时间。
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { XposedHelpers.callMethod(obj, "finish") }
            }, 1500L)
        }.onFailure { runCatching { XposedHelpers.callMethod(obj, "finish") } }
        param.setResult(null)
    }

    private fun sendVoiceToUser(context: Context, talker: String, fileName: String, durationSec: Int): Boolean {
        if (fileName.isBlank()) return false
        val cl = context.classLoader
        val taskCls = XposedHelpers.findClass("fj0.d", cl)
        val task = newInstance(taskCls, talker, fileName)
        XposedHelpers.findField(taskCls, "h").setInt(task, durationSec)
        XposedHelpers.findField(taskCls, "i").setInt(task, 0)
        val coroutineCls = XposedHelpers.findClass("nj0.x", cl)
        val coroutine = newInstance(coroutineCls, task)
        val svcCls = XposedHelpers.findClass("gj0.f", cl)
        val n0 = XposedHelpers.findClass("ni5.n0", cl)
        val svcMethod = n0.declaredMethods.firstOrNull {
            it.name == "c" && it.parameterCount == 1 && it.parameterTypes[0] == Class::class.java
        } ?: error("ni5.n0.c(Class) not found")
        svcMethod.isAccessible = true
        val svc = svcMethod.invoke(null, svcCls)
            ?: error("service gj0.f is null")
        val oCls = XposedHelpers.findClass("mj0.o", cl)
        val c0Cls = XposedHelpers.findClass("qq3.c0", cl)
        val m = oCls.methods.firstOrNull { it.name == "Mj" && it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(c0Cls) }
            ?: oCls.declaredMethods.firstOrNull { it.name == "Mj" && it.parameterCount == 1 }
            ?: error("mj0.o.Mj not found")
        m.isAccessible = true
        xlog("voice task talker=$talker file=$fileName dur=$durationSec svc=${svc.javaClass.name} send=${m.declaringClass.name}.${m.name}")
        m.invoke(svc, coroutine)
        return true
    }

    private fun newInstance(clazz: Class<*>, vararg args: Any?): Any {
        val ctor = clazz.declaredConstructors.firstOrNull { it.parameterCount == args.size }
            ?: clazz.declaredConstructors.firstOrNull()
            ?: error("no constructor for ${clazz.name}")
        ctor.isAccessible = true
        return ctor.newInstance(*args)
    }

    private fun parseVoiceDuration(content: String): Int {
        // 自己发送的语音 content 形如 "wxid_xxx:1684:0"，中间是以毫秒计的语音长度；
        // 之前只解析收藏/接收语音的 XML，导致转发后时长错误显示为 1 秒。
        Regex("""^[^:]+:(\d+):\d+$""").find(content)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { raw ->
            return if (raw > 120L) Math.round(raw / 1000.0).toInt().coerceIn(1, 60) else raw.toInt().coerceIn(1, 60)
        }
        Regex("""voicelength\s*=\s*"(\d+)"""").find(content)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { raw ->
            return if (raw > 120L) Math.round(raw / 1000.0).toInt().coerceAtLeast(1) else raw.toInt().coerceAtLeast(1)
        }
        Regex("""voicelength\s*=\s*'(\d+)'""").find(content)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { raw ->
            return if (raw > 120L) Math.round(raw / 1000.0).toInt().coerceAtLeast(1) else raw.toInt().coerceAtLeast(1)
        }
        return 1
    }

    private fun strGetter(msg: Any?, name: String): String {
        if (msg == null) return ""
        return runCatching {
            val m = msg.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() && it.returnType == String::class.java }
                ?: return@runCatching ""
            m.isAccessible = true
            (m.invoke(msg) as? String).orEmpty()
        }.getOrDefault("")
    }

    // ── 2. 菜单注入：先走写死候选/系统 MenuBuilder 的轻量路径 ────────────────────
    private fun hookLegacyMenu(classLoader: ClassLoader) {
        var hooked = 0
        for (name in listOf(
            "l75.g4", "m75.g4", "k75.g4", "n75.g4", "l65.g4", "l85.g4",
            "l75.f4", "l75.h4"
        )) {
            runCatching {
                val clazz = XposedHelpers.findClass(name, classLoader)
                if (!Menu::class.java.isAssignableFrom(clazz)) return@runCatching
                for (m in clazz.declaredMethods.filter { it.name == "add" }) {
                    runCatching {
                        m.isAccessible = true
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching {
                                    if (!isEnabled()) return
                                    ensureItem(param.thisObject as? Menu ?: return)
                                }
                            }
                        })
                        hooked++
                    }
                }
            }
        }
        runCatching {
            val mb = XposedHelpers.findClass("com.android.internal.view.menu.MenuBuilder", classLoader)
            for (m in mb.declaredMethods.filter { it.name == "add" }) {
                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            runCatching {
                                if (!isEnabled()) return
                                ensureItem(param.thisObject as? Menu ?: return)
                            }
                        }
                    })
                    hooked++
                }
            }
        }
        xlog("legacy menu hooks=$hooked")
    }

    // ── 3. 菜单注入 + 选择：DexKit 精确定位微信具体方法 ───────────────────────────
    private fun hookConcreteMenu(context: Context, classLoader: ClassLoader, modulePath: String?) {
        runCatching {
            io.github.lovkem1.okk.core.compat.DexKitSupport.withBridge(context, classLoader, modulePath) { bridge ->
                // create: 与 EditMessageHook 同锚点，定位 chatting.viewitems 的菜单创建方法
                runCatching {
                    bridge.findMethod {
                        searchPackages("com.tencent.mm.ui.chatting.viewitems")
                        matcher { usingEqStrings("MicroMsg.ChattingItem", "msg is null!") }
                    }.forEach { result ->
                        val m = runCatching { descriptorToMethod(result.descriptor, classLoader) }.getOrNull() ?: return@forEach
                        if (hookCreateMethod(m)) menuCreateHooked = true
                    }
                }
                // create 兜底：按稳定的方法名 onCreateMMMenu + ContextMenu 参数定位
                runCatching {
                    bridge.findMethod {
                        searchPackages("com.tencent.mm.ui.chatting")
                        matcher { name("onCreateMMMenu") }
                    }.take(40).forEach { result ->
                        val m = runCatching { result.descriptor.let { descriptorToMethod(it, classLoader) } }.getOrNull() ?: return@forEach
                        if (m.parameterTypes.any { android.view.ContextMenu::class.java.isAssignableFrom(it) }) {
                            if (hookCreateMethod(m)) menuCreateHooked = true
                        }
                    }
                }
                // select: onMMMenuItemSelected(MenuItem, int)
                runCatching {
                    bridge.findMethod {
                        searchPackages("com.tencent.mm.ui.chatting")
                        matcher {
                            name("onMMMenuItemSelected")
                            returnType(Void.TYPE)
                            paramTypes(MenuItem::class.java, Int::class.javaPrimitiveType!!)
                        }
                    }.forEach { result ->
                        val m = runCatching { result.descriptor.let { descriptorToMethod(it, classLoader) } }.getOrNull() ?: return@forEach
                        if (hookSelectMethod(m)) menuSelectHooked = true
                    }
                }
            }
        }.onFailure { xlog("concrete menu hook fail: ${it.javaClass.simpleName}: ${it.message}") }
        runCatching { hookSystemMenuItemClick(classLoader) }
    }

    /** 系统 MenuItemImpl.invoke 兜底点击分发，确保在微信自带回调不触发时仍能响应。 */
    private fun hookSystemMenuItemClick(classLoader: ClassLoader) {
        runCatching {
            val impl = XposedHelpers.findClass("com.android.internal.view.menu.MenuItemImpl", classLoader)
            val invoke = impl.declaredMethods.firstOrNull {
                it.name == "invoke" && it.parameterTypes.isEmpty()
            } ?: return@runCatching
            invoke.isAccessible = true
            XposedBridge.hookMethod(invoke, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isEnabled()) return
                        val item = param.thisObject as? MenuItem ?: return
                        if (item.itemId != MENU_ID) return
                        dispatchForward()
                        param.setResult(true)
                    }
                }
            })
            xlog("system MenuItemImpl.invoke hook installed")
        }.onFailure { xlog("system menu item hook fail: ${it.message}") }
    }

    private fun hookCreateMethod(method: Method): Boolean {
        val hasMenu = method.parameterTypes.any { Menu::class.java.isAssignableFrom(it) }
        if (!hasMenu) return false
        val hasView = method.parameterTypes.any { View::class.java.isAssignableFrom(it) }
        return runCatching {
            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isEnabled()) return
                        val menu = param.args.firstOrNull { it is Menu } as? Menu ?: return
                        // 若菜单创建方法带 View，直接从该行重新取消息更准；否则沿用长按捕获的 activeRef
                        val row = param.args.firstOrNull { it is View } as? View
                        if (row != null) {
                            val message = resolveMessageFromView(row)
                            val ref = message?.let { ForwardEnhanceLogic.extract(it) }
                            if (ref != null) {
                                activeRef = ref
                                activeMsg = message
                                activeView = WeakReference(row)
                                activeAt = System.currentTimeMillis()
                            }
                        }
                        ensureItem(menu)
                        xlog("create menu bound hasView=$hasView msgId=${activeRef?.msgId}")
                    }
                }
            })
            true
        }.getOrElse {
            xlog("create menu hook fail ${method.declaringClass.name}: ${it.message}")
            false
        }
    }

    private fun hookSelectMethod(method: Method): Boolean {
        if (method.parameterTypes.size != 2 ||
            method.parameterTypes[0] != MenuItem::class.java ||
            method.parameterTypes[1] != Int::class.javaPrimitiveType ||
            method.returnType != Void.TYPE
        ) return false
        return runCatching {
            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isEnabled()) return
                        val item = param.args.firstOrNull { it is MenuItem } as? MenuItem ?: return
                        if (item.itemId != MENU_ID) {
                            val title = runCatching { item.title?.toString() }.getOrNull().orEmpty()
                            if (title == "撤回" || title == "删除") {
                                xlog("menu item clicked title=$title activeMsg=${activeRef?.msgId}")
                                if (title == "撤回") {
                                    AntiRevokeHook.onRevokeActionClicked(activeRef?.msgId ?: 0L)
                                    // 保留自己撤回：本地内存改写发生在写库/网络请求之前，只能从点击入口吞掉
                                    if (AntiRevokeHook.shouldSwallowSelfRevokeClick()) {
                                        xlog("SWALLOWED self revoke menu click (chat select)")
                                        param.setResult(null)
                                    }
                                }
                            }
                            return
                        }
                        dispatchForward()
                        param.setResult(null)
                    }
                }
            })
            true
        }.getOrElse {
            xlog("select menu hook fail ${method.declaringClass.name}: ${it.message}")
            false
        }
    }

    private fun ensureItem(menu: Menu) {
        if (addingMenu) return
        val ref = activeRef
        if (ref == null || !ref.isForwardable || System.currentTimeMillis() - activeAt > 10_000L) return
        addingMenu = true
        try {
            val item = menu.findItem(MENU_ID) ?: menu.add(0, MENU_ID, 0, MENU_TITLE)
            item.title = MENU_TITLE
            runCatching { item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER) }
            item.setOnMenuItemClickListener {
                runCatching { dispatchForward() }
                true
            }
            xlog("forward menu added msgId=${ref.msgId}")
        } catch (t: Throwable) {
            xlog("forward menu add fail: ${t.message}")
        } finally {
            addingMenu = false
        }
    }

    // ── 4. 触发微信原生转发 ────────────────────────────────────────────────────
    private fun dispatchForward() {
        val ref = activeRef
        if (ref == null || !ref.isForwardable || System.currentTimeMillis() - activeAt > 15_000L) {
            toast("当前消息不可转发，请重新长按")
            return
        }
        val view = activeView?.get()
        val ctx = view?.context
        if (ctx == null) {
            toast("无法获取会话环境")
            return
        }
        if ((ref.msgType and 0xFFFF) == 34) {
            val msg = activeMsg
            val fileName = strGetter(msg, "u0")
            val content = strGetter(msg, "j")
            val duration = parseVoiceDuration(content)
            pendingVoice = PendingVoice(ref.msgId, fileName, duration, System.currentTimeMillis())
            xlog(
                "voice prepared msgId=${ref.msgId} file=$fileName dur=$duration " +
                    "contentLen=${content.length} content=${content.take(120)}"
            )
        } else {
            pendingVoice = null
        }
        val started = launchRetransmit(ctx, ref, activeMsg)
        toast(if (started) "已打开转发" else "转发失败，请重试")
        xlog("dispatchForward msgId=${ref.msgId} type=${ref.msgType} started=$started")
    }

    /**
     * 解析转发 Activity 类名：稳定类名多版本可直接加载时优先用它（无 DEX 扫描开销），
     * 仅当加载失败才用 DexKit 按特征串兜底。
     */
    private fun retransmitClassName(cl: ClassLoader?, context: Context): String {
        if (cl != null) {
            // 写死的类名必须能真正加载才用，避免走到不存在的类导致 startActivity 失败
            if (runCatching { cl.loadClass(ForwardEnhanceLogic.RETRANSMIT_ACTIVITY) }.getOrNull() != null) {
                return ForwardEnhanceLogic.RETRANSMIT_ACTIVITY
            }
            runCatching {
                val clz = io.github.lovkem1.okk.core.compat.DexKitSupport.findClassByStrings(
                    context, cl, null, "MicroMsg.MsgRetransmitUI"
                )
                if (clz != null && Activity::class.java.isAssignableFrom(clz)) return clz.name
            }
        }
        return ForwardEnhanceLogic.RETRANSMIT_ACTIVITY
    }

    private fun launchRetransmit(
        context: Context,
        ref: ForwardEnhanceLogic.ForwardRef,
        msg: Any?
    ): Boolean {
        // 首选：调用微信自带的单条转发入口 ChattingEditModeRetransmitMsg.doJob
        // (com.tencent.mm.ui.chatting.x3.b)。它内部会按消息真实类型计算
        // Retr_Msg_Type / Retr_Msg_content / Retr_File_Name 等参数并启动 MsgRetransmitUI。
        // 之前直接启动 MsgRetransmitUI 时传的是消息真实 type（34/1/49/0x19000031…），
        // 而 Retr_Msg_Type 期望的是转发场景枚举（3/4/5/7/8/9/12/13/15…），
        // 结果 scene=0 落到 "unknown type" 分支直接 finish —— 会话选择器能开但确认后无效。
        if (launchViaNativeEntry(context, ref, msg)) return true
        // 兜底：原生入口不可用时仍走手工 Intent（至少能打开会话选择器）
        return launchByIntent(context, ref)
    }

    private fun launchViaNativeEntry(
        context: Context,
        ref: ForwardEnhanceLogic.ForwardRef,
        msg: Any?
    ): Boolean {
        if (msg == null) return false
        return runCatching {
            val cl = context.classLoader ?: ForwardEnhanceHook::class.java.classLoader
            val clazz = XposedHelpers.findClass("com.tencent.mm.ui.chatting.x3", cl)
            val method = clazz.declaredMethods.firstOrNull {
                it.name == "b" && it.parameterTypes.size == 10 && Modifier.isStatic(it.modifiers)
            } ?: return@runCatching false
            method.isAccessible = true
            val list = ArrayList<Any>(1).also { it.add(msg) }
            val isGroup = ref.talker.endsWith("@chatroom")
            // 与原生 x3.d → x3.c → x3.b 的调用一致：scene=1，回调传 null（x3.b 内已做判空）
            val result = method.invoke(null, context, list, isGroup, ref.talker, 1, null, 0, 0, 0, false)
            xlog("native forward entry x3.b result=$result msgClass=${msg.javaClass.name} isGroup=$isGroup type=${ref.msgType}")
            result == true
        }.getOrElse {
            xlog("native forward entry fail: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    private fun launchByIntent(context: Context, ref: ForwardEnhanceLogic.ForwardRef): Boolean {
        return runCatching {
            val cl = runCatching { context.classLoader }.getOrNull()
                ?: ForwardEnhanceHook::class.java.classLoader
            val className = retransmitClassName(cl, context)
            val intent = Intent()
            intent.setClassName("com.tencent.mm", className)
            intent.putExtra(ForwardEnhanceLogic.EXTRA_MSG_ID, ref.msgId)
            intent.putExtra(ForwardEnhanceLogic.EXTRA_TALKER, ref.talker)
            intent.putExtra(ForwardEnhanceLogic.EXTRA_TYPE, retransmitTypeFor(ref.msgType))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (context is Activity) {
                context.startActivity(intent)
            } else {
                (context.applicationContext ?: context).startActivity(intent)
            }
            true
        }.getOrElse {
            xlog("launchRetransmit fail: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    /**
     * 兜底用：把消息 type 粗略映射到 MsgRetransmitUI 的转发场景枚举，
     * 避免把消息真实 type（1/34/49…）直接塞进 Retr_Msg_Type 被当成 unknown type。
     */
    private fun retransmitTypeFor(msgType: Int): Int {
        val raw = msgType and 0xFFFF
        return when {
            raw == 34 -> 3            // 语音
            raw == 3 -> 3             // 图片
            raw == 43 -> 4            // 视频
            raw == 49 -> 12           // appmsg/收藏卡片/链接
            raw in setOf(1, 11, 21, 31, 36) -> 4  // 文本
            else -> 4
        }
    }

    // ── 工具 ───────────────────────────────────────────────────────────────────
    private fun inChatting(view: View): Boolean {
        var current: Any? = view
        repeat(16) {
            val name = (current as? View)?.javaClass?.name ?: return@repeat
            if (name.contains("ChatFooter")) return false
            if (name.contains("chatting", ignoreCase = true)) return true
            current = (current as? View)?.parent
        }
        return false
    }

    private fun descriptorToMethod(descriptor: String, classLoader: ClassLoader): Method {
        val arrow = descriptor.indexOf("->")
        val argsStart = descriptor.indexOf('(', arrow)
        require(arrow > 1 && argsStart > arrow) { descriptor }
        val className = descriptor.substring(1, arrow - 1).replace('/', '.')
        val methodName = descriptor.substring(arrow + 2, argsStart)
        val signature = descriptor.substring(argsStart)
        var clazz: Class<*>? = classLoader.loadClass(className)
        while (clazz != null) {
            clazz.declaredMethods.firstOrNull { m -> m.name == methodName && methodSignature(m) == signature }?.let {
                it.isAccessible = true
                return it
            }
            clazz = clazz.superclass
        }
        error("method not found: $descriptor")
    }

    private fun methodSignature(method: Method): String = buildString {
        append('(')
        method.parameterTypes.forEach { append(typeSignature(it)) }
        append(')')
        append(typeSignature(method.returnType))
    }

    private fun typeSignature(type: Class<*>): String {
        if (type.isPrimitive) return when (type) {
            java.lang.Integer.TYPE -> "I"
            java.lang.Void.TYPE -> "V"
            java.lang.Boolean.TYPE -> "Z"
            java.lang.Character.TYPE -> "C"
            java.lang.Byte.TYPE -> "B"
            java.lang.Short.TYPE -> "S"
            java.lang.Float.TYPE -> "F"
            java.lang.Long.TYPE -> "J"
            java.lang.Double.TYPE -> "D"
            else -> "V"
        }
        if (type.isArray) return type.name.replace('.', '/')
        return "L${type.name.replace('.', '/')};"
    }

    private fun toast(msg: String) {
        runCatching { Toast.makeText(linkedContext(), msg, Toast.LENGTH_SHORT).show() }
    }

    private fun linkedContext(): Context? = activeView?.get()?.context

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { XposedBridge.log("[$TAG] $msg") }
    }
}
