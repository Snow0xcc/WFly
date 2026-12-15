package io.github.lovkem1.okk.core.hooks

import android.view.View
import android.widget.TextView
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** Resolves the group sender and nickname view from a bound WeChat message row. */
internal object MessageBindingIdentity {
    data class Identity(val room: String, val sender: String, val isGroup: Boolean)

    private val fileSizeText = Regex(".*\\d+(?:\\.\\d+)?\\s*(?:B|KB|MB|GB|TB).*")
    private val fileNameText =
        Regex(".*\\.(?:docx?|xlsx?|pptx?|pdf|zip|rar|7z|txt|apk|jpg|jpeg|png|gif|mp4|mp3|m4a|wav)(?:\\s|$).*", RegexOption.IGNORE_CASE)
    private val nicknameFieldCache = ConcurrentHashMap<Class<*>, Field?>()
    private val senderMethodCache = ConcurrentHashMap<Class<*>, Method?>()
    /**
     * 性能：readString 每次线性扫描 declaredMethods，改为按 class+方法名缓存。
     *
     * 必须用 [Optional] 包一层 —— `ConcurrentHashMap` **不允许 null value**，而
     * `getOrPut {}` 内部是 `putIfAbsent(key, value)`：lambda 返回 null 时直接
     * `NullPointerException`（见 `ConcurrentHashMap.putVal`）。之前这里缓存 `Method?`
     * 导致「方法名没命中」的第一次调用就抛 NPE，被外层兜住后 resolve 永远返回 null，
     * 头衔 / 实名尾字全套功能因此从未真正执行过。
     */
    private val stringMethodCache = ConcurrentHashMap<String, Optional<Method>>()

    /** 一次性打印失败堆栈：MemberTitle / RealNameTail 都在这里抛 NPE，必须定位到行。 */
    private val failedStages = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val dumpedClasses = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun note(message: String) {
        runCatching { android.util.Log.i("OKK-BindIdentity", message) }
        runCatching {
            io.github.lovkem1.okk.core.xposed.XposedBridge.log("[OKK-BindIdentity] $message")
        }
    }

    private inline fun <T> guarded(stage: String, block: () -> T): T? = try {
        block()
    } catch (t: Throwable) {
        if (failedStages.add(stage)) {
            android.util.Log.e(
                "OKK-BindIdentity",
                "$stage FAILED: ${t.javaClass.name}: ${t.message}\n" + android.util.Log.getStackTraceString(t)
            )
            runCatching {
                io.github.lovkem1.okk.core.xposed.XposedBridge.log(
                    "[OKK-BindIdentity] $stage FAILED: ${t.javaClass.name}: ${t.message}\n" +
                        android.util.Log.getStackTraceString(t)
                )
            }
        }
        null
    }


    fun resolve(message: Any): Identity? = guarded("resolve") { resolveInternal(message) }

    private fun resolveInternal(message: Any): Identity? {
        val room = resolveTalker(message)?.trim()
        if (room.isNullOrEmpty()) {
            dumpShape(message.javaClass, "no talker")
            return null
        }
        if (!isChatroom(room)) {
            // 私聊：保持原样，不做任何结构兜底，返回 isGroup=false 让实名 Hook 直接跳过。
            return room.takeIf(::isUserId)?.let { Identity(room, room, false) }
        }
        val sender = senderFromMessage(message)
            ?: senderFromContent(readString(message, "getContent", "field_content", "content"))
            ?: findSenderByShape(message)
            ?: run {
                dumpShape(message.javaClass, "no sender room=${room.takeLast(12)}")
                return null
            }
        if (isChatroom(sender)) return null
        return Identity(room, sender, true)
    }

