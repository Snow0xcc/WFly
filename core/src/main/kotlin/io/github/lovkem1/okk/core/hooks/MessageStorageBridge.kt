package io.github.lovkem1.okk.core.hooks

import android.content.ContentValues
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 微信消息库入口的进程级共享缓存。
 *
 * 由 AntiRevokeHook 已有的 DexKit 探针（SEND_TIP_LOG 锚点，f9.Nb）注册一次，
 * 撤后恢复与语音转发共用，不新增 DexKit 扫描 / 不重复反射解析。
 */
object MessageStorageBridge {
    @Volatile private var storage: Any? = null

    /** f9.Nb(com.tencent.mm.storage.e9, boolean) -> long：插入消息并 doNotify 刷新列表 */
    @Volatile private var insertMethod: Method? = null

    @Volatile private var messageClass: Class<*>? = null

    /** 微信消息库（WCDB / SQLiteDatabase），由数据库探针注册一次 */
    @Volatile private var dbInstance: Any? = null

    fun registerDb(db: Any) {
        if (dbInstance == null) dbInstance = db
    }

    fun register(storageInstance: Any, insert: Method, msgSample: Any? = null) {
        registerStorage(storageInstance)
        registerInsert(insert)
        if (msgSample != null) registerMessageClass(msgSample.javaClass)
    }

    /** install 期即可登记 f9.Nb 方法对象，不必等到该方法首次被调用。 */
    fun registerInsert(method: Method) {
        if (insertMethod == null) insertMethod = method.apply { isAccessible = true }
    }

    /** 任意 f9 实例方法被调用时登记消息库实例。 */
    fun registerStorage(instance: Any) {
        if (storage == null) storage = instance
    }

    fun registerMessageClass(clazz: Class<*>) {
        if (messageClass == null) messageClass = clazz
    }

    /**
     * install 期主动解析 MsgInfoStorage 单例：遍历若干已知持有类的静态无参方法，
     * 取返回类型为 f9 的实例。纯反射、一次执行，不新增 DexKit 扫描。
     */
    fun resolveStorageFromClassLoader(classLoader: ClassLoader) {
        if (storage != null) return
        val f9 = runCatching { classLoader.loadClass("com.tencent.mm.storage.f9") }.getOrNull() ?: return
        val holders = listOf(
            "com.tencent.mm.kernel.a", "com.tencent.mm.kernel.b",
            "com.tencent.mm.model.c", "com.tencent.mm.model.bg",
            "com.tencent.mm.plugin.messenger.foundation.a1"
        )
        for (name in holders) {
            val clazz = runCatching { classLoader.loadClass(name) }.getOrNull() ?: continue
            for (m in clazz.declaredMethods) {
                if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                if (m.parameterTypes.isNotEmpty()) continue
                if (!f9.isAssignableFrom(m.returnType)) continue
                val instance = runCatching {
                    m.isAccessible = true
                    m.invoke(null)
                }.getOrNull() ?: continue
                registerStorage(instance)
                xlog("storage resolved via $name.${m.name}")
                return
            }
        }
    }

    /**
     * 语音转发按需补齐入口：防撤回回退到撤回前拦截体系后不再代为注册，
     * 这里直接反射 f9.Nb 并复用已解析的 f9 单例，不新增 DexKit 扫描。
     */
    fun ensureReady(classLoader: ClassLoader): Boolean {
        if (ready()) return true
        if (insertMethod == null) {
            val f9 = runCatching { classLoader.loadClass("com.tencent.mm.storage.f9") }.getOrNull()
            if (f9 != null) {
                var c: Class<*>? = f9
                var found: Method? = null
                while (c != null && found == null) {
                    found = c.declaredMethods.firstOrNull {
                        it.name == "Nb" && it.parameterTypes.isNotEmpty()
                    }
                    c = c.superclass
                }
                found?.let {
                    registerInsert(it)
                    registerMessageClass(it.parameterTypes[0])
                    xlog("insert method resolved via reflection: $it")
                }
            }
        }
        resolveStorageFromClassLoader(classLoader)
        if (messageClass == null) {
            runCatching { classLoader.loadClass("com.tencent.mm.storage.e9") }
                .getOrNull()?.let { registerMessageClass(it) }
        }
        return ready()
    }

    fun ready(): Boolean = storage != null && insertMethod != null

