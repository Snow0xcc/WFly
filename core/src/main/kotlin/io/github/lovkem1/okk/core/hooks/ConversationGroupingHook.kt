package io.github.lovkem1.okk.core.hooks

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ListView
import io.github.lovkem1.okk.core.R
import io.github.lovkem1.okk.core.compat.DexKitSupport
import io.github.lovkem1.okk.core.hooks.ui.StyledDialogs
import io.github.lovkem1.okk.core.hooks.ui.wekit.ConversationTabsView
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 会话分组 Hook（WeKit 美化 UI 重构版）。
 *
 * 核心设计：
 * 1. 采用与 WeKit 1:1 对标的 Compose 胶囊分组标签栏 Header 挂载至 ConversationListView 顶部；
 * 2. 完美继承列表 SQL 条件注入逻辑，对微信首页 rconversation 查询进行按分组谓词改写；
 * 3. 支持跑道型 Pill 圆角美化、横向无缝滚动、长按 Dropdown 菜单、以及 iOS 风格抖动拖拽排序；
 * 4. 完美兼容 OKK 原生数据库刷新与 notify 机制。
 */
object ConversationGroupingHook {

    private const val TAG = "OKK-Group"
    const val TAB_BAR_TAG = "abc_conv_group_tab_bar"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var activePredicate: String? = null
    @Volatile private var installed = false
    @Volatile private var lifecycleRegistered = false
    @Volatile private var mainUiRef: Any? = null
    @Volatile private var listViewRef: ListView? = null
    @Volatile private var tabsViewRef: ConversationTabsView? = null
    @Volatile private var attachHost: Any? = null
    @Volatile private var attachScheduled = false

    private val hookedSqlMethods = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile private var storageClazz: Class<*>? = null
    /** 保存模块 classLoader，供静态单例兜底定位使用（构造/factory hook 在部分进程抓不到 storage） */
    @Volatile private var appClassLoader: ClassLoader? = null
    @Volatile var storageRef: Any? = null
    @Volatile private var notifyMethod: Method? = null
    @Volatile private var updateUnreadByTalkerMethod: Method? = null
    private val storageSeen = java.util.Collections.synchronizedSet(mutableSetOf<Any>())
    private var lastGroupClickTime = 0L
    private var lastSelectedGroupId: String? = null

    fun install(ctx: Context, cl: ClassLoader, mp: String?) {
        if (installed) return
        installed = true
        xlog("install start")
        appClassLoader = cl
        DexKitSupport.classLoader = cl
        DexKitSupport.appContext = ctx.applicationContext ?: ctx
        DexKitSupport.modulePath = mp

        hookMainUi(cl)
        registerLifecycleAttach(ctx)
        hookMainUiResume()
        // 核心 Hook 是分片异步装载的，install 时 LauncherUI 可能已经 resume 过了，
        // 生命周期回调再也收不到——这里主动从 ActivityThread 里捞出已存在的实例补挂一次。
        tryAttachExistingMainUi(0)
        hookSqliteMethods(ctx, cl, mp)
        resolveStorage(cl)

        PublicConfigStore.addListener(ConversationGroupConfig.KEY_ENABLED) { enabled ->
            xlog("enabled changed -> $enabled")
            if (enabled.toBoolean()) {
                mainHandler.post {
                    val host = attachHost ?: mainUiRef
                    if (host != null) attachScheduled = false
                    scheduleAttach(host)
                    refreshTabs()
                }
            }
        }
        xlog("install done")
    }

    // ── SQL 注入 ──

