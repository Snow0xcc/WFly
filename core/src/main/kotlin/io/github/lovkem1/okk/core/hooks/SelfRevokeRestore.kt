package io.github.lovkem1.okk.core.hooks

import android.content.ContentValues
import android.util.Log
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「自己撤回」的撤后恢复。
 *
 * 与旧方案（吞菜单点击 / 拦 DB 写 / 拦源头网络指令）不同：微信被允许完整执行撤回，
 * 模块只在撤回完成、原消息被删除或替换成撤回提示之后，把事先保存的完整原消息重新写回。
 *
 * 探针合并：WCDB 写、MsgInfoStorage ORM 变更、消息基类 setter 三处变更入口统一在此安装，
 * 共用一份快照缓存与一处恢复逻辑，不新增 DexKit 扫描。
 */
object SelfRevokeRestore {
    private const val TAG = "OKK-SelfRevokeRestore"
    private const val MESSAGE_TABLE = "message"
    private const val RECALL_TYPE = 10000
    private const val TTL_MS = 10L * 60L * 1000L
    private const val MAX_SNAPSHOTS = 600

    private val installed = AtomicBoolean(false)
    /** 恢复过程中的重入闸门：恢复插入会再次命中已 Hook 的 DB/ORM 方法，必须屏蔽递归。 */
    private val restoring = AtomicBoolean(false)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 原消息完整快照（含 ContentValues 全量键值，保证恢复数据完整） */
    data class Snapshot(
        val msgId: Long,
        val msgSvrId: Long,
        val seq: Long,
        val talker: String,
        val sender: String?,
        val isSend: Int,
        val status: Int,
        val type: Int,
        val content: String,
        val createTime: Long,
        val values: HashMap<String, Any?>,
        val at: Long = System.currentTimeMillis()
    ) {
        fun isComplete(): Boolean =
            msgId > 0L && talker.isNotBlank() && type != RECALL_TYPE &&
                content.isNotBlank() && createTime > 0L &&
                !AntiRevokeLogic.looksLikeRevoke(content)
    }

    private data class Pending(
        val ids: Set<Long>,
        val talker: String?,
        val reedit: Boolean,
        val source: String,
        val at: Long = System.currentTimeMillis()
    )

    /** msgId / msgSvrId / newMsgId → 快照 */
    private val snapshots = ConcurrentHashMap<Long, Snapshot>()
    /** talker:msgSvrId → 快照 */
    private val byTalkerSvr = ConcurrentHashMap<String, Snapshot>()
    /** 已恢复过的消息 id → 时间，避免重复插入 */
    private val restored = ConcurrentHashMap<Long, Long>()