    /** 插入一条消息；f9.Nb 内部会 doNotify，聊天列表会重新 bind（气泡样式随之重新应用）。 */
    fun insert(msgInfo: Any): Long? {
        val st = storage ?: return null
        val m = insertMethod ?: return null
        return runCatching {
            val result = when (m.parameterTypes.size) {
                2 -> m.invoke(st, msgInfo, false)
                3 -> m.invoke(st, msgInfo, false, false)
                else -> m.invoke(st, msgInfo)
            }
            (result as? Number)?.toLong()
        }.onFailure {
            xlog("insert fail: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    /** 构造空消息对象（e9(String talker)）；失败时回退无参构造。 */
    fun newMessage(classLoader: ClassLoader, talker: String): Any? {
        val clazz = messageClass ?: runCatching {
            classLoader.loadClass("com.tencent.mm.storage.e9")
        }.getOrNull() ?: return null
        return runCatching {
            val ctor = clazz.getConstructor(String::class.java)
            ctor.newInstance(talker)
        }.getOrElse {
            runCatching { clazz.getConstructor().newInstance() }.getOrNull()
        }
    }

    /** 直接把 ContentValues 插入 message 表（DB 兜底路径）。 */
    fun insertValues(values: ContentValues): Long? {
        val db = dbInstance ?: run {
            xlog("insertValues skip: no db instance")
            return null
        }
        return runCatching {
            val insert = findMethod(
                db.javaClass, "insert",
                String::class.java, String::class.java, ContentValues::class.java
            )
            val conflict = findMethod(
                db.javaClass, "insertWithOnConflict",
                String::class.java, String::class.java, ContentValues::class.java,
                Int::class.javaPrimitiveType!!
            )
            val result = when {
                insert != null -> {
                    insert.isAccessible = true
                    insert.invoke(db, "message", null, values)
                }
                conflict != null -> {
                    conflict.isAccessible = true
                    conflict.invoke(db, "message", null, values, 0)
                }
                else -> {
                    xlog("insertValues fail: no insert method on ${db.javaClass.name}")
                    null
                }
            }
            (result as? Number)?.toLong()
        }.onFailure {
            xlog("insertValues fail: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg params: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            val m = runCatching { c!!.getDeclaredMethod(name, *params) }.getOrNull()
            if (m != null) return m
            c = c.superclass
        }
        return null
    }

    /** f9.Nb 不可用时手动触发消息列表刷新（Log5/s0.doNotify）。 */
    fun notifyStorage() {
        val st = storage ?: run {
            xlog("notifyStorage skip: no storage instance")
            return
        }
        runCatching {
            var c: Class<*>? = st.javaClass
            while (c != null) {
                c.declaredMethods.firstOrNull { it.name == "doNotify" && it.parameterTypes.isEmpty() }
                    ?.let {
                        it.isAccessible = true
                        it.invoke(st)
                        return
                    }
                c = c.superclass
            }
        }
    }

    fun setField(target: Any, name: String, value: Any?): Boolean {
        val f: Field = findField(target.javaClass, name) ?: return false
        return runCatching {
            f.isAccessible = true
            val coerced = coerce(f.type, value)
            f.set(target, coerced)
            true
        }.getOrDefault(false)
    }

    private fun coerce(type: Class<*>, value: Any?): Any? {
        if (value == null) return when (type) {
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Boolean.TYPE -> false
            else -> null
        }
        if (type.isInstance(value)) return value
        return when (type) {
            java.lang.Integer.TYPE, java.lang.Integer::class.java -> (value as? Number)?.toInt()
            java.lang.Long.TYPE, java.lang.Long::class.java -> (value as? Number)?.toLong()
            java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> value.toString().toBooleanStrictOrNull()
            java.lang.String::class.java -> value.toString()
            else -> null
        }
    }

    fun getField(target: Any, name: String): Any? {
        val f = findField(target.javaClass, name) ?: return null
        return runCatching {
            f.isAccessible = true
            f.get(target)
        }.getOrNull()
    }

    private fun findField(clazz: Class<*>, name: String): Field? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            c.declaredFields.firstOrNull { it.name == name }?.let { return it }
            c = c.superclass
        }
        return null
    }

    private fun xlog(msg: String) {
        android.util.Log.i("OKK-MsgStorage", msg)
        runCatching {
            io.github.lovkem1.okk.core.xposed.XposedBridge.log("[OKK-MsgStorage] $msg")
        }
    }
}
