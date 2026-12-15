package io.github.lovkem1.okk.core.hooks

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 转发增强的纯逻辑层（无 Android 依赖，可单测）。
 *
 * 目标是把「长按到的任意消息对象」归一成微信原生转发所需的最小三元组：
 * msgId（本地消息 id）、talker（会话 username）、type（消息类型）。
 * 拿到这三元组后由 Hook 层拼装 Intent 交给微信自己的 MsgRetransmitUI，
 * 由微信完成真正的转发（含语音/图片/视频/文件/卡片/收藏语音等全类型）。
 */
internal object ForwardEnhanceLogic {

    /** 微信原生转发 Activity 的稳定类名（8.0.x 全版本非混淆）。 */
    const val RETRANSMIT_ACTIVITY = "com.tencent.mm.ui.transmit.MsgRetransmitUI"

    /** 微信 MsgRetransmitUI.onCreate 从 Intent 读取的 key（已由 8.0.79 dex 反查确认）。 */
    const val EXTRA_MSG_ID = "Retr_Msg_Id"
    const val EXTRA_TALKER = "Retr_MsgTalker"
    const val EXTRA_TYPE = "Retr_Msg_Type"

    /** 语音消息类型值；转发增强不按类型过滤，仅用于诊断与单测标注。 */
    const val TYPE_VOICE = 34

    /** 归一后的转发引用。msgId>0 且 talker 非空才算可转发。 */
    data class ForwardRef(val msgId: Long, val talker: String, val msgType: Int) {
        val isForwardable: Boolean get() = msgId > 0L && talker.isNotBlank()
    }

    /**
     * 从一个疑似消息对象里读出转发三元组。
     * 只读 getter 或同名字段，不做任何写操作；失败返回 null。
     */
    fun extract(message: Any?): ForwardRef? {
        if (message == null) return null
        if (!isMessageClass(message.javaClass)) return null
        val msgId = readNumber(message, "getMsgId", "getMsgID", "field_msgId", "msgId", "msgID")?.toLong() ?: 0L
        val talker = readString(message, "getTalker", "getTalkerUserName", "field_talker", "talker", "field_username").orEmpty()
        val type = readNumber(message, "getType", "field_type", "type")?.toInt() ?: 0
        val ref = ForwardRef(msgId, talker, type)
        return if (ref.isForwardable) ref else null
    }

    /** 是否是可识别的微信消息对象类。 */
    fun isMessageObject(value: Any): Boolean = isMessageClass(value.javaClass)

    private fun isMessageClass(clazz: Class<*>): Boolean {
        var current: Class<*>? = clazz
        while (current != null) {
            if (current.name.startsWith("com.tencent.mm.storage.")) return true
            current = current.superclass
        }
        return false
    }

    private fun readString(target: Any, vararg names: String): String? {
        for (name in names) {
            val method = allMethods(target.javaClass).firstOrNull {
                it.name == name && it.parameterTypes.isEmpty() && it.returnType == String::class.java
            }
            if (method != null) {
                val value = runCatching {
                    method.isAccessible = true
                    method.invoke(target) as? String
                }.getOrNull()
                if (!value.isNullOrBlank()) return value
            }
            val field = allFields(target.javaClass).firstOrNull {
                it.name == name && it.type == String::class.java
            }
            if (field != null) {
                val value = runCatching {
                    field.isAccessible = true
                    field.get(target) as? String
                }.getOrNull()
                if (!value.isNullOrBlank()) return value
            }
        }
        return null
    }

    private fun readNumber(target: Any, vararg names: String): Number? {
        for (name in names) {
            val method = allMethods(target.javaClass).firstOrNull {
                it.name == name && it.parameterTypes.isEmpty() &&
                    Number::class.java.isAssignableFrom(boxType(it.returnType))
            }
            if (method != null) {
                val value = runCatching {
                    method.isAccessible = true
                    method.invoke(target) as? Number
                }.getOrNull()
                if (value != null) return value
            }
            val field = allFields(target.javaClass).firstOrNull {
                it.name == name && Number::class.java.isAssignableFrom(boxType(it.type))
            }
            if (field != null) {
                val value = runCatching {
                    field.isAccessible = true
                    field.get(target) as? Number
                }.getOrNull()
                if (value != null) return value
            }
        }
        return null
    }

    private fun boxType(type: Class<*>): Class<*> = when (type) {
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        else -> type
    }

    private fun allMethods(clazz: Class<*>): Sequence<Method> = sequence {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            yieldAll(current.declaredMethods.asSequence())
            current = current.superclass
        }
    }

    private fun allFields(clazz: Class<*>): Sequence<Field> = sequence {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            yieldAll(current.declaredFields.asSequence())
            current = current.superclass
        }
    }

    /** 给定 tag/view 对象，尝试直接取到消息对象或其一级包装里的消息对象。 */
    fun messageFromTag(tag: Any?): Any? {
        if (tag == null) return null
        if (isMessageObject(tag) && extract(tag)?.isForwardable == true) return tag
        val getter = allMethods(tag.javaClass).firstOrNull {
            it.parameterTypes.isEmpty() && isMessageClass(it.returnType)
        }
        runCatching {
            getter?.isAccessible = true
            getter?.invoke(tag)
        }.getOrNull()?.let { message ->
            if (isMessageObject(message) && extract(message)?.isForwardable == true) return message
        }
        val field = allFields(tag.javaClass).firstOrNull { isMessageClass(it.type) }
        return runCatching {
            field?.isAccessible = true
            field?.get(tag)
        }.getOrNull()?.takeIf { isMessageObject(it) && extract(it)?.isForwardable == true }
    }

    /** 在对象图里深度优先找消息对象，带 identity 去重与深度上限。 */
    fun findMessageObject(root: Any?, depth: Int = 0, seen: MutableSet<Any> = identitySet()): Any? {
        if (root == null || depth > MAX_DEPTH || !seen.add(root)) return null
        messageFromTag(root)?.let { return it }
        if (root is Map<*, *>) {
            for (value in root.values) {
                findMessageObject(value, depth + 1, seen)?.let { return it }
            }
            return null
        }
        if (root is Iterable<*>) {
            for (value in root) {
                findMessageObject(value, depth + 1, seen)?.let { return it }
            }
            return null
        }
        if (root is Array<*>) {
            for (value in root) {
                findMessageObject(value, depth + 1, seen)?.let { return it }
            }
            return null
        }
        val name = root.javaClass.name
        if (name.startsWith("java.") || name.startsWith("kotlin.")) return null
        for (field in allFields(root.javaClass)) {
            if (field.type.isPrimitive || field.type.isArray || field.type == String::class.java) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(root)
            }.getOrNull() ?: continue
            findMessageObject(value, depth + 1, seen)?.let { return it }
        }
        return null
    }

    private fun identitySet(): MutableSet<Any> =
        Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

    private const val MAX_DEPTH = 5
}
