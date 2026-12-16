package io.github.lovkem1.okk.core.hooks

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

object AntiRevokeHook {
    private const val TAG = "OKK-AntiRevoke"
    private const val MESSAGE_TABLE = "message"
    private const val RECALL_TYPE = 10000
    private const val DO_REVOKE_LOG = "doRevokeMsg xmlSrvMsgId=%d talker=%s isGet=%s"
    private const val SEND_TIP_LOG = "check table name from id:%d table:%s getTableNameByLocalId:%s"

    private val dexKitNativeLoaded = AtomicBoolean(false)
    private val dexKitHooksAttempted = AtomicBoolean(false)
    private val sourceHookInstalled = AtomicBoolean(false)
    private val dbHookInstalled = AtomicBoolean(false)
    private val storageScanAttempted = AtomicBoolean(false)

    /** msgId / msgSvrId → 原消息 */
    private val messageCache = ConcurrentHashMap<Long, OriginalMessage>()
    /** talker:msgSvrId → 原消息（） */
    private val messageKeyCache = ConcurrentHashMap<String, OriginalMessage>()
    private val messageObjectCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<Long, Any>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Any>?): Boolean = size > 1200
        }
    )

    /** 路径 → 是否来自 modelimage 内部调用；避免每次生成完整栈快照。 */
    private val mediaPathCallerCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 512
        }
    )

    @Volatile
    private var sendTipMethod: Method? = null

    @Volatile
    private var msgInfoStorage: Any? = null

    var isEnabled = true

    @Volatile private var selfRevokeActionAt = 0L
    @Volatile private var wcdbGuardInstalled = false

    /** 用户点击长按菜单的「撤回」时调用：随后几秒内拦掉微信本地把自己的消息删/改成撤回提示的写库动作。 */
    fun onRevokeActionClicked(msgId: Long = 0L) {
        selfRevokeActionAt = System.currentTimeMillis()
        xlog("revoke menu clicked msgId=$msgId guard=armed")
    }

    private fun selfRevokeGuardActive(): Boolean =
        System.currentTimeMillis() - selfRevokeActionAt in 0..8000L

    /** 开启「保留自己撤回」时，长按菜单的「撤回」点击需要在分发前直接吞掉。 */
    fun shouldSwallowSelfRevokeClick(): Boolean {
        val options = AppFeatureConfig.load()
        return options.antiRevoke && options.keepSelfRevoke
    }

    /**
     * 微信 8.0.79 自己撤回会先在内存里把原消息改写成「你撤回了一条消息」并刷新 UI，
     * 之后才写库/发网络撤回指令。源头拦截（l41.t.c）与 WCDB 写库守卫都发生在改写之后，
     * 拦不住本地展示。这里从系统菜单分发的根节点吞掉「撤回」点击，消息即可原样保留。
     * 独立于转发增强安装，保证 forward_enhance 关闭时也生效。
     */
    private val revokeClickHookInstalled = AtomicBoolean(false)

    private fun hookRevokeMenuItemClick(classLoader: ClassLoader) {
        if (!revokeClickHookInstalled.compareAndSet(false, true)) return
        runCatching {
            val impl = XposedHelpers.findClass(
                "com.android.internal.view.menu.MenuItemImpl", classLoader
            )
            val invoke = impl.declaredMethods.firstOrNull {
                it.name == "invoke" && it.parameterTypes.isEmpty()
            } ?: return@runCatching
            invoke.isAccessible = true
            XposedBridge.hookMethod(invoke, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val item = param.thisObject as? android.view.MenuItem ?: return
                        val title = runCatching { item.title?.toString() }.getOrNull().orEmpty()
                        if (title != "撤回" || !shouldSwallowSelfRevokeClick()) return
                        xlog("SWALLOWED self revoke menu click (system invoke)")
                        param.setResult(true)
                    }
                }
            })
            xlog("hooked self revoke menu click (system invoke)")
        }.onFailure { xlog("hook self revoke menu click fail: ${it.message}") }
    }

    fun install(context: Context, classLoader: ClassLoader, modulePath: String? = null) {
        if (!isEnabled) return
        xlog("install requested from ${context.javaClass.name}")

        installDexKitHooks(context, classLoader, modulePath)
        if (!sourceHookInstalled.get()) {
            hookKnownCurrentDoRevoke(classLoader)
        }

        installDatabaseHooks(classLoader)
        scanAndHookStorageClasses(classLoader)
        hookStorageMutatorDiagnostics(classLoader)
        hookMessageMutationDiagnostics(classLoader)
        hookWcdbSelfRevokeGuard(classLoader)
        hookRevokeMenuItemClick(classLoader)
        // install 自检：撤回源头方法未命中则防撤回不可能生效，标 PARTIAL
        val sourceOk = sourceHookInstalled.get()
        io.github.lovkem1.okk.core.startup.FeatureHookRegistry.reportEffective(
            "AntiRevoke",
            sourceOk,
            if (sourceOk) "撤回源头已拦截" else "撤回源头方法未命中，防撤回可能失效"
        )
    }

    fun install(classLoader: ClassLoader) {
        if (!isEnabled) return
        hookKnownCurrentDoRevoke(classLoader)
        installDatabaseHooks(classLoader)
        scanAndHookStorageClasses(classLoader)
        hookStorageMutatorDiagnostics(classLoader)
        hookMessageMutationDiagnostics(classLoader)
        hookWcdbSelfRevokeGuard(classLoader)
        hookRevokeMenuItemClick(classLoader)
    }

    private fun installDexKitHooks(context: Context, classLoader: ClassLoader, modulePath: String?) {
        if (!dexKitHooksAttempted.compareAndSet(false, true)) return

        runCatching {
            loadDexKitNative(context, modulePath)
            io.github.lovkem1.okk.core.compat.DexKitSupport.withBridge(classLoader) { bridge ->
                hookDoRevokeByDexKit(bridge, classLoader)
                hookSendTipByDexKit(bridge, classLoader)
            }
        }.onFailure {
            xlog("DexKit hook setup failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun hookDoRevokeByDexKit(bridge: DexKitBridge, classLoader: ClassLoader) {
        if (sourceHookInstalled.get()) return

        val descriptor = runCatching {
            bridge.findMethod {
                matcher {
                    usingEqStrings(DO_REVOKE_LOG)
                }
            }.firstOrNull()?.descriptor
        }.getOrNull() ?: runCatching {
            // 部分版本格式化串微调时用 contains
            bridge.findMethod {
                matcher {
                    usingStrings("doRevokeMsg xmlSrvMsgId=")
                }
            }.firstOrNull()?.descriptor
        }.getOrNull()

        if (descriptor.isNullOrBlank()) {
            xlog("DexKit did not find doRevokeMsg")
            return
        }

        val method = runCatching { descriptorToMethod(descriptor, classLoader) }.getOrNull()
        if (method == null) {
            xlog("DexKit descriptor could not resolve: $descriptor")
            return
        }

        hookSourceRevokeMethod(method, "DexKit:$descriptor")
    }

    /**
     * 混淆类名随版本变化（仅 8.0.69 常见 iy0.u）。
     * 主路径已是 DexKit + [DO_REVOKE_LOG]；此处多候选兜底。
     */
    private fun hookKnownCurrentDoRevoke(classLoader: ClassLoader) {
        if (sourceHookInstalled.get()) return

        val candidates = listOf(
            "iy0.u", "jy0.u", "hy0.u", "ky0.u", "iy0.t", "iy0.v",
            "iz0.u", "ix0.u", "hz0.u"
        )
        for (name in candidates) {
            val ok = runCatching {
                val clazz = XposedHelpers.findClass(name, classLoader)
                val matches = clazz.declaredMethods.filter { method ->
                    method.returnType == Void.TYPE &&
                        method.parameterTypes.size == 6 &&
                        method.parameterTypes[0] == String::class.java &&
                        method.parameterTypes[1] == Long::class.javaPrimitiveType
                }
                matches.forEach { hookSourceRevokeMethod(it, "fallback:$name.${it.name}") }
                matches.isNotEmpty()
            }.getOrDefault(false)
            if (ok || sourceHookInstalled.get()) return
        }
        xlog("static doRevokeMsg fallback not found (DexKit primary for 69-76)")
    }

    private fun hookSourceRevokeMethod(method: Method, label: String) {
        if (!sourceHookInstalled.compareAndSet(false, true)) return

        method.isAccessible = true
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                // 无条件标记“自己撤回”：即使未开防撤回，也让 ChatEnhance 底部时间清理命中
                val talker = param.args.getOrNull(0)?.toString().orEmpty()
                val serverId = (param.args.getOrNull(1) as? Number)?.toLong() ?: 0L
                val replaceMsg = param.args.getOrNull(3)?.toString().orEmpty()
                val self = AntiRevokeLogic.isSelfRevoke(replaceMsg)
                if (self && serverId > 0L) {
                    SelfRevokeMessageRegistry.mark(serverId)
                    xlog("MARKED self revoke source serverId=$serverId (unconditional)")
                }
                if (self) {
                    val st = Thread.currentThread().stackTrace
                    xlog("source revoke stack: " + st.take(8).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}" })
                }
                val options = AppFeatureConfig.load()
                if (!options.antiRevoke) return
                // doRevokeMsg: talker=会话内部号(wxid/群id), serverId=msgSvrId/newmsgid
                if (self) {
                    if (!options.keepSelfRevoke) return
                }
                if (options.revokeNotice) {
                    insertReminderFromCache(
                        serverId = serverId,
                        fallbackContent = replaceMsg,
                        options = options,
                        sessionTalker = talker
                    )
                }
                param.result = null
                xlog("BLOCKED source revoke serverId=$serverId talkerLen=${talker.length} self=$self")
            }
        })
        xlog("hooked source revoke via $label")
    }

    private fun hookSendTipByDexKit(bridge: DexKitBridge, classLoader: ClassLoader) {
        if (sendTipMethod != null) return

        val descriptor = runCatching {
            bridge.findMethod {
                searchPackages("com.tencent.mm.storage")
                matcher {
                    returnType(Long::class.java)
                    usingStrings(SEND_TIP_LOG)
                }
            }.firstOrNull()?.descriptor
        }.getOrNull()

        if (descriptor.isNullOrBlank()) {
            xlog("DexKit did not find send-tip cache method")
            return
        }

        val method = runCatching { descriptorToMethod(descriptor, classLoader) }.getOrNull()
        if (method == null) {
            xlog("send-tip descriptor could not resolve: $descriptor")
            return
        }

        method.isAccessible = true
        sendTipMethod = method
        // 复用本探针结果登记共享消息库入口，供语音转发使用（不新增扫描）
        MessageStorageBridge.registerInsert(method)
        method.parameterTypes.firstOrNull()?.let { MessageStorageBridge.registerMessageClass(it) }
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val msgInfo = param.args.firstOrNull() ?: return
                msgInfoStorage = param.thisObject
                MessageStorageBridge.registerStorage(param.thisObject)
                cacheMessageObject(msgInfo)
                val t = intField(msgInfo, "field_type")
                val id = longField(msgInfo, "field_msgId") ?: 0L
                if (t != null && (t == RECALL_TYPE || t == 34 || t == 1 || t == 49)) {
                    if (shouldLogMsg("nb:$id:$t")) {
                        xlog("cached msg id=$id type=$t contentLen=${stringField(msgInfo, "field_content")?.length}")
                    }
                }
            }
        })
        xlog("hooked send-tip cache method: $descriptor")
    }

    private fun hookNativeFileSystemByDexKit(bridge: DexKitBridge, classLoader: ClassLoader) {
        val descriptor = runCatching {
            bridge.findMethod {
                searchPackages("com.tencent.mm")
                matcher {
                    usingStrings("VFS.NativeFileSystem", "Cannot create directory")
                }
            }.firstOrNull()?.descriptor
        }.getOrNull() ?: return

        val anchor = runCatching { descriptorToMethod(descriptor, classLoader) }.getOrNull() ?: return
        var count = 0
        anchor.declaringClass.declaredMethods.forEach { method ->
            if (method.returnType != Boolean::class.javaPrimitiveType) return@forEach
            if (method.parameterTypes.size != 1 || method.parameterTypes[0] != String::class.java) return@forEach
            if (!method.name.all { it in 'a'..'z' }) return@forEach

            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!AppFeatureConfig.load().mediaProtect) return
                    val path = firstStringField(param.thisObject) ?: return
                    if (!shouldProtectMediaPath(path)) return
                    val fromModelImage = mediaPathCallerCache.getOrPut(path) {
                        Thread.currentThread().stackTrace.any { it.className.contains("modelimage") }
                    }
                    if (fromModelImage) return
                    param.result = true
                    xlog("PROTECTED media path: ${path.takeLast(80)}")
                }
            })
            count++
        }
        xlog("hooked $count native VFS media methods")
    }

    private fun installDatabaseHooks(classLoader: ClassLoader) {
        if (dbHookInstalled.get()) return

        val dbClass = findDbClass(classLoader)
        if (dbClass == null) {
            xlog("database class not ready")
            return
        }

        var count = 0
        count += hookDbMethod(dbClass, "insert", String::class.java, String::class.java, ContentValues::class.java)
        count += hookDbMethod(dbClass, "insertOrThrow", String::class.java, String::class.java, ContentValues::class.java)
        count += hookDbMethod(
            dbClass,
            "insertWithOnConflict",
            String::class.java,
            String::class.java,
            ContentValues::class.java,
            Int::class.javaPrimitiveType!!
        )
        count += hookDbMethod(dbClass, "replace", String::class.java, String::class.java, ContentValues::class.java)
        count += hookDbMethod(dbClass, "replaceOrThrow", String::class.java, String::class.java, ContentValues::class.java)
        count += hookDbMethod(dbClass, "update", String::class.java, ContentValues::class.java, String::class.java, Array<String>::class.java)
        count += hookDbMethod(
            dbClass,
            "updateWithOnConflict",
            String::class.java,
            ContentValues::class.java,
            String::class.java,
            Array<String>::class.java,
            Int::class.javaPrimitiveType!!
        )
        count += hookDbMethod(dbClass, "delete", String::class.java, String::class.java, Array<String>::class.java)
        // rawQuery：抓 DB 实例，保证能查 rcontact
        count += hookRawQueryForDbCapture(dbClass)

        if (count > 0) {
            dbHookInstalled.set(true)
            xlog("hooked $count DB methods on ${dbClass.name}")
        } else {
            xlog("no DB method signatures matched on ${dbClass.name}")
        }
    }

    private fun hookRawQueryForDbCapture(dbClass: Class<*>): Int {
        var n = 0
        dbClass.declaredMethods.filter { it.name == "rawQuery" }.forEach { method ->
            runCatching {
                method.isAccessible = true
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        ContactDisplayNames.rememberDb(param.thisObject)
                    }
                })
                n++
            }
        }
        return if (n > 0) 1 else 0
    }

    private fun hookDbMethod(clazz: Class<*>, name: String, vararg params: Class<*>): Int {
        return try {
            XposedHelpers.findAndHookMethod(clazz, name, *params, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // 记下微信 DB，供 rcontact 查备注（conRemark）
                    ContactDisplayNames.rememberDb(param.thisObject)
                    val table = param.args.firstOrNull { it is String } as? String ?: return
                    val options = AppFeatureConfig.load()
                    if (options.mediaProtect && MediaTableProtectionPolicy.shouldBlock(name, table)) {
                        param.result = dbBlockedResult(name)
                        xlog("BLOCKED media table $name on $table")
                        return
                    }

                    // 联系人写入：直接缓存 conRemark（最稳，不依赖 rawQuery）
                    if (table.equals("rcontact", ignoreCase = true)) {
                        val values = param.args.firstOrNull { it is ContentValues } as? ContentValues
                        ContactDisplayNames.rememberFromContactValues(values)
                        return
                    }

                    if (table != MESSAGE_TABLE) return
                    if (!options.antiRevoke) return
                    val values = param.args.firstOrNull { it is ContentValues } as? ContentValues ?: return
                    if (handleMessageValues(name, values, options)) {
                        // 拦截撤回且不写提示：吞掉本次 DB 更新
                        param.result = 1
                    }
                }
            })
            1
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * @return true 表示应拦截本次 DB 写（不落撤回系统消息）
     */
    private fun handleMessageValues(
        methodName: String,
        values: ContentValues,
        options: AppFeatureOptions = AppFeatureConfig.load()
    ): Boolean {
        val type = values.getAsInteger("type") ?: return false
        val msgId = values.longValue("msgId") ?: values.longValue("msgSvrId") ?: 0L
        val content = values.getAsString("content").orEmpty()

        if (type != RECALL_TYPE || !AntiRevokeLogic.looksLikeRevoke(content)) {
            cacheOriginalFromValues(msgId, type, content, values)
            return false
        }

        if (AntiRevokeLogic.isSelfRevoke(content)) {
            markSelfRevokeFromValues(values, msgId)
            if (options.keepSelfRevoke) {
                // 保留自己撤回：直接吞掉这次 DB 更新，原消息保持原样不被替换成撤回提示
                xlog("BLOCKED self revoke DB update msgId=$msgId (keep original)")
                return true
            }
            xlog("MARKED self revoke DB msgId=$msgId (pass-through)")
            return false
        }

        val session = values.getAsString("talker")
            ?: AntiRevokeLogic.extractSession(content)
        val newMsgId = AntiRevokeLogic.extractNewMsgId(content)
            .takeIf { it > 0L }
            ?: values.longValue("msgSvrId")
            ?: 0L
        val original = resolveOriginal(
            msgId = msgId,
            msgSvrId = newMsgId,
            talker = session
        )
        val self = AntiRevokeLogic.isSelfRevoke(content)
        val senderWxId = AntiRevokeLogic.resolveSenderWxId(
            self = self,
            original = original,
            sessionTalker = session,
            revokeXml = content
        )
        // 仅作兜底：默认路径会直接用微信 replacemsg（已含备注）
        val displayName = ContactDisplayNames.displayOrId(senderWxId, content)
        if (!senderWxId.isNullOrBlank() && displayName != "对方") {
            ContactDisplayNames.remember(senderWxId, displayName)
        }
        val update = RevokeUpdate(
            table = MESSAGE_TABLE,
            msgId = msgId,
            type = type,
            content = content
        )
        return when (
            val action = AntiRevokeLogic.analyze(
                update = update,
                original = original,
                keepSelf = options.keepSelfRevoke,
                noticeTemplate = options.revokeNoticeTemplate,
                showNotice = options.revokeNotice,
                sessionTalker = session,
                displayName = displayName
            )
        ) {
            RevokeAction.Ignore -> false
            is RevokeAction.KeepRevokeNotice -> {
                if (!options.revokeNotice) {
                    xlog("BLOCKED DB revoke without notice msgId=$msgId")
                    true
                } else {
                    values.put("type", RECALL_TYPE)
                    values.put("content", action.content)
                    xlog(
                        "KEPT DB recall notice via $methodName msgId=$msgId " +
                            "wxid=$senderWxId name=$displayName type=${original?.type} " +
                            "snippet=${action.content.take(48)}"
                    )
                    false
                }
            }
        }
    }

    private fun cacheOriginalFromValues(msgId: Long, type: Int, content: String, values: ContentValues) {
        // 图片等 type 的 content 可能是路径或空，仍要缓存 type 供提示用
        if (msgId <= 0 && (values.longValue("msgSvrId") ?: 0L) <= 0L) return
        val talker = values.getAsString("talker")
        val msgSvrId = values.longValue("msgSvrId") ?: 0L
        val sender = AntiRevokeLogic.extractGroupSender(content)
            ?: talker?.takeIf { AntiRevokeLogic.isInternalId(it) && !AntiRevokeLogic.isChatRoom(it) }
        val original = OriginalMessage(
            type = type,
            content = content,
            talker = talker,
            createTime = values.getAsLong("createTime") ?: 0L,
            sender = sender,
            msgSvrId = msgSvrId
        )
        putOriginal(original, msgId, msgSvrId, talker)
    }

    /** 按 msgId / msgSvrId / talker:msgSvrId 解析原消息（缓存键） */
    private fun resolveOriginal(msgId: Long, msgSvrId: Long, talker: String?): OriginalMessage? {
        if (msgId > 0) messageCache[msgId]?.let { return it }
        if (msgSvrId > 0) {
            messageCache[msgSvrId]?.let { return it }
            if (!talker.isNullOrBlank()) {
                messageKeyCache["$talker:$msgSvrId"]?.let { return it }
            }
        }
        return null
    }

    private fun putOriginal(
        original: OriginalMessage,
        msgId: Long,
        msgSvrId: Long,
        talker: String?
    ) {
        if (msgId > 0) messageCache[msgId] = original
        val svr = if (msgSvrId > 0) msgSvrId else original.msgSvrId
        if (svr > 0) messageCache[svr] = original
        val t = talker ?: original.talker
        if (!t.isNullOrBlank() && svr > 0) {
            messageKeyCache["$t:$svr"] = original
            // 简单上限，避免无限涨
            if (messageKeyCache.size > 1200) {
                val drop = messageKeyCache.size - 1000
                messageKeyCache.keys.take(drop).forEach { messageKeyCache.remove(it) }
            }
        }
        if (messageCache.size > 2400) {
            val drop = messageCache.size - 2000
            messageCache.keys.take(drop).forEach { messageCache.remove(it) }
        }
    }

    private fun markSelfRevokeFromValues(values: ContentValues, fallbackId: Long) {
        SelfRevokeMessageRegistry.mark(
            fallbackId,
            values.longValue("msgId") ?: 0L,
            values.longValue("msgSvrId") ?: 0L,
            values.longValue("newMsgId") ?: 0L
        )
    }

    private fun cacheMessageObject(msgInfo: Any) {
        val type = intField(msgInfo, "field_type") ?: return
        // 图片等可能 content 为空或路径，仍缓存 type
        val content = stringField(msgInfo, "field_content").orEmpty()
        val talker = stringField(msgInfo, "field_talker")
        val msgSvrId = longField(msgInfo, "field_msgSvrId")
            ?: longField(msgInfo, "field_newMsgId")
            ?: 0L
        val sender = AntiRevokeLogic.extractGroupSender(content)
            ?: talker?.takeIf { AntiRevokeLogic.isInternalId(it) && !AntiRevokeLogic.isChatRoom(it) }
        val original = OriginalMessage(
            type = type,
            content = content,
            talker = talker,
            createTime = longField(msgInfo, "field_createTime") ?: 0L,
            sender = sender,
            msgSvrId = msgSvrId
        )

        val msgId = longField(msgInfo, "field_msgId") ?: 0L
        putOriginal(original, msgId, msgSvrId, talker)
        listOfNotNull(msgId, msgSvrId).filter { it > 0L }.forEach { id ->
            messageObjectCache[id] = msgInfo
        }
    }

    private fun insertReminderFromCache(
        serverId: Long,
        fallbackContent: String,
        options: AppFeatureOptions = AppFeatureConfig.load(),
        sessionTalker: String? = null
    ) {
        if (serverId <= 0 || !options.revokeNotice) return

        val storage = msgInfoStorage ?: return
        val method = sendTipMethod ?: return
        val msgInfo = messageObjectCache[serverId] ?: return
        val original = resolveOriginal(serverId, serverId, sessionTalker)
        val content = fallbackContent.ifBlank { "recalled a message" }
        val senderWxId = AntiRevokeLogic.resolveSenderWxId(
            self = AntiRevokeLogic.isSelfRevoke(content),
            original = original,
            sessionTalker = sessionTalker,
            revokeXml = content
        )
        val displayName = ContactDisplayNames.displayOrId(senderWxId, content)

        val action = AntiRevokeLogic.analyze(
            update = RevokeUpdate(
                table = MESSAGE_TABLE,
                msgId = serverId,
                type = RECALL_TYPE,
                content = content
            ),
            original = original,
            keepSelf = options.keepSelfRevoke,
            noticeTemplate = options.revokeNoticeTemplate,
            showNotice = true,
            sessionTalker = sessionTalker,
            displayName = displayName
        )
        val notice = when (action) {
            RevokeAction.Ignore -> return
            is RevokeAction.KeepRevokeNotice -> action.content
        }
        if (notice.isBlank()) return

        runCatching {
            setFieldIfExists(msgInfo, "field_type", RECALL_TYPE)
            setFieldIfExists(msgInfo, "field_content", notice)
            setFieldIfExists(msgInfo, "field_createTime", (original?.createTime ?: 0L) + 1L)
            setFieldIfExists(msgInfo, "x0", notice)
            try {
                method.invoke(storage, msgInfo, false, false)
            } catch (_: Throwable) {
                method.invoke(storage, msgInfo, false)
            }
            xlog("inserted source revoke notice serverId=$serverId notice=${notice.take(48)}")
        }.onFailure {
            xlog("source revoke notice failed serverId=$serverId: ${it.message}")
        }
    }

    private val msgLogSigs = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun shouldLogMsg(sig: String): Boolean {
        if (msgLogSigs.contains(sig)) return false
        if (msgLogSigs.size > 200) return false
        return msgLogSigs.add(sig)
    }

    /**
     * 诊断/拦截：微信 8.0.79 的消息更新走 storage.f9 的 ORM 方法（f9.ud 调 Log5/k0.p），
     * 不经过 SQLiteDatabase.update，所以数据库 Hook 抓不到自己撤回的本地更新。
     * 这里直接跟踪 f9 的更新/插入入口，定位本地撤回到底走了哪条路。
     */
    private fun hookStorageMutatorDiagnostics(classLoader: ClassLoader) {
        val f9 = runCatching { XposedHelpers.findClass("com.tencent.mm.storage.f9", classLoader) }.getOrNull()
            ?: return
        val mutators = listOf(
            Triple("ud", longArrayOf(0), Int::class.javaPrimitiveType),
            Triple("td", longArrayOf(0), Int::class.javaPrimitiveType),
            Triple("wd", longArrayOf(0), Int::class.javaPrimitiveType),
            Triple("Ad", longArrayOf(0), Void.TYPE),
            Triple("Hc", longArrayOf(), Void.TYPE),
            Triple("Q1", longArrayOf(), Void.TYPE),
            Triple("Nb", longArrayOf(), Long::class.javaPrimitiveType)
        )
        for ((name, _, _ret) in mutators) {
            f9.declaredMethods.filter { it.name == name }.forEach { m ->
                if (!m.parameterTypes.any { it.name == "com.tencent.mm.storage.e9" }) return@forEach
                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val msg = param.args.firstOrNull { it != null && it.javaClass.name == "com.tencent.mm.storage.e9" } ?: return
                            val t = intField(msg, "field_type") ?: return
                            val content = stringField(msg, "field_content").orEmpty()
                            val looksRecalled = t == RECALL_TYPE ||
                                content.contains("撤回") || content.contains("revoke", true) || content.contains("recall", true)
                            if (!looksRecalled) return
                            val ids = param.args.filterIsInstance<Number>().joinToString(",")
                            val top = Thread.currentThread().stackTrace.drop(2).take(10)
                                .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                            xlog("MUT before f9.$name ids=[$ids] type=$t content=${content.take(100)} stack=$top")
                        }
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val msg = param.args.firstOrNull { it != null && it.javaClass.name == "com.tencent.mm.storage.e9" } ?: return
                            val t = intField(msg, "field_type") ?: return
                            if (t == RECALL_TYPE) {
                                xlog("MUT after f9.$name result=${param.result} type=$t content=${stringField(msg, "field_content").orEmpty().take(80)}")
                            }
                        }
                    })
                    xlog("hooked f9 mutator $name")
                }
            }
        }
    }

    /** 诊断自己撤回本地改写的真正入口：消息基类 setter 与 WCDB ContentValues.update */
    private fun hookMessageMutationDiagnostics(classLoader: ClassLoader) {
        runCatching {
            val msgBase = XposedHelpers.findClass("im.c8", classLoader)
            runCatching {
                XposedHelpers.findAndHookMethod(
                    msgBase,
                    "setType",
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val t = param.args.getOrNull(0) as? Int ?: return
                            if (t == RECALL_TYPE) {
                                val top = Thread.currentThread().stackTrace.drop(2).take(10)
                                    .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                                val self = param.thisObject
                                xlog("MUT setType 10000 msgId=${longField(self, "field_msgId")} stack=$top")
                            }
                        }
                    }
                )
                xlog("hooked im.c8.setType diag")
            }
            runCatching {
                XposedHelpers.findAndHookMethod(
                    msgBase,
                    "Z0",
                    String::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val c = param.args.getOrNull(0) as? String ?: return
                            if (c.contains("撤回") || c.contains("revoke", true) || c.contains("recall", true)) {
                                val top = Thread.currentThread().stackTrace.drop(2).take(10)
                                    .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                                xlog("MUT setContent len=${c.length} text=${c.take(80)} stack=$top")
                            }
                        }
                    }
                )
                xlog("hooked im.c8.Z0 diag")
            }
        }.onFailure { xlog("hook message mutation diag fail: ${it.message}") }

        runCatching {
            val impl = XposedHelpers.findClass("b93.l", classLoader)
            val m = impl.declaredMethods.firstOrNull {
                it.name == "p" && it.parameterTypes.size == 4 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == ContentValues::class.java
            } ?: return@runCatching
            m.isAccessible = true
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val table = param.args.getOrNull(0) as? String ?: return
                    if (table != MESSAGE_TABLE) return
                    val cv = param.args.getOrNull(1) as? ContentValues ?: return
                    val type = cv.getAsInteger("type")
                    val content = cv.getAsString("content").orEmpty()
                    if (type == RECALL_TYPE || content.contains("撤回") || content.contains("revoke", true)) {
                        val where = param.args.getOrNull(2) as? String
                        val top = Thread.currentThread().stackTrace.drop(2).take(12)
                            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                        xlog("MUT wcdb.p message type=$type content=${content.take(100)} where=$where stack=$top")
                    }
                }
            })
            xlog("hooked b93.l.p diag")
        }.onFailure { xlog("hook wcdb.p diag fail: ${it.message}") }
    }

    /**
     * 微信 8.0.79 自己撤回会先在本地把原消息删掉并插入「你撤回了一条消息」系统消息，
     * 之后才走 l41.t.c 同步逻辑；只拦 t.c 已经太晚。这里在用户点「撤回」后的 8 秒窗口内，
     * 当 keepSelfRevoke 开启时拦截 WCDB 对 message 表的删除/撤回提示插入。
     */
    private fun hookWcdbSelfRevokeGuard(classLoader: ClassLoader) {
        if (!wcdbGuardInstalled) {
            wcdbGuardInstalled = true
            runCatching {
                val impl = XposedHelpers.findClass("b93.l", classLoader)
                impl.declaredMethods.forEach { m ->
                    val p = m.parameterTypes
                    val hasCv = p.any { it == ContentValues::class.java }
                    val isDelete = m.name == "delete" && p.size == 3 && p[0] == String::class.java
                    if (!isDelete && !(hasCv && m.name in setOf("l", "m", "v", "p"))) return@forEach
                    runCatching {
                        m.isAccessible = true
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!selfRevokeGuardActive()) return
                                val options = AppFeatureConfig.load()
                                if (!options.antiRevoke || !options.keepSelfRevoke) return
                                if (isDelete) {
                                    val table = param.args.getOrNull(0) as? String
                                    if (table == MESSAGE_TABLE) {
                                        xlog("BLOCKED local self-revoke delete where=${param.args.getOrNull(1)} arg=${param.args.getOrNull(2)?.toString()?.take(60)}")
                                        param.setResult(0)
                                    }
                                    return
                                }
                                val table = p.indexOf(String::class.java).let { idx ->
                                    if (idx >= 0) param.args.getOrNull(idx) as? String else null
                                }
                                val cv = param.args.firstOrNull { it is ContentValues } as? ContentValues ?: return
                                val type = cv.getAsInteger("type")
                                val content = cv.getAsString("content").orEmpty()
                                val isRecall = type == RECALL_TYPE || content.contains("你撤回") ||
                                    content.contains("撤回了一条消息") || content.contains("revoke", true)
                                if (table == MESSAGE_TABLE || isRecall) {
                                    xlog("LOCAL write ${m.name} table=$table type=$type msgId=${cv.getAsLong("msgId")} content=${content.take(80)}")
                                }
                                if (isRecall) {
                                    xlog("BLOCKED local self-revoke write ${m.name} table=$table")
                                    when (m.returnType) {
                                        java.lang.Long.TYPE, java.lang.Long::class.java -> param.setResult(-1L)
                                        java.lang.Integer.TYPE, java.lang.Integer::class.java -> param.setResult(0)
                                        else -> param.setResult(null)
                                    }
                                }
                            }
                        })
                        xlog("hooked wcdb guard ${m.name}(${p.joinToString { it.simpleName }})")
                    }
                }
            }.onFailure { xlog("hook wcdb guard fail: ${it.message}") }
        }
    }

    private fun scanAndHookStorageClasses(classLoader: ClassLoader) {
        if (!storageScanAttempted.compareAndSet(false, true)) return

        val candidates = mutableListOf<String>()
        for (prefix in listOf("b", "k", "m", "t", "s")) {
            for (c in 'a'..'z') {
                candidates.add("com.tencent.mm.storage.$prefix$c")
                for (c2 in 'a'..'z') {
                    candidates.add("com.tencent.mm.storage.$prefix$c$c2")
                }
            }
        }

        var hookedCount = 0
        candidates.forEach { className ->
            val clazz = runCatching { XposedHelpers.findClass(className, classLoader) }.getOrNull()
                ?: return@forEach
            clazz.declaredMethods.forEach { method ->
                if (method.name.startsWith("access$")) return@forEach
                if (!method.parameterTypes.any { it == ContentValues::class.java }) return@forEach

                runCatching {
                    method.isAccessible = true
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val options = AppFeatureConfig.load()
                            if (!options.antiRevoke) return
                            val values = param.args.firstOrNull { it is ContentValues } as? ContentValues ?: return
                            if (handleMessageValues(
                                    "${className.substringAfterLast('.')}.${method.name}",
                                    values,
                                    options
                                )
                            ) {
                                param.result = 1
                            }
                        }
                    })
                    hookedCount++
                }
            }
        }
        xlog("hooked $hookedCount storage ContentValues methods")
    }

    private fun findDbClass(classLoader: ClassLoader): Class<*>? {
        return listOf(
            "com.tencent.wcdb.database.SQLiteDatabase",
            "android.database.sqlite.SQLiteDatabase"
        ).firstNotNullOfOrNull { className ->
            runCatching { XposedHelpers.findClass(className, classLoader) }.getOrNull()
        }
    }

    private fun loadDexKitNative(context: Context, modulePath: String?) {
        if (dexKitNativeLoaded.get()) return

        runCatching {
            System.loadLibrary("dexkit")
        }.onSuccess {
            dexKitNativeLoaded.set(true)
            xlog("DexKit native loaded via library path")
            return
        }

        val apkPath = modulePath ?: throw IllegalStateException("module path unavailable for libdexkit.so")
        val abi = currentAbi()
        val out = File(context.cacheDir, "abc_${abi}_libdexkit.so")
        ZipFile(apkPath).use { zip ->
            val entry = zip.getEntry("lib/$abi/libdexkit.so")
                ?: throw IllegalStateException("lib/$abi/libdexkit.so not found in module apk")
            zip.getInputStream(entry).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        System.load(out.absolutePath)
        dexKitNativeLoaded.set(true)
        xlog("DexKit native loaded from module apk")
    }

    private fun currentAbi(): String {
        return if (Process.is64Bit()) {
            Build.SUPPORTED_64_BIT_ABIS.firstOrNull() ?: "arm64-v8a"
        } else {
            Build.SUPPORTED_32_BIT_ABIS.firstOrNull() ?: "armeabi-v7a"
        }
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
            clazz.declaredMethods.firstOrNull { method ->
                method.name == methodName && methodSignature(method) == signature
            }?.let {
                it.isAccessible = true
                return it
            }
            clazz = clazz.superclass
        }
        throw NoSuchMethodException(descriptor)
    }

    private fun methodSignature(method: Method): String {
        return buildString {
            append('(')
            method.parameterTypes.forEach { append(typeSignature(it)) }
            append(')')
            append(typeSignature(method.returnType))
        }
    }

    private fun typeSignature(type: Class<*>): String {
        if (type.isPrimitive) {
            return when (type) {
                java.lang.Integer.TYPE -> "I"
                java.lang.Void.TYPE -> "V"
                java.lang.Boolean.TYPE -> "Z"
                java.lang.Character.TYPE -> "C"
                java.lang.Byte.TYPE -> "B"
                java.lang.Short.TYPE -> "S"
                java.lang.Float.TYPE -> "F"
                java.lang.Long.TYPE -> "J"
                java.lang.Double.TYPE -> "D"
                else -> error("Unknown primitive $type")
            }
        }
        if (type.isArray) return type.name.replace('.', '/')
        return "L${type.name.replace('.', '/')};"
    }

    private fun ContentValues.longValue(key: String): Long? {
        return runCatching { getAsLong(key) }.getOrNull()
    }

    private fun dbBlockedResult(methodName: String): Any {
        return if (methodName == "delete" || methodName.startsWith("update")) 1 else 1L
    }

    private fun shouldProtectMediaPath(path: String): Boolean {
        return listOf("image2", "emoji", "voice2", "video")
            .any { path.contains(it, ignoreCase = true) }
    }

    private fun firstStringField(target: Any): String? {
        return target.javaClass.declaredFields.firstOrNull { it.type == String::class.java }?.let {
            it.isAccessible = true
            it.get(target) as? String
        }
    }

    private fun stringField(target: Any, name: String): String? = fieldValue(target, name) as? String

    private fun intField(target: Any, name: String): Int? {
        return (fieldValue(target, name) as? Number)?.toInt()
    }

    private fun longField(target: Any, name: String): Long? {
        return (fieldValue(target, name) as? Number)?.toLong()
    }

    private fun fieldValue(target: Any, name: String): Any? {
        return findField(target.javaClass, name)?.let {
            it.isAccessible = true
            it.get(target)
        }
    }

    private fun setFieldIfExists(target: Any, name: String, value: Any) {
        val field = findField(target.javaClass, name) ?: return
        if (Modifier.isFinal(field.modifiers)) return
        field.isAccessible = true
        field.set(target, value)
    }

    private fun findField(clazz: Class<*>, name: String): java.lang.reflect.Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredFields.firstOrNull { it.name == name }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        try {
            XposedBridge.log("[$TAG] $msg")
        } catch (_: Throwable) {
        }
    }
}
