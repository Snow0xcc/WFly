package io.github.wfly.core.utils

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 判断一条微信消息是否为「自己发出的」，统一多处 Hook 的重复反射实现。
 *
 * 微信的消息对象里 `field_isSend == 1` 表示自己发出；部分版本没有该字段，
 * 退回到零参方法。反射结果按消息 Class 缓存，避免每条消息逐层 find field/method。
 *
 * 两个入口保持原有语义差异：
 * - [isSelf]：优先字段，再 getIsSend/isSend（RealNameTail / MemberTitle 原逻辑）
 * - [isSelfWithShortName]：额外兜底 E0（ChatEnhanceHook 原 readIsSend 逻辑）
 *   E0 是短名，可能撞其它语义，只在原调用方明确需要时启用。
 */
object MessageSendState {
    private class Accessor(
        val field: Field?,
        val getIsSend: Method?,
        val isSend: Method?,
        val e0: Method?
    ) {
        companion object {
            fun resolve(clazz: Class<*>): Accessor {
                var field: Field? = null
                var c: Class<*>? = clazz
                while (c != null && c != Any::class.java && field == null) {
                    field = runCatching { c!!.getDeclaredField("field_isSend") }
                        .getOrNull()
                        ?.also { it.isAccessible = true }
                    c = c.superclass
                }
                fun zeroArg(name: String): Method? =
                    runCatching {
                        clazz.methods.firstOrNull {
                            it.name == name && it.parameterTypes.isEmpty()
                        }?.also { it.isAccessible = true }
                    }.getOrNull()
                return Accessor(field, zeroArg("getIsSend"), zeroArg("isSend"), zeroArg("E0"))
            }
        }
    }

    private val cache = ConcurrentHashMap<Class<*>, Accessor>()

    private fun accessor(message: Any): Accessor =
        cache.getOrPut(message.javaClass) { Accessor.resolve(message.javaClass) }

    /**
     * 字段/方法「取到了值」就定论，不再继续 fallback——与原三处实现一致：
     * 原代码 when(v) 命中 Number/Boolean 直接 return，其它类型返回 false 且不再试方法。
     */
    private fun asBoolean(value: Any?): Boolean = when (value) {
        is Number -> value.toInt() == 1
        is Boolean -> value
        else -> false
    }

    private fun readField(accessor: Accessor, message: Any): Boolean? =
        accessor.field?.let { f -> runCatching { asBoolean(f.get(message)) }.getOrNull() }

    private fun readMethod(accessor: Accessor, message: Any, method: Method?): Boolean? =
        method?.let { m -> runCatching { asBoolean(m.invoke(message)) }.getOrNull() }

    /** 字段优先，再 getIsSend/isSend；永不扫 E0 短名。 */
    fun isSelf(message: Any): Boolean {
        val a = accessor(message)
        return readField(a, message)
            ?: readMethod(a, message, a.getIsSend)
            ?: readMethod(a, message, a.isSend)
            ?: false
    }

    /** ChatEnhanceHook 原 readIsSend 语义：字段 → isSend → E0。 */
    fun isSelfWithShortName(message: Any): Boolean {
        val a = accessor(message)
        return readField(a, message)
            ?: readMethod(a, message, a.isSend)
            ?: readMethod(a, message, a.e0)
            ?: false
    }
}
