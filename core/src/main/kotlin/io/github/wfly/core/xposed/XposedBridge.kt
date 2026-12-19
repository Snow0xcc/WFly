package io.github.wfly.core.xposed

import android.util.Log
import androidx.annotation.Keep
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * WFly 自有 Xposed 兼容层（libxposed API 102）。
 *
 * 保留 XC_MethodHook 风格的 before/after 回调，业务代码无需感知现代 API；
 * 底层全部走 XposedInterface.hook() / Hooker / Invoker，并使用 API 102 的
 * setId + HookHandle 支持热重载期间的 hook 追踪与替换。
 */
object XposedBridge {
    @JvmField
    val BOOTCLASSLOADER: ClassLoader? = ClassLoader.getSystemClassLoader()

    @Volatile
    private var module: XposedModule? = null

    /** 所有已安装的 hook 句柄，热重载时通过 getOldHookHandles() 交回框架。 */
    private val handles = Collections.synchronizedList(mutableListOf<XposedInterface.HookHandle>())
    private val hookSeq = AtomicLong(0)

    @JvmStatic
    fun initModern(module: XposedModule) {
        this.module = module
    }

    @JvmStatic
    fun getXposedVersion(): Int = 102

    /** 当前进程已安装的 hook 句柄快照（热重载 onHotReloaded 用）。 */
    @JvmStatic
    fun snapshotHandles(): List<XposedInterface.HookHandle> = synchronized(handles) { handles.toList() }

    /** 清理由本兼容层追踪的全部句柄（热重载提交后由框架替换/释放）。 */
    @JvmStatic
    fun clearTrackedHandles() {
        synchronized(handles) { handles.clear() }
    }

    @JvmStatic
    fun log(text: String) {
        Log.e("WFly-Xposed", text)
        runCatching { module?.log(Log.INFO, "WFly-Xposed", text, null) }
    }

    @JvmStatic
    fun log(t: Throwable) {
        Log.e("WFly-Xposed", t.message ?: t.javaClass.name, t)
        runCatching { module?.log(Log.ERROR, "WFly-Xposed", t.message ?: t.javaClass.name, t) }
    }

    @JvmStatic
    fun hookMethod(member: Member, callback: XC_MethodHook): XC_MethodHook.Unhook {
        val executable = member as? Executable
            ?: throw IllegalArgumentException("Only methods and constructors can be hooked: $member")
        val activeModule = module ?: error("libxposed module is not initialized")
        val hookId = "wfly-${hookSeq.incrementAndGet()}-${executable.name}"
        val handle = activeModule.hook(executable)
            .setId(hookId)
            .setPriority(callback.priority)
            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
            .intercept(LegacyHooker(executable, callback))
        handles.add(handle)
        return XC_MethodHook.Unhook(member, callback) {
            handles.remove(handle)
            handle.unhook()
        }
    }

    @Keep
    private class LegacyHooker(
        private val executable: Executable,
        private val callback: XC_MethodHook
    ) : XposedInterface.Hooker {
        @Keep
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val param = XC_MethodHook.MethodHookParam().also {
                it.method = executable
                it.thisObject = chain.thisObject
                it.args = chain.args.toTypedArray()
            }

            try {
                callback.callBefore(param)
            } catch (t: Throwable) {
                log(t)
            }

            if (!param.returnEarly) {
                try {
                    // 必须把 param.args 回传给原方法：API 102 的 proceed(Object[]) 不会自动
                    // 读取 hook 里对 args 的修改，省略参数会让所有「改参数」型 hook 静默失效。
                    param.setResultFromOriginal(chain.proceed(param.args))
                } catch (t: Throwable) {
                    param.setThrowableFromOriginal(t)
                }
            }

            try {
                callback.callAfter(param)
            } catch (t: Throwable) {
                log(t)
            }

            param.throwable?.let { throw it }
            return param.result
        }
    }

    @JvmStatic
    fun unhookMethod(member: Member, callback: XC_MethodHook) {
        // 单个 hook 通过 hookMethod 返回的 Unhook 撤销；此路径在 WFly 无调用方。
    }

    @JvmStatic
    fun hookAllMethods(
        clazz: Class<*>,
        methodName: String,
        callback: XC_MethodHook
    ): Set<XC_MethodHook.Unhook> = clazz.declaredMethods
        .filter { it.name == methodName }
        .map { hookMethod(it, callback) }
        .toSet()

    @JvmStatic
    fun hookAllConstructors(clazz: Class<*>, callback: XC_MethodHook): Set<XC_MethodHook.Unhook> =
        clazz.declaredConstructors.map { hookMethod(it, callback) }.toSet()

    @JvmStatic
    @Throws(Throwable::class)
    fun invokeOriginalMethod(member: Member, thisObject: Any?, args: Array<Any?>?): Any? {
        val actualArgs = args ?: emptyArray()
        val activeModule = module
        return when {
            member is Method && activeModule != null -> {
                val invoker = activeModule.getInvoker(member)
                invoker.setType(XposedInterface.Invoker.Type.ORIGIN)
                invoker.invoke(thisObject, *actualArgs)
            }
            member is Method -> member.apply { isAccessible = true }.invoke(thisObject, *actualArgs)
            // CtorInvoker 无 setType：newInstance 即调用原始构造。
            member is Constructor<*> && activeModule != null ->
                activeModule.getInvoker(member).newInstance(*actualArgs)
            member is Constructor<*> -> member.apply { isAccessible = true }.newInstance(*actualArgs)
            else -> null
        }
    }

    @JvmStatic
    fun emptyUnhookSet(): Set<XC_MethodHook.Unhook> = Collections.emptySet()
}