    @Volatile private var pending: Pending? = null
    @Volatile private var sourceServerId = 0L
    @Volatile private var sourceTalker: String? = null
    @Volatile private var menuRevokeAt = 0L
    @Volatile private var menuMsgId = 0L

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        runCatching { hookWcdbWrites(classLoader) }
            .onFailure { xlog("hook wcdb fail: ${it.message}") }
        runCatching { hookStorageMutators(classLoader) }
            .onFailure { xlog("hook storage mutators fail: ${it.message}") }
        runCatching { hookMessageSetters(classLoader) }
            .onFailure { xlog("hook message setters fail: ${it.message}") }
        xlog("installed merged probes")
    }

    // ── 合并探针 ──────────────────────────────────────────────────────────────

    private fun hookWcdbWrites(classLoader: ClassLoader) {
        val impl = runCatching { XposedHelpers.findClass("b93.l", classLoader) }.getOrNull() ?: return
        var hooked = 0
        impl.declaredMethods.forEach { m ->
            val p = m.parameterTypes
            val hasCv = p.any { it == ContentValues::class.java }
            val isDelete = m.name == "delete" && p.size == 3 && p[0] == String::class.java
            if (!isDelete && !(hasCv && m.name in setOf("l", "m", "v", "p"))) return@forEach
            runCatching {
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val table = param.args.firstOrNull { it is String } as? String
                        val cv = param.args.firstOrNull { it is ContentValues } as? ContentValues
                        val where = param.args.firstOrNull {
                            it is String && it !== table
                        } as? String
                        onBeforeWrite(m.name, table, cv, where)
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        onAfterWrite(m.name)
                    }
                })
                hooked++
            }
        }
        xlog("wcdb probes=$hooked")
    }

    /** MsgInfoStorage ORM 变更（f9.ud/td/wd/Ad/Hc/Q1/Nb），参数是完整 e9 消息对象。 */
    private fun hookStorageMutators(classLoader: ClassLoader) {
        val f9 = runCatching { XposedHelpers.findClass("com.tencent.mm.storage.f9", classLoader) }.getOrNull()
            ?: return
        val names = setOf("ud", "td", "wd", "Ad", "Hc", "Q1", "Nb")
        var hooked = 0
        f9.declaredMethods.filter { it.name in names }.forEach { m ->
            if (!m.parameterTypes.any { it.name == "com.tencent.mm.storage.e9" }) return@forEach
            runCatching {
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        // 任意消息 ORM 调用都登记 f9 实例与 e9 类，供语音转发/撤后恢复共享
                        MessageStorageBridge.registerStorage(param.thisObject)
                        if (m.name == "Nb") MessageStorageBridge.registerInsert(m)
                        val msg = param.args.firstOrNull {
                            it != null && it.javaClass.name == "com.tencent.mm.storage.e9"
                        } ?: return
                        MessageStorageBridge.registerMessageClass(msg.javaClass)
                        onBeforeMessageMutation("f9.${m.name}", msg)
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        onAfterWrite("f9.${m.name}")
                    }
                })
                hooked++
            }
        }
        xlog("storage mutator probes=$hooked")
    }

    /** 消息基类 setter：在内存改写发生的那一刻抢先保存原对象字段。 */
    private fun hookMessageSetters(classLoader: ClassLoader) {
        val base = runCatching { XposedHelpers.findClass("im.c8", classLoader) }.getOrNull() ?: return
        listOf<Pair<String, (XC_MethodHook.MethodHookParam) -> Boolean>>(
            "setType" to { p -> (p.args.getOrNull(0) as? Int) == RECALL_TYPE },
            "Z0" to { p ->
                val c = p.args.getOrNull(0) as? String ?: ""
                c.contains("撤回") || c.contains("revoke", true) || c.contains("recall", true)
            }
        ).forEach { (name, isRecall) ->
            base.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.size == 1
            }?.let { m ->
                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isRecall(param)) return
                            onBeforeMessageMutation("im.c8.$name", param.thisObject)
                        }
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (isRecall(param)) onAfterWrite("im.c8.$name")
                        }
                    })
                }
            }
        }
        xlog("message setter probes installed")
    }

    // ── 捕获 / 恢复调度 ──────────────────────────────────────────────────────

    /** @return true 表示本次写是撤回（允许微信继续写） */
    fun onBeforeWrite(method: String, table: String?, values: ContentValues?, where: String?): Boolean {
        if (restoring.get()) return false
        if (!enabled()) return false
        if (table != null && table != MESSAGE_TABLE) return false
        if (values == null) {
            // delete(table, whereClause, whereArgs)：从 where 里解析 msgId
            if (method == "delete" && where != null) {
                val ids = idsFromText(where)
                if (ids.isNotEmpty()) {
                    pending = Pending(ids, sourceTalker, false, "$method:where")
                    xlog("recall delete armed ids=$ids table=$table")
                }
            }
            return pending != null
        }
        val type = values.getAsInteger("type") ?: -1
        val content = values.getAsString("content").orEmpty()
        val recall = type == RECALL_TYPE || AntiRevokeLogic.looksLikeRevoke(content)
        if (!recall) {
            captureValues(values)
            return false
        }
        val ids = LinkedHashSet<Long>().apply {
            values.longValue("msgId")?.let { add(it) }
            values.longValue("msgSvrId")?.let { add(it) }
            values.longValue("newMsgId")?.let { add(it) }
            AntiRevokeLogic.extractNewMsgId(content).takeIf { it > 0 }?.let { add(it) }
            where?.let { addAll(idsFromText(it)) }
            if (sourceServerId > 0L) add(sourceServerId)
            if (menuArmed() && menuMsgId > 0L) add(menuMsgId)
        }.filter { it > 0L }.toSet()
        val talker = values.getAsString("talker") ?: AntiRevokeLogic.extractSession(content) ?: sourceTalker
        pending = Pending(ids, talker, isReeditBranch(content), method)
        xlog("recall write armed method=$method ids=$ids talkerLen=${talker?.length ?: -1} reedit=${pending?.reedit}")
        return true
    }

    fun onBeforeMessageMutation(method: String, msgInfo: Any) {
        if (restoring.get()) return
        if (!enabled()) return
        val snap = captureObject(msgInfo) ?: return
        val type = (MessageStorageBridge.getField(msgInfo, "field_type") as? Number)?.toInt()
            ?: snap.type
        val content = (MessageStorageBridge.getField(msgInfo, "field_content") as? String).orEmpty()
        if (type != RECALL_TYPE && !AntiRevokeLogic.looksLikeRevoke(content)) return
        val ids = LinkedHashSet<Long>().apply {
            if (snap.msgId > 0L) add(snap.msgId)
            if (snap.msgSvrId > 0L) add(snap.msgSvrId)
            if (sourceServerId > 0L) add(sourceServerId)
            AntiRevokeLogic.extractNewMsgId(content).takeIf { it > 0 }?.let { add(it) }
        }
        pending = Pending(ids, snap.talker.ifBlank { sourceTalker }, isReeditBranch(content), method)
        xlog("recall mutation armed method=$method ids=$ids reedit=${pending?.reedit}")
    }

    /** 数据库更新完成 / 内存改写完成后的唯一恢复时机。 */
    fun onAfterWrite(method: String) {
        if (restoring.get()) return
        val now = System.currentTimeMillis()
        val p: Pending = pending
            ?: if (menuArmed() && menuMsgId > 0L) {
                // 本地主动撤回可能只改内存：菜单上下文补一个兜底恢复点
                Pending(setOf(menuMsgId), sourceTalker, false, "$method:menu")
            } else return
        pending = null
        // 菜单兜底只消费一次，避免 8 秒窗口内每次 DB 写都重复触发恢复
        menuRevokeAt = 0L
        if (now - p.at > 8_000L) return
        if (!enabled()) return
        val snap = resolve(p.ids, p.talker)
        if (snap == null) {
            xlog("restore skip: no complete snapshot method=$method ids=${p.ids}")
            return
        }
        if (!p.talker.isNullOrBlank() && snap.talker != p.talker) {
            xlog("restore skip: talker mismatch method=$method")
            return
        }
        val key = snap.msgId.takeIf { it > 0 } ?: snap.msgSvrId
        val last = restored[key]
        if (last != null && now - last < 15_000L) return
        // 去重标记必须在恢复之前写入：恢复内部的插入会再次命中已 Hook 的 DB/ORM 方法，
        // 若延后写入会形成无限递归插入 → 主线程卡死 / ANR。
        restored[key] = now
        // 异步恢复：不在 DB Hook 回调栈里同步做插入，彻底避开重入与主线程卡顿。
        mainHandler.post {
            if (!restoring.compareAndSet(false, true)) return@post
            try {
                restore(snap, p.reedit, method)
            } catch (t: Throwable) {
                xlog("restore error: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                restoring.set(false)
            }
        }
    }

    /** 长按菜单点击「撤回」：只登记本地主动撤回链路的上下文，不吞事件。 */
    fun markMenuRevoke(msgId: Long) {
        menuRevokeAt = System.currentTimeMillis()
        if (msgId > 0L) menuMsgId = msgId
        xlog("menu revoke observed msgId=$msgId (no intercept)")
    }

    private fun menuArmed(): Boolean =
        System.currentTimeMillis() - menuRevokeAt in 0..8_000L

    /** 源头撤回指令上下文（doRevokeMsg），仅用于补 id / talker，不做拦截。 */
    fun onRevokeSource(serverId: Long, talker: String?, replaceMsg: String) {
        if (serverId > 0L) sourceServerId = serverId
        if (!talker.isNullOrBlank()) sourceTalker = talker
        if (AntiRevokeLogic.isSelfRevoke(replaceMsg)) {
            xlog("source self revoke context serverId=$serverId reedit=${isReeditBranch(replaceMsg)}")
        }
    }

    /** 源头撤回执行完毕的兜底恢复点。 */
    fun onRevokeSourceDone() = onAfterWrite("doRevokeMsg")

    // ── 快照 ────────────────────────────────────────────────────────────────

    private fun captureValues(values: ContentValues) {
        val msgId = values.longValue("msgId") ?: 0L
        val svr = values.longValue("msgSvrId") ?: 0L
        if (msgId <= 0L && svr <= 0L) return
        val type = values.getAsInteger("type") ?: return
        if (type == RECALL_TYPE) return
        val content = values.getAsString("content").orEmpty()
        if (AntiRevokeLogic.looksLikeRevoke(content)) return
        val talker = values.getAsString("talker").orEmpty()
        val raw = HashMap<String, Any?>()
        values.keySet().forEach { k -> raw[k] = values.get(k) }
        val snap = Snapshot(
            msgId = msgId,
            msgSvrId = svr,
            seq = values.longValue("msgSeq") ?: values.longValue("seq") ?: 0L,
            talker = talker,
            sender = AntiRevokeLogic.extractGroupSender(content) ?: talker.takeIf {
                AntiRevokeLogic.isInternalId(it) && !AntiRevokeLogic.isChatRoom(it)
            },
            isSend = values.getAsInteger("isSend") ?: 0,
            status = values.getAsInteger("status") ?: 0,
            type = type,
            content = content,
            createTime = values.getAsLong("createTime") ?: 0L,
            values = raw
        )
        put(snap)
    }

    private fun captureObject(msgInfo: Any): Snapshot? {
        fun f(name: String) = MessageStorageBridge.getField(msgInfo, name)
        val msgId = (f("field_msgId") as? Number)?.toLong() ?: 0L
        val svr = (f("field_msgSvrId") as? Number)?.toLong() ?: 0L
        if (msgId <= 0L && svr <= 0L) return null
        val content = (f("field_content") as? String).orEmpty()
        val type = (f("field_type") as? Number)?.toInt() ?: return null
        if (type == RECALL_TYPE || AntiRevokeLogic.looksLikeRevoke(content)) return null
        val talker = (f("field_talker") as? String).orEmpty()
        val values = HashMap<String, Any?>()
        var c: Class<*>? = msgInfo.javaClass
        while (c != null && c != Any::class.java) {
            for (field in c.declaredFields) {
                if (!field.name.startsWith("field_")) continue
                runCatching {
                    field.isAccessible = true
                    values[field.name.removePrefix("field_")] = field.get(msgInfo)
                }
            }
            c = c.superclass
        }
        val snap = Snapshot(
            msgId = msgId,
            msgSvrId = svr,
            seq = (f("field_msgSeq") as? Number)?.toLong() ?: 0L,
            talker = talker,
            sender = AntiRevokeLogic.extractGroupSender(content) ?: talker.takeIf {
                AntiRevokeLogic.isInternalId(it) && !AntiRevokeLogic.isChatRoom(it)
            },
            isSend = (f("field_isSend") as? Number)?.toInt() ?: 0,
            status = (f("field_status") as? Number)?.toInt() ?: 0,
            type = type,
            content = content,
            createTime = (f("field_createTime") as? Number)?.toLong() ?: 0L,
            values = values
        )
        put(snap)
        return snap
    }

    private fun put(snap: Snapshot) {
        if (!snap.isComplete()) return
        if (snap.msgId > 0L) snapshots[snap.msgId] = snap
        if (snap.msgSvrId > 0L) snapshots[snap.msgSvrId] = snap
        if (snap.talker.isNotBlank() && snap.msgSvrId > 0L) {
            byTalkerSvr["${snap.talker}:${snap.msgSvrId}"] = snap
        }
        prune()
    }

    private fun resolve(ids: Set<Long>, talker: String?): Snapshot? {
        for (id in ids) snapshots[id]?.let { return it }
        if (sourceServerId > 0L) snapshots[sourceServerId]?.let { return it }
        if (!talker.isNullOrBlank()) {
            for (id in ids) byTalkerSvr["$talker:$id"]?.let { return it }
        }
        return null
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        if (snapshots.size > MAX_SNAPSHOTS || now % 16 == 0L) {
            snapshots.entries.removeIf { now - it.value.at > TTL_MS }
            byTalkerSvr.entries.removeIf { now - it.value.at > TTL_MS }
            restored.entries.removeIf { now - it.value > TTL_MS }
        }
    }

    // ── 恢复 ────────────────────────────────────────────────────────────────

    private fun restore(snap: Snapshot, reedit: Boolean, method: String): Boolean {
        // 1) 走微信自己的消息插入入口（f9.Nb → doNotify → 列表重新 bind → 气泡样式重新应用）
        val cl = io.github.lovkem1.okk.core.compat.DexKitSupport.classLoader
        if (MessageStorageBridge.ready() && cl != null) {
            val msg = MessageStorageBridge.newMessage(cl, snap.talker)
            if (msg != null) {
                snap.values.forEach { (k, v) ->
                    if (k == "msgId" || k == "talkerId") return@forEach
                    MessageStorageBridge.setField(msg, "field_$k", v)
                }
                MessageStorageBridge.setField(msg, "field_msgId", 0L)
                MessageStorageBridge.setField(msg, "field_talker", snap.talker)
                MessageStorageBridge.setField(msg, "field_msgSeq", snap.seq)
                MessageStorageBridge.setField(msg, "field_isSend", snap.isSend)
                MessageStorageBridge.setField(msg, "field_status", 3)
                val inserted = MessageStorageBridge.insert(msg)
                if (inserted != null && inserted > 0L) {
                    xlog("RESTORED via MsgInfoStorage id=$inserted msgId=${snap.msgId} seq=${snap.seq} type=${snap.type} reedit=$reedit method=$method")
                    return true
                }
            }
        }
        // 2) DB 层兜底：完整 ContentValues 快照重新插入，并补一次通知
        val cv = ContentValues()
        snap.values.forEach { (k, v) ->
            if (k == "msgId") return@forEach
            runCatching {
                when (v) {
                    null -> cv.putNull(k)
                    is String -> cv.put(k, v)
                    is Number -> when (v) {
                        is Long, is Int, is Short, is Byte -> cv.put(k, v.toLong())
                        else -> cv.put(k, v.toDouble())
                    }
                    is Boolean -> cv.put(k, v)
                    is ByteArray -> cv.put(k, v)
                    else -> cv.put(k, v.toString())
                }
            }
        }
        cv.put("talker", snap.talker)
        cv.put("type", snap.type)
        cv.put("content", snap.content)
        cv.put("msgSeq", snap.seq)
        cv.put("isSend", snap.isSend)
        cv.put("status", 3)
        val inserted = MessageStorageBridge.insertValues(cv)
        if (inserted != null && inserted >= 0L) {
            MessageStorageBridge.notifyStorage()
            xlog("RESTORED via DB id=$inserted msgId=${snap.msgId} seq=${snap.seq} reedit=$reedit method=$method")
            return true
        }
        xlog("restore FAILED msgId=${snap.msgId} method=$method")
        return false
    }

    private fun enabled(): Boolean {
        // 对方撤回与本地主动撤回统一走「撤后恢复」：只要防撤回总开关开启即生效，
        // 不再依赖「保留自己撤回」，避免对方撤回时因该开关关闭而完全不恢复。
        return AppFeatureConfig.load().antiRevoke
    }

    private fun isReeditBranch(content: String): Boolean {
        val c = content.lowercase()
        return c.contains("重新编辑") || c.contains("reedit") || c.contains("re-edit")
    }

    private fun idsFromText(text: String): Set<Long> =
        Regex("""\d{6,}""").findAll(text).mapNotNull { it.value.toLongOrNull() }.toSet()

    private fun ContentValues.longValue(key: String): Long? =
        runCatching { getAsLong(key) }.getOrNull()

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching {
            io.github.lovkem1.okk.core.xposed.XposedBridge.log("[$TAG] $msg")
        }
    }
}