    private fun hookSqliteMethods(ctx: Context, cl: ClassLoader, mp: String?) {
        // 1. 尝试使用 DexKit 定位微信底层的 SQLite Wrapper rawQuery 方法：a(String sql, String[] args, int flags) -> Cursor
        val wrapperCandidates = runCatching {
            DexKitSupport.findMethodsByStrings(
                ctx, cl, mp, "sql is null ", "DB IS CLOSED ! {%s}"
            )
        }.getOrDefault(emptyList())

        val wrapperMethod = wrapperCandidates.firstOrNull { m ->
            m.parameterTypes.size == 3 &&
            m.parameterTypes[0] == String::class.java &&
            m.parameterTypes[2] == Int::class.javaPrimitiveType &&
            m.returnType.name.contains("Cursor")
        }

        if (wrapperMethod != null) {
            runCatching {
                wrapperMethod.isAccessible = true
                XposedBridge.hookMethod(wrapperMethod, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (activePredicate == null) return
                        val sql = param.args.firstOrNull { it is String } as? String ?: return
                        if (!sql.contains("rconversation", ignoreCase = true)) return
                        val rewritten = rewriteConversationSql(sql) ?: return
                        param.args[0] = rewritten
                        logSqlRewrite("SQLiteWrapper", sql, rewritten)
                    }
                })
                xlog("Hooked SQLite wrapper method: ${wrapperMethod.declaringClass.name}#${wrapperMethod.name}")
            }
        } else {
            xlog("SQLite wrapper method not found via DexKit (candidates count=${wrapperCandidates.size}), fallback to SQLiteDatabase hooks")
        }

        // 2. 通用 SQLiteDatabase 所有包含 SQL 字符串方法 Hook
        val dbClasses = listOf(
            "com.tencent.wcdb.compat.SQLiteDatabase",
            "com.tencent.wcdb.database.SQLiteDatabase",
            "android.database.sqlite.SQLiteDatabase"
        )
        for (cn in dbClasses) {
            val dbClass = runCatching { XposedHelpers.findClass(cn, cl) }.getOrNull() ?: continue
            for (m in dbClass.declaredMethods) {
                val name = m.name
                if (!name.startsWith("rawQuery") && !name.startsWith("query") && name != "execSQL") continue
                val strIdx = m.parameterTypes.indexOf(String::class.java)
                if (strIdx < 0) continue

                val key = "${dbClass.name}#${m.name}#${m.parameterTypes.joinToString(",") { it.name }}"
                if (!hookedSqlMethods.add(key)) continue

                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            if (activePredicate == null) return
                            val sql = param.args[strIdx] as? String ?: return
                            if (!sql.contains("rconversation", ignoreCase = true)) return
                            ContactDisplayNames.rememberDb(param.thisObject)
                            val rewritten = rewriteConversationSql(sql) ?: return
                            param.args[strIdx] = rewritten
                            logSqlRewrite("SQLiteDatabase#${m.name}", sql, rewritten)
                        }
                    })
                }
            }
        }
    }

    private fun rewriteConversationSql(sql: String): String? {
        val predicate = activePredicate ?: return null
        val lower = sql.lowercase()
        if (!lower.contains("rconversation")) return null
        if (lower.contains("wekit_folder_") || lower.contains("conversationboxservice")) return null

        // 性能优化：跳过纯 count(*) 等聚合/低价值查询，避免未读角标轮询被反复重写造成卡顿
        val trimmed = sql.trimStart().lowercase()
        if (trimmed.startsWith("select count(") || trimmed.startsWith("select distinct count(")) return null

        // 兼容 SQL 别名 (如 FROM rconversation c 或 FROM rconversation AS c)
        var alias = "rconversation"
        val fromIdx = lower.indexOf("from rconversation")
        if (fromIdx >= 0) {
            val afterFrom = sql.substring(fromIdx + "from rconversation".length).trimStart()
            val tokens = afterFrom.split(Regex("\\s+"))
            if (tokens.isNotEmpty()) {
                val firstToken = tokens[0].lowercase()
                if (firstToken == "as" && tokens.size > 1) {
                    val candidate = tokens[1].replace(",", "").replace(";", "").trim()
                    if (candidate.isNotBlank() && candidate !in listOf("where", "order", "group", "limit", "left", "right", "inner", "join")) {
                        alias = candidate
                    }
                } else if (firstToken !in listOf("where", "order", "group", "limit", "left", "right", "inner", "join", ",", ";")) {
                    val candidate = firstToken.replace(",", "").replace(";", "").trim()
                    if (candidate.isNotBlank()) {
                        alias = candidate
                    }
                }
            }
        }

        val adaptedPredicate = if (alias != "rconversation") {
            predicate.replace("rconversation.", "$alias.")
        } else {
            predicate
        }

        // 1. 尝试替换原 SQL 中的 parentRef 条件限制（避免 parentRef IS NULL 阻碍公众号/服务号筛选）
        val replaced = replaceParentRef(sql, alias, "($adaptedPredicate)")
        if (replaced != null) return replaced

        // 2. 兗底追加到 WHERE 语句
        return injectCondition(sql, "($adaptedPredicate)")
    }

    // 日志限流：避免 SQL 重写日志刷屏（性能关键）
    @Volatile private var lastSqlLogTime = 0L
    private fun logSqlRewrite(kind: String, sql: String, rewritten: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastSqlLogTime >= 2000L) {
            lastSqlLogTime = now
            xlog("$kind rewritten (sqlLen=${sql.length} -> ${rewritten.length})")
        }
    }

    private fun replaceParentRef(sql: String, alias: String, condition: String): String? {
        val patterns = listOf(
            Regex("(?i)\\(\\s*(?:$alias\\.)?parentref\\s+is\\s+null\\s+or\\s+(?:$alias\\.)?parentref\\s*=\\s*''\\s*\\)"),
            Regex("(?i)\\(\\s*(?:$alias\\.)?parentref\\s*=\\s*''\\s+or\\s+(?:$alias\\.)?parentref\\s+is\\s+null\\s*\\)"),
            Regex("(?i)(?:$alias\\.)?parentref\\s+is\\s+null"),
            Regex("(?i)(?:$alias\\.)?parentref\\s*=\\s*''")
        )
        for (pattern in patterns) {
            if (pattern.containsMatchIn(sql)) {
                return pattern.replace(sql, condition)
            }
        }
        return null
    }

    private fun injectCondition(sql: String, condition: String): String {
        val lower = sql.lowercase()
        val insertion = listOf(" order by ", " group by ", " limit ")
            .map { lower.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull()
        if (insertion == null) {
            return if (lower.contains(" where ")) "$sql AND $condition"
            else "$sql WHERE $condition"
        }
        val head = sql.substring(0, insertion)
        val tail = sql.substring(insertion)
        return if (head.lowercase().contains("where")) "$head AND $condition$tail"
        else "$head WHERE $condition$tail"
    }

    // ── 主 UI 标签栏 ──

    private fun hookMainUi(cl: ClassLoader) {
        fun hook(it: Class<*>?) {
            for (m in sourceMethods(it)) {
                if (m.name != "onTabCreate") continue
                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            mainUiRef = param.thisObject
                            Thread {
                                ContactDisplayNames.ensureMainDb(cl)
                            }.start()
                            scheduleAttach(param.thisObject)
                        }
                    })
                }
            }
        }
        val viaDex = runCatching {
            DexKitSupport.findMethodByStrings(
                DexKitSupport.appContext!!,
                cl,
                DexKitSupport.modulePath,
                "MicroMsg.MainUI", "onTabCreate, %d"
            )
        }.getOrNull()
        if (viaDex != null) {
            runCatching {
                viaDex.isAccessible = true
                XposedBridge.hookMethod(viaDex, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        mainUiRef = param.thisObject
                        Thread {
                            ContactDisplayNames.ensureMainDb(cl)
                        }.start()
                        mainHandler.post { scheduleAttach(param.thisObject) }
                    }
                })
            }
            return
        }
        runCatching {
            val mainUi = XposedHelpers.findClass("com.tencent.mm.ui.conversation.MainUI", cl)
            hook(mainUi)
        }
    }

    private fun sourceMethods(clazz: Class<*>?): Array<out Method> =
        clazz?.declaredMethods ?: emptyArray()

    private fun registerLifecycleAttach(context: Context) {
        if (lifecycleRegistered) return
        val app = (context as? Application) ?: (context.applicationContext as? Application) ?: return
        lifecycleRegistered = true
        runCatching {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    val cn = activity.javaClass.name
                    if (!cn.contains("LauncherUI") && !cn.contains("MainUI")) return
                    mainUiRef = activity
                    scheduleAttach(activity)
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        }
    }

    /**
     * 多次重试挂载标签栏：冷启动时 onResume 可能早于配置加载完成（isEnabled=false），
     * 或会话 ListView 尚未 inflate 完成，单次 120/500/1200ms 尝试容易漏掉，导致标签栏整体不出现。
     */
    private fun scheduleAttach(host: Any?) {
        if (host == null) return
        attachHost = host
        if (attachScheduled) return
        attachScheduled = true
        val delays = longArrayOf(120L, 400L, 800L, 1500L, 2500L, 4000L, 6000L)
        for ((i, d) in delays.withIndex()) {
            mainHandler.postDelayed({
                runCatching { attachTabBar(host) }
                if (i == delays.lastIndex) attachScheduled = false
            }, d)
        }
    }

    /** 直接 Hook Activity.onResume：即便生命周期回调注册晚于 LauncherUI 首次 resume，也能在后续 resume 时挂载 */
    private fun hookMainUiResume() {
        runCatching {
            XposedBridge.hookAllMethods(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    val cn = act.javaClass.name
                    if (!cn.contains("LauncherUI") && !cn.contains("MainUI")) return
                    mainUiRef = act
                    scheduleAttach(act)
                }
            })
            xlog("hookMainUiResume installed")
        }.onFailure { xlog("hookMainUiResume fail: ${it.message}") }
    }

    /** 从 ActivityThread.mActivities 里找当前已存在的 LauncherUI / MainUI 实例 */
    private fun findExistingMainUi(): Activity? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null) ?: return@runCatching null
        val f = at.getDeclaredField("mActivities").apply { isAccessible = true }
        val map = f.get(current) as? Map<*, *> ?: return@runCatching null
        for (rec in map.values) {
            if (rec == null) continue
            val act = runCatching {
                rec.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(rec) as? Activity
            }.getOrNull() ?: continue
            val cn = act.javaClass.name
            if ((cn.contains("LauncherUI") || cn.contains("MainUI")) && !act.isFinishing) return@runCatching act
        }
        null
    }.getOrNull()

    private fun tryAttachExistingMainUi(attempt: Int) {
        val existing = findExistingMainUi()
        if (existing != null) {
            mainUiRef = existing
            scheduleAttach(existing)
            return
        }
        if (attempt < 5) {
            mainHandler.postDelayed({ tryAttachExistingMainUi(attempt + 1) }, 1500L)
        }
    }

    private fun attachTabBar(host: Any) {
        if (!ConversationGroupConfig.isEnabled()) {
            xlog("attachTabBar skipped: grouping disabled (config not ready?)")
            return
        }
        runCatching {
            val listView = findConversationListView(host)
            if (listView == null) {
                xlog("attachTabBar: conversation list not found, host=${host.javaClass.simpleName}")
                return
            }
            if (listView.getTag(R.id.abc_tag_conv_group_header) == TAB_BAR_TAG) {
                if (tabsViewRef?.isAttachedToWindow != true) refreshTabs()
                return
            }
            val bar = buildTabBar(listView.context)
            val headerAttached = runCatching {
                listView.addHeaderView(bar, null, false)
                true
            }.getOrDefault(false)
            if (!headerAttached) {
                attachTabBarAboveList(listView, bar) ?: run {
                    xlog("attachTabBar: addHeaderView & attachTabBarAboveList both failed")
                    return@runCatching
                }
            }
            listView.setTag(R.id.abc_tag_conv_group_header, TAB_BAR_TAG)
            listViewRef = listView
            selectTab(ConversationGroupConfig.selectedGroupId())
            refreshTabs()
        }.onFailure { xlog("attachTabBar fail: ${it.message}") }
    }

    private fun attachTabBarAboveList(listView: ListView, bar: View): Boolean? {
        val parent = listView.parent as? ViewGroup ?: return null
        val index = parent.indexOfChild(listView)
        if (index < 0) return null
        if (bar.parent != null) runCatching { (bar.parent as? ViewGroup)?.removeView(bar) }
        parent.addView(
            bar,
            index,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        return true
    }

    private fun findConversationListView(host: Any): ListView? {
        listViewRef?.let { if (it.isAttachedToWindow) return it }
        var cursor: Class<*>? = host.javaClass
        var depth = 0
        while (cursor != null && depth < 6) {
            for (f in cursor.declaredFields) {
                runCatching {
                    f.isAccessible = true
                    val v = f.get(host)
                    if (isConversationListView(v)) return v as ListView
                }
            }
            cursor = cursor.superclass
            depth++
        }
        val decor = (host as? Activity)?.window?.decorView as? ViewGroup ?: return null
        fun walk(view: View): ListView? {
            if (isConversationListView(view)) return view as ListView
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val found = walk(view.getChildAt(i))
                    if (found != null) return found
                }
            }
            return null
        }
        return walk(decor)
    }

    private fun isConversationListView(view: Any?): Boolean {
        val list = view as? ListView ?: return false
        if (!list.isShown && !list.isAttachedToWindow) return false
        val name = list.javaClass.name
        if (name.contains("ConversationListView") || name.contains("conversation", ignoreCase = true)) return true
        return list.adapter != null && list.height > 0 && list.childCount > 0
    }

    /** 构建 WeKit 风格的美化 Compose 胶囊标签栏 */
    private fun buildTabBar(ctx: Context): View {
        val tabsView = ConversationTabsView(
            context = ctx,
            onTabSelected = { groupId ->
                xlog("tab click: id=$groupId")
                selectTab(groupId)
            },
            onCreateGroup = {
                ConversationGroupManager.showGroupEditorDialog(ctx, null) {
                    refreshTabs()
                }
            },
            onPresetSettings = {
                ConversationGroupManager.showPresetTagsDialog(ctx) {
                    refreshTabs()
                }
            },
            onEditGroup = { group ->
                ConversationGroupManager.showGroupEditorDialog(ctx, group) {
                    refreshTabs()
                }
            },
            onDeleteGroup = { group ->
                StyledDialogs.confirm(ctx, "删除分组", "确定删除「${group.name}」分组吗？", okLabel = "删除", danger = true) {
                    deleteGroup(group.id)
                    refreshTabs()
                }
            }
        ).apply {
            tag = TAB_BAR_TAG
            setTag(R.id.abc_tag_conv_group_header, TAB_BAR_TAG)
            layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        tabsViewRef = tabsView
        return tabsView
    }

    fun markUnreadAsReadForActiveGroup() {
        val activePred = activePredicate
        val sql = if (activePred.isNullOrBlank()) {
            "UPDATE rconversation SET unReadCount = 0, unReadMuteCount = 0, atCount = 0 WHERE unReadCount > 0 OR unReadMuteCount > 0 OR atCount > 0"
        } else {
            "UPDATE rconversation SET unReadCount = 0, unReadMuteCount = 0, atCount = 0 WHERE (unReadCount > 0 OR unReadMuteCount > 0 OR atCount > 0) AND ($activePred)"
        }
        val ok = ContactDisplayNames.execSql(sql)
        xlog("markUnreadAsReadForActiveGroup ok=$ok, sql=$sql")
        mainHandler.post {
            reloadConversations()
        }
    }

    private fun selectTab(groupId: String) {
        // 注意：这里不能把"短时间再次点击同一分组"当成标记已读——它在真机上会吞掉切换动作
        // 并弹出误导性的"已将消息标记为已读"Toast。标记已读统一走悬浮入口（markUnreadAsReadForActiveGroup）。
        lastGroupClickTime = SystemClock.uptimeMillis()
        lastSelectedGroupId = groupId

        ConversationGroupConfig.setSelectedGroupId(groupId)
        // groupById 走 loadGroups()，预设开关变更/配置文件里残留自定义分组时会取不到；
        // 取不到就从预定义谓词兜底构造，保证 activePredicate 不为 null。
        val group = ConversationGroupConfig.groupById(groupId)
        val predicate = group?.let { ConversationGroupConfig.buildPredicate(it) }
            ?: fallbackPredicate(groupId)
        activePredicate = predicate
        xlog("selectTab: id=$groupId group=${group?.name} predicate=${predicate?.take(80)}")
        mainHandler.post {
            reloadConversations()
        }
    }

    /** 预设分组的兜底谓词：groupById 取不到时也能切分组 */
    private fun fallbackPredicate(id: String): String? = when (id) {
        ConversationGroupConfig.ID_ALL -> null
        ConversationGroupConfig.ID_UNREAD ->
            "(rconversation.unReadCount > 0 OR rconversation.unReadMuteCount > 0)"
        ConversationGroupConfig.ID_FRIENDS ->
            "(rconversation.username NOT LIKE '%@chatroom' AND rconversation.username NOT LIKE '%@im.chatroom' " +
                "AND rconversation.username NOT LIKE 'gh_%' AND rconversation.username NOT LIKE '%@openim')"
        ConversationGroupConfig.ID_GROUPS -> "(rconversation.username LIKE '%@chatroom')"
        ConversationGroupConfig.ID_SERVICES -> "(rconversation.parentRef = 'service_officialaccounts')"
        ConversationGroupConfig.ID_OFFICIALS -> "(rconversation.parentRef = 'officialaccounts')"
        ConversationGroupConfig.ID_OPENIM ->
            "(rconversation.username LIKE '%@openim' OR rconversation.username LIKE '%@im.chatroom')"
        else -> null
    }

    private fun refreshTabs() {
        val selectedId = ConversationGroupConfig.selectedGroupId()
        val group = ConversationGroupConfig.groupById(selectedId)
        val predicate = group?.let { ConversationGroupConfig.buildPredicate(it) }
            ?: fallbackPredicate(selectedId)
        activePredicate = predicate
        xlog("refreshTabs: id=$selectedId predicate=${predicate?.take(80)}")
        tabsViewRef?.refreshState()
        reloadConversations()
    }

    private fun deleteGroup(id: String) {
        val groups = ConversationGroupConfig.loadGroups()
        val custom = groups.filter { !it.isPreset() && it.id != id }
        ConversationGroupConfig.saveGroups(custom)
        if (ConversationGroupConfig.selectedGroupId() == id) {
            ConversationGroupConfig.setSelectedGroupId(ConversationGroupConfig.ID_ALL)
            activePredicate = null
        }
    }

    fun selectNextTab() {
        val groups = ConversationGroupConfig.loadGroups()
        if (groups.isEmpty()) return
        val currentId = ConversationGroupConfig.selectedGroupId()
        val index = groups.indexOfFirst { it.id == currentId }
        val nextIndex = if (index < 0 || index >= groups.size - 1) 0 else index + 1
        val nextGroup = groups[nextIndex]
        selectTab(nextGroup.id)
        mainHandler.post { tabsViewRef?.refreshState() }
    }

    fun selectPreviousTab() {
        val groups = ConversationGroupConfig.loadGroups()
        if (groups.isEmpty()) return
        val currentId = ConversationGroupConfig.selectedGroupId()
        val index = groups.indexOfFirst { it.id == currentId }
        val prevIndex = if (index <= 0) groups.size - 1 else index - 1
        val prevGroup = groups[prevIndex]
        selectTab(prevGroup.id)
        mainHandler.post { tabsViewRef?.refreshState() }
    }

    // ── 刷新 ──

    private fun resolveStorage(cl: ClassLoader) {
        val ctx = DexKitSupport.appContext ?: return
        val mp = DexKitSupport.modulePath

        // 1. 通过 DexKit 动态定位 ConversationStorage 类
        val convStorageClazz = runCatching {
            DexKitSupport.findClassByStrings(
                ctx, cl, mp, "MicroMsg.ConversationStorage", "delChatContact username:"
            )
        }.getOrNull()

        if (convStorageClazz != null) {
            storageClazz = convStorageClazz
            val superClass = convStorageClazz.superclass
            if (superClass != null) {
                // MStorage 类的 3 参数通知方法: notify(int eventType, MStorage stg, Object item)
                notifyMethod = superClass.declaredMethods.firstOrNull { m ->
                    m.parameterTypes.size == 3 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == superClass
                }
                xlog("Found notifyMethod via DexKit: ${notifyMethod?.name} in superClass ${superClass.name}")
            }

            // Hook 构造函数以第一时间捕获 storageRef
            for (c in convStorageClazz.declaredConstructors) {
                runCatching {
                    c.isAccessible = true
                    XposedBridge.hookMethod(c, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            storageRef = param.thisObject
                            xlog("Captured storageRef from constructor: $storageRef")
                        }
                    })
                }
            }
            // 关键兜底：storage 实例往往在模块安装前就创建好了，构造 hook 根本不会触发
            // （日志里表现为 reloadConversations failed: storageRef=null）。
            // 工厂方法在切页/刷新时会被反复调用，补上这条路径才能稳拿实例。
            val factoryClazz = runCatching { XposedHelpers.findClass("com.tencent.mm.model.bh", cl) }.getOrNull()
            factoryClazz?.declaredMethods?.forEach { m ->
                if (m.returnType != convStorageClazz &&
                    !convStorageClazz.isAssignableFrom(m.returnType)
                ) return@forEach
                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val instance = param.result ?: return
                            storageSeen.add(instance)
                            if (storageRef == null) {
                                storageRef = instance
                                xlog("Captured storageRef from factory: $instance")
                            }
                        }
                    })
                }
            }

        } else {
            xlog("ConversationStorage not found via DexKit, using fallback probe")
            val factoryClazz = runCatching { XposedHelpers.findClass("com.tencent.mm.model.bh", cl) }.getOrNull()
            if (factoryClazz != null) {
                for (m in factoryClazz.declaredMethods) {
                    if (m.returnType.name.contains("ConversationStorage") ||
                        m.returnType.name.endsWith("ConversationStorage") ||
                        m.returnType.name.endsWith(".f") ||
                        m.returnType.name.endsWith(".e")
                    ) {
                        storageClazz = m.returnType
                        break
                    }
                }
            }
            val targetCls = storageClazz
            if (targetCls != null) {
                val superClass = targetCls.superclass
                if (superClass != null) {
                    notifyMethod = superClass.declaredMethods.firstOrNull { m ->
                        m.parameterTypes.size == 3 &&
                        m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[1] == superClass
                    }
                }
                factoryClazz?.declaredMethods?.forEach { m ->
                    if (m.returnType != targetCls) return@forEach
                    runCatching {
                        m.isAccessible = true
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val instance = param.result ?: return
                                storageSeen.add(instance)
                                if (storageRef == null) storageRef = instance
                            }
                        })
                    }
                }
            }
        }
    }

    fun getStorageInstance(): Any? = storageRef ?: storageSeen.lastOrNull()

    /**
     * 从宿主对象字段里直接找 storage 实例，不依赖构造/工厂 hook 时机。
     * 采用广度优先 + 深度限制，覆盖 adapter / DataManager / Presenter 等间接持有。
     */
    private fun findStorageFrom(target: Any?): Any? {
        val clazz = storageClazz ?: return null
        if (target == null) return null

        // 1) 先查直接字段（含父类），命中即返回
        var c: Class<*>? = target.javaClass
        while (c != null) {
            for (f in c.declaredFields) {
                if (!clazz.isAssignableFrom(f.type)) continue
                runCatching {
                    f.isAccessible = true
                    val v = f.get(target)
                    if (v != null && clazz.isInstance(v)) {
                        storageRef = v
                        xlog("findStorageFrom ${target.javaClass.simpleName}: $v")
                        return v
                    }
                }
            }
            c = c.superclass
        }

        // 2) 构造/工厂 hook 在部分进程抓不到（实例在模块装载前就建好），
        //    这里从宿主对象的一层间接字段里再找一次（如 adapter.mData / presenter.storage）。
        //    只递归自定义类字段（跳过 framework / primitive），限制访问过的对象避免环。
        val visited = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Any, Boolean>()
        )
        visited.add(target)
        val queue: java.util.ArrayDeque<Any> = java.util.ArrayDeque()
        queue.add(target)
        var scanned = 0
        while (queue.isNotEmpty() && scanned < 120) {
            val cur = queue.removeFirst()
            var cc: Class<*>? = cur.javaClass
            while (cc != null) {
                for (f in cc.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    val ft = f.type
                    if (ft.isPrimitive || ft.name.startsWith("java.") || ft.name.startsWith("android.")) continue
                    val v = runCatching {
                        f.isAccessible = true
                        f.get(cur)
                    }.getOrNull() ?: continue

                    if (clazz.isInstance(v)) {
                        storageRef = v
                        xlog("findStorageFrom deep ${cur.javaClass.simpleName}.${f.name}: $v")
                        return v
                    }
                    if (v !is String && scanned < 120 && visited.add(v)) {
                        queue.addLast(v)
                        scanned++
                    }
                }
                cc = cc.superclass
            }
        }
        return null
    }

    /**
     * 当前微信 8.0.79 的 ConversationStorage（com.tencent.mm.storage.l4）没有静态实例字段，
     * 构造/factory hook 在双开等进程里也常常抓不到。原生获取路径是：
     *   pp0.i1.v(po3.c4)  → 插件组件（实现 com.tencent.mm.plugin.messenger.foundation.h2）
     *   h2.Bj()           → com.tencent.mm.storage.l4
     * 该路径由 dex 反查确认，全程 runCatching。
     */
    private fun findStorageViaPlugin(): Any? {
        val cl = appClassLoader ?: return null
        runCatching {
            val i1 = cl.loadClass("pp0.i1")
            val accessor = i1.declaredMethods.firstOrNull {
                java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.name == "v" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Class::class.java
            } ?: return@runCatching
            accessor.isAccessible = true
            val implCls = runCatching { cl.loadClass("po3.c4") }.getOrNull() ?: return@runCatching
            val comp = accessor.invoke(null, implCls) ?: return@runCatching

            val h2 = runCatching { cl.loadClass("com.tencent.mm.plugin.messenger.foundation.h2") }.getOrNull()
            val getter = h2?.methods?.firstOrNull { it.name == "Bj" && it.parameterTypes.isEmpty() }
                ?: comp.javaClass.methods.firstOrNull { it.name == "Bj" && it.parameterTypes.isEmpty() }
                ?: return@runCatching
            getter.isAccessible = true
            val storage = getter.invoke(comp) ?: return@runCatching
            val cls = storageClazz
            if (cls == null || cls.isInstance(storage)) {
                storageRef = storage
                storageSeen.add(storage)
                xlog("storage via pp0.i1.v(po3.c4).Bj -> ${storage.javaClass.name}")
                return storage
            }
        }.onFailure { xlog("plugin storage fail: ${it.message}") }
        return null
    }

    /**
     * 静态单例兜底：微信升级后（日志中 og5→gg5）构造/factory hook 在部分进程抓不到实例，
     * 但 storage 实例通常由某个单例类的静态字段持有。扫描候选持有类的静态字段，
     * 找到 storageClazz 的实例即返回。全程 runCatching，绝不抛异常。
     */
    private fun findStorageFromStatic(): Any? {
        val clazz = storageClazz ?: return null
        val cl = appClassLoader ?: return null
        // 候选持有类：新版/旧版 factory + MMCore + storage 自身
        val holderNames = listOf(
            "com.tencent.mm.model.bh", "com.tencent.mm.modelappbrand.bh",
            "com.tencent.mm.kernel.a", "com.tencent.mm.kernel.g",
            "com.tencent.mm.sdk.platformtools.MMApplicationContext"
        )
        val candidates = mutableListOf<Class<*>>()
        candidates += clazz
        for (name in holderNames) {
            runCatching { cl.loadClass(name) }.getOrNull()?.let { candidates += it }
        }
        var scanned = 0
        for (holder in candidates) {
            var c: Class<*>? = holder
            while (c != null && scanned < 200) {
                for (f in c.declaredFields) {
                    if (!java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    // 类型不含 storage 特征且非 Object 的字段直接跳过，避免无谓读取触发类初始化
                    val ft = f.type
                    val maybe = clazz.isAssignableFrom(ft) || ft == Any::class.java ||
                        ft.name.contains("Storage", ignoreCase = true)
                    if (!maybe) continue
                    val v = runCatching {
                        f.isAccessible = true
                        f.get(null)
                    }.getOrNull() ?: continue
                    scanned++
                    if (clazz.isInstance(v)) {
                        storageRef = v
                        xlog("findStorageFromStatic ${holder.simpleName}.${f.name}: $v")
                        return v
                    }
                    // 静态字段可能持有单例包装对象，再找一层实例字段
                    if (v !is String && !v.javaClass.name.startsWith("java.")) {
                        val nested = findStorageInInstanceFields(v, clazz)
                        if (nested != null) {
                            storageRef = nested
                            xlog("findStorageFromStatic nested ${holder.simpleName}.${f.name}: $nested")
                            return nested
                        }
                    }
                }
                c = c.superclass
            }
        }
        return null
    }

    /** 在一个对象的一层字段里找 storage 实例（静态兜底用，浅层即可） */
    private fun findStorageInInstanceFields(target: Any, clazz: Class<*>): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(target)
                }.getOrNull() ?: continue
                if (clazz.isInstance(v)) return v
            }
            c = c.superclass
        }
        return null
    }

    fun forceReloadConversations() = reloadConversations()

    private fun reloadConversations() {
        var s = storageRef ?: storageSeen.lastOrNull()
        if (s == null) {
            s = findStorageViaPlugin()
                ?: findStorageFromStatic()
                ?: findStorageFrom(mainUiRef)
                ?: findStorageFrom(listViewRef?.context)
                ?: findStorageFrom(listViewRef?.adapter)
                ?: findStorageFrom(tabsViewRef?.context)
        }
        val m = notifyMethod
        if (s != null && m != null) {
            runCatching {
                m.isAccessible = true
                if (m.parameterTypes.size == 3) {
                    m.invoke(s, 5, s, "")
                    xlog("reloadConversations: invoked notifyMethod (5, storage, '') successfully")
                } else if (m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java) {
                    m.invoke(s, "")
                    xlog("reloadConversations: invoked 1-param notifyMethod")
                } else if (m.parameterTypes.isEmpty()) {
                    m.invoke(s)
                }
                return
            }.onFailure {
                xlog("reloadConversations failed: ${it.message}")
            }
        } else {
            xlog("reloadConversations failed: storageRef=$s, notifyMethod=$m")
        }

        // 保底 1：直接通知会话列表 adapter（ storage 拿不到时也要让切分组有反应）
        runCatching {
            listViewRef?.adapter?.let { adapter ->
                val mItem = adapter.javaClass.getMethod("notifyDataSetChanged")
                mItem.isAccessible = true
                mItem.invoke(adapter)
                xlog("reloadConversations: adapter.notifyDataSetChanged fallback")
            }
        }

        // 保底 2：刷新 MainUI ListView Adapter
        val main = mainUiRef ?: return
        var curr: Class<*>? = main.javaClass
        while (curr != null) {
            for (mItem in curr.declaredMethods) {
                if (mItem.parameterTypes.isEmpty() &&
                    (mItem.name.contains("update") || mItem.name.contains("refresh") || mItem.name.contains("reload"))
                ) {
                    runCatching {
                        mItem.isAccessible = true
                        mItem.invoke(main)
                        return
                    }
                }
            }
            curr = curr.superclass
        }
    }

    fun onChatExit() {
        // 保留接口兼容，聊天退出时若需增量刷新会话列表可在此处理
    }

    private fun xlog(msg: String) {
        Log.e(TAG, msg)
        try { XposedBridge.log("[$TAG] $msg") } catch (_: Throwable) {}
    }
}