    /**
     * 取会话 talker。旧版只认 getTalker/field_talker/talker 三个名字，微信升级
     * （混淆类名 og5→gg5）后字段名会被重新混淆，反射必然落空 → identity=null →
     * 群聊实名/头衔整套功能被跳过。这里增加候选名 + 结构兜底。
     * 兜底只接受 @chatroom / @im.chatroom 形态，避免把私聊 wxid 误判成群聊。
     */
    private fun resolveTalker(message: Any): String? {
        readString(
            message,
            "getTalker", "field_talker", "talker",
            "getTalkerUserName", "field_talkerUserName", "talkerUserName",
            "getChatroomName", "field_chatroomName"
        )?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

        var cursor: Class<*>? = message.javaClass
        while (cursor != null && cursor != Any::class.java) {
            for (f in cursor.declaredFields) {
                if (f.type != String::class.java) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(message) as? String
                }.getOrNull()?.trim().orEmpty()
                if (v.isNotEmpty() && isChatroom(v)) return v
            }
            cursor = cursor.superclass
        }
        cursor = message.javaClass
        while (cursor != null && cursor != Any::class.java) {
            for (m in cursor.declaredMethods) {
                if (m.parameterTypes.isNotEmpty() || m.returnType != String::class.java) continue
                val v = runCatching {
                    m.isAccessible = true
                    m.invoke(message) as? String
                }.getOrNull()?.trim().orEmpty()
                if (v.isNotEmpty() && isChatroom(v)) return v
            }
            cursor = cursor.superclass
        }
        return null
    }

    /**
     * 发送者兜底：仅群聊路径调用。扫描 String 成员找 wxid_/userId 形态的值，
     * 排除 talker 自身（@chatroom）。所有反射访问 runCatching 兜底。
     */
    private fun findSenderByShape(message: Any): String? {
        var cursor: Class<*>? = message.javaClass
        while (cursor != null && cursor != Any::class.java) {
            for (f in cursor.declaredFields) {
                if (f.type != String::class.java) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(message) as? String
                }.getOrNull()?.trim()
                if (!v.isNullOrEmpty() && isUserId(v) && !isChatroom(v)) return v
            }
            cursor = cursor.superclass
        }
        return null
    }

    /** 首次解析失败时把消息类的 String 字段 / 零参 String 方法名打出来，省去一轮瞎猜。 */
    private fun dumpShape(clazz: Class<*>, reason: String) {
        if (!dumpedClasses.add(clazz.name)) return
        val fields = ArrayList<String>()
        val methods = ArrayList<String>()
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) if (f.type == String::class.java) fields += f.name
            for (m in c.declaredMethods) {
                if (m.parameterTypes.isEmpty() && m.returnType == String::class.java) methods += m.name
            }
            c = c.superclass
        }
        note(
            "shape $reason cls=${clazz.name} " +
                "strFields=${fields.take(40)} strMethods=${methods.take(40)}"
        )
    }

    fun nicknameView(holder: Any, itemView: View): TextView? =
        guarded("nicknameView") { nicknameViewInternal(holder, itemView) }

    private fun nicknameViewInternal(holder: Any, itemView: View): TextView? {
        // view.tag.userTV 字段直取（不猜 View 树）
        // ChatEnhance 传入的 holder 可能是 adapter 的 VH 或 tag 对象，都试一遍
        val targets = buildList {
            add(holder)
            itemView.tag?.let { add(it) }
            // holder 上的 itemView 字段有时另有 tag
            runCatching {
                var c: Class<*>? = holder.javaClass
                while (c != null && c != Any::class.java) {
                    for (f in c.declaredFields) {
                        if (View::class.java.isAssignableFrom(f.type)) {
                            f.isAccessible = true
                            val v = f.get(holder) as? View ?: continue
                            v.tag?.let { add(it) }
                        }
                    }
                    c = c.superclass
                }
            }
        }
        for (target in targets) {
            val field = nicknameFieldCache.computeIfAbsent(target.javaClass, ::findNicknameField)
                ?: continue
            val direct = runCatching {
                field.isAccessible = true
                field.get(target) as? TextView
            }.getOrNull()
            if (direct != null) {
                if (dumpedClasses.add("nick:" + target.javaClass.name)) {
                    note("nickname field ${target.javaClass.simpleName}#${field.name}")
                }
                return direct
            }
        }

        if (dumpedClasses.add("nickmiss:" + holder.javaClass.name)) {
            note(
                "nickname field missing: holder=${holder.javaClass.name} " +
                    "targets=${targets.joinToString(",") { it.javaClass.simpleName }}"
            )
        }

        val candidates = ArrayList<TextView>()
        collectTextViews(itemView, candidates)
        val picked = candidates
            .asSequence()
            .filter(::isLikelyNickname)
            .filterNot { it.text.toString().matches(Regex(".*\\d{1,2}:\\d{2}.*")) }
            .filterNot { it.text.toString().contains("小时前") || it.text.toString().contains("分钟前") }
            .filter { it.text.length <= 80 }
            .minByOrNull { it.top }
        if (picked != null && dumpedClasses.add("nickfallback:" + itemView.javaClass.name)) {
            note("nickname by fallback text=${picked.text.toString().take(20)} candidates=${candidates.size}")
        }
        return picked
    }

    private fun isLikelyNickname(view: TextView): Boolean {
        // 群聊对方消息的 userTV 可能短暂 GONE/INVISIBLE，仍要识别（字段直取）
        if (view.visibility == View.GONE && view.text.isNullOrBlank()) return false
        if (view.text?.isNotBlank() != true) return false
        val text = view.text.toString().trim()
        if (text.length > 80) return false
        if (text.matches(Regex(".*\\d{1,2}:\\d{2}.*"))) return false
        if (text.matches(fileSizeText) || text.matches(fileNameText)) return false
        if (text.contains("未下载") || text.contains("已下载") || text.contains("下载中") ||
            text.contains("已过期") || text.contains("微信网页版") || text.contains("个人名片") ||
            text.contains("转文字")) return false
        if (text.contains("以下为新消息") || text.contains("撤回了一条消息") ||
            text.contains("小时之前") || text.contains("分钟前") || text.contains("刚刚")) return false
        return true
    }

    private fun senderFromMessage(message: Any): String? {
        val method = senderMethodCache.computeIfAbsent(message.javaClass) { clazz ->
            allMethods(clazz).firstOrNull {
                it.parameterTypes.isEmpty() &&
                    it.returnType == String::class.java &&
                    it.name in setOf(
                        "R1", "P1", "o0", "x0", "j0", "getSender", "getSendTalker",
                        "getFromUsername", "getFromUser", "getSenderUsername"
                    )
            }?.apply { isAccessible = true }
        }
        val byMethod = runCatching { method?.invoke(message) as? String }.getOrNull()
        if (isUserId(byMethod)) return byMethod!!.trim()
        return readString(message, "getSender", "field_sender", "field_sendTalker", "sender")
            ?.trim()
            ?.takeIf(::isUserId)
    }

    private fun senderFromContent(content: String?): String? {
        val value = content.orEmpty()
        val split = listOf(":\r\n", ":\n")
            .map { value.indexOf(it) }
            .filter { it in 1..80 }
            .minOrNull()
            ?: return null
        return value.substring(0, split).trim().takeIf(::isUserId)
    }

    private fun findNicknameField(clazz: Class<*>): Field? {
        var current: Class<*>? = clazz
        var fallback: Field? = null
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (!TextView::class.java.isAssignableFrom(field.type)) continue
                val lower = field.name.lowercase()
                if (field.name == "userTV" || field.name == "brc") return field
                if (fallback == null && lower.contains("user")) fallback = field
            }
            current = current.superclass
        }
        return fallback
    }

    private fun readString(target: Any, vararg names: String): String? {
        for (name in names) {
            val cacheKey = target.javaClass.name + '#' + name
            val method = stringMethodCache.getOrPut(cacheKey) {
                Optional.ofNullable(
                    allMethods(target.javaClass).firstOrNull {
                        it.name == name && it.parameterTypes.isEmpty() && it.returnType == String::class.java
                    }?.also { it.isAccessible = true }
                )
            }.orElse(null)
            if (method != null) {
                runCatching {
                    method.isAccessible = true
                    method.invoke(target) as? String
                }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
            }
            var current: Class<*>? = target.javaClass
            while (current != null && current != Any::class.java) {
                runCatching {
                    val field = current.getDeclaredField(name)
                    field.isAccessible = true
                    field.get(target) as? String
                }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
                current = current.superclass
            }
        }
        return null
    }

    private fun allMethods(clazz: Class<*>): Sequence<Method> = sequence {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            yieldAll(current.declaredMethods.asSequence())
            current = current.superclass
        }
    }

    private fun collectTextViews(view: View, out: MutableList<TextView>) {
        if (view is TextView) out += view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) collectTextViews(view.getChildAt(i), out)
        }
    }

    private fun isDescendantOf(view: View, root: View): Boolean {
        var current: Any? = view
        while (current is View) {
            if (current === root) return true
            current = current.parent
        }
        return false
    }

    private fun isChatroom(value: String): Boolean =
        value.endsWith("@chatroom") || value.endsWith("@im.chatroom")

    private fun isUserId(value: String?): Boolean {
        val id = value?.trim().orEmpty()
        if (id.isEmpty() || isChatroom(id)) return false
        return id.startsWith("wxid_") ||
            (id.length in 6..80 && id.matches(Regex("[a-zA-Z][\\w@.\\-]+")))
    }
}
