package io.github.wfly.core.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * WFly 自有 Xposed 兼容层（libxposed API 100，适配 LSPosed 1.9.x）。
 *
 * API 100 以「带注解的 Hooker 类」注册钩子：@XposedHooker 类里的静态 @BeforeInvocation /
 * @AfterInvocation 方法由框架回调。本层把多个 XC_MethodHook 回调映射到同一个 Hooker 类，
 * 通过内部优先级 + 线程内派发序号区分同方法的多个回调，并保留 before/after 语义。
 */
object XposedBridge {
    @JvmField
    val BOOTCLASSLOADER: ClassLoader? = ClassLoader.getSystemClassLoader()

    @Volatile
    private var module: XposedModule? = null

    private val handles = Collections.synchronizedList(mutableListOf<Any>())
    private val hookSeq = AtomicLong(0)

    private const val MIN_PRIORITY = -10_000
    private const val MAX_PRIORITY = 10_000
    private const val PRIORITY_SCALE = 100_000
    private const val PRIORITY_TIE_SPAN = PRIORITY_SCALE - 1

    private class HookEntry(
        val executable: Executable,
        val callback: XC_MethodHook,
        val order: Long,
        val effectivePriority: Int
    )

    private val registry = ConcurrentHashMap<Member, CopyOnWriteArrayList<HookEntry>>()

    private class DispatchFrame(val entries: List<HookEntry>) {
        var next = 0
    }

    private val dispatchState = ThreadLocal.withInitial { HashMap<Member, DispatchFrame>() }

    @JvmStatic
    fun initModern(module: XposedModule) {
        this.module = module
    }

    @JvmStatic
    fun getXposedVersion(): Int = XposedInterface.API

    @JvmStatic
    fun snapshotHandles(): List<Any> = synchronized(handles) { handles.toList() }

    @JvmStatic
    fun clearTrackedHandles() {
        synchronized(handles) { handles.clear() }
    }

    @JvmStatic
    fun log(text: String) {
        Log.e("WFly-Xposed", text)
        runCatching { module?.log(text) }
    }

    @JvmStatic
    fun log(t: Throwable) {
        Log.e("WFly-Xposed", t.message ?: t.javaClass.name, t)
        runCatching { module?.log(t.message ?: t.javaClass.name, t) }
    }

    @JvmStatic
    fun hookMethod(member: Member, callback: XC_MethodHook): XC_MethodHook.Unhook {
        val executable = member as? Executable
            ?: throw IllegalArgumentException("Only methods and constructors can be hooked: $member")
        val activeModule = module ?: error("libxposed module is not initialized")

        val priority = callback.priority.coerceIn(MIN_PRIORITY, MAX_PRIORITY)
        val list = registry.computeIfAbsent(executable) { CopyOnWriteArrayList() }
        // 同一原始 priority 的回调按注册顺序先注册先执行：分配互不相同的内部优先级。
        val samePriorityCount = list.count { it.effectivePriority / PRIORITY_SCALE == priority }
        val tie = (PRIORITY_TIE_SPAN - samePriorityCount.coerceAtMost(PRIORITY_TIE_SPAN))
        val effectivePriority = priority * PRIORITY_SCALE + tie
        val entry = HookEntry(executable, callback, hookSeq.incrementAndGet(), effectivePriority)
        val updated = (list + entry).sortedWith(
            compareByDescending<HookEntry> { it.effectivePriority }.thenBy { it.order }
        )
        list.clear()
        list.addAll(updated)

        val handle: Any = when (executable) {
            is Method -> activeModule.hook(executable, effectivePriority, LegacyHooker100::class.java)
            is Constructor<*> -> {
                @Suppress("UNCHECKED_CAST")
                activeModule.hook(
                    executable as Constructor<Any>,
                    effectivePriority,
                    LegacyHooker100::class.java
                )
            }
            else -> throw IllegalArgumentException("Unsupported executable: $executable")
        }
        handles.add(handle)
        return XC_MethodHook.Unhook(member, callback) {
            handles.remove(handle)
            registry[executable]?.remove(entry)
            runCatching { (handle as XposedInterface.MethodUnhooker<*>).unhook() }
        }
    }

    /** 由 LegacyHooker100 的 @BeforeInvocation 静态方法回调。 */
    @JvmStatic
    fun before100(callback: XposedInterface.BeforeHookCallback): LegacyHooker100.HookContext? {
        val member = callback.member
        val entries = registry[member]?.toList().orEmpty()
        if (entries.isEmpty()) return null

        val state = dispatchState.get()
        var frame = state[member]
        if (frame == null || frame.next >= frame.entries.size) {
            frame = DispatchFrame(entries)
            state[member] = frame
        }
        val entry = frame.entries.getOrNull(frame.next) ?: return null
        frame.next += 1

        val param = XC_MethodHook.MethodHookParam().also {
            it.method = member
            it.thisObject = callback.thisObject
            it.args = callback.args
        }
        try {
            entry.callback.callBefore(param)
        } catch (t: Throwable) {
            log(t)
        }

        // API 100 的 args 是同一引用数组；若回调替换了 param.args，需要把内容写回框架数组。
        val apiArgs = callback.args
        if (param.args !== apiArgs) {
            val count = minOf(param.args.size, apiArgs.size)
            System.arraycopy(param.args, 0, apiArgs, 0, count)
        }

        if (param.returnEarly) {
            val error = param.throwable
            if (error != null) callback.throwAndSkip(error) else callback.returnAndSkip(param.result)
            // 框架会跳过本方法剩余 before 回调，下一次调用需要从新帧开始。
            state.remove(member)
        }
        return LegacyHooker100.HookContext(entry.callback, param)
    }

    /** 由 LegacyHooker100 的 @AfterInvocation 静态方法回调。 */
    @JvmStatic
    fun after100(callback: XposedInterface.AfterHookCallback, context: LegacyHooker100.HookContext?) {
        if (context == null) return
        val param = context.param
        param.method = callback.member
        param.thisObject = callback.thisObject
        param.args = callback.args

        val originalThrowable = callback.throwable
        if (originalThrowable != null) {
            param.setThrowableFromOriginal(originalThrowable)
        } else {
            param.setResultFromOriginal(callback.result)
        }

        try {
            context.callback.callAfter(param)
        } catch (t: Throwable) {
            log(t)
        }

        if (param.returnEarly) {
            val error = param.throwable
            if (error != null) callback.setThrowable(error) else callback.setResult(param.result)
        }
    }

    @JvmStatic
    fun unhookMethod(member: Member, callback: XC_MethodHook) {
        // 单条 hook 通过 hookMethod 返回的 Unhook 撤销；这里仅兜底移除派发登记。
        registry[member]?.removeAll { it.callback === callback }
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
            member is Method && activeModule != null ->
                activeModule.invokeOrigin(member, thisObject, *actualArgs)
            member is Method -> member.apply { isAccessible = true }.invoke(thisObject, *actualArgs)
            member is Constructor<*> && activeModule != null -> {
                @Suppress("UNCHECKED_CAST")
                activeModule.newInstanceOrigin(member as Constructor<Any>, *actualArgs)
            }
            member is Constructor<*> -> member.apply { isAccessible = true }.newInstance(*actualArgs)
            else -> null
        }
    }

    @JvmStatic
    fun emptyUnhookSet(): Set<XC_MethodHook.Unhook> = Collections.emptySet()
}
