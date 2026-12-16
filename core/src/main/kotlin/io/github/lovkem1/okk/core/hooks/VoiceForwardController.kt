package io.github.lovkem1.okk.core.hooks

import android.content.ContentValues
import android.content.Context
import android.util.Log
import java.io.File

/**
 * 语音转发：模块自行读取语音数据并构造写入一条新的语音消息，不调用微信原生转发。
 *
 * 覆盖会话内语音与收藏/接收语音（content 为 voicemsg XML）。
 * 写入走共享的 [MessageStorageBridge]（f9.Nb 会 doNotify → 列表重新 bind → 气泡样式重新应用）。
 * 文件失效、复制失败、目标会话无效都返回明确结果，不抛异常到宿主。
 */
object VoiceForwardController {
    private const val TAG = "OKK-VoiceForward"
    private const val VOICE_TYPE = 34
    private const val MIN_FILE_SIZE = 32L

    data class VoiceData(
        val shortName: String,
        val file: File?,
        val durationMs: Long,
        val msgType: Int,
        val content: String,
        val fromFavorite: Boolean,
        val talker: String
    )

    data class Result(val ok: Boolean, val reason: String)

    private val voiceLengthAttr = Regex("""voicelength\s*=\s*["'](\d+)["']""", RegexOption.IGNORE_CASE)
    private val plainVoiceContent = Regex("""^[^:]+:(\d+):\d+$""")

    /** 读取语音消息的路径/URI、时长、类型等数据。 */
    fun capture(context: Context, msg: Any?, talker: String): VoiceData? {
        if (msg == null) return null
        val type = (MessageStorageBridge.getField(msg, "field_type") as? Number)?.toInt()
            ?: runCatching {
                (msg.javaClass.methods.firstOrNull { it.name == "getType" && it.parameterTypes.isEmpty() }
                    ?.invoke(msg) as? Number)?.toInt()
            }.getOrNull() ?: return null
        val content = (MessageStorageBridge.getField(msg, "field_content") as? String)
            ?: strGetter(msg, "j")
        val imgPath = (MessageStorageBridge.getField(msg, "field_imgPath") as? String)
            ?: strGetter(msg, "u0")
        if (content.isBlank() && imgPath.isBlank()) return null
        val favorite = content.contains("voicemsg", ignoreCase = true) ||
            content.contains("<msg", ignoreCase = true) ||
            content.contains("voicelength", ignoreCase = true)
        // 会话内语音是 type=34；收藏/卡片语音可能落在 appmsg(49) 里，按 voicemsg 特征放行
        val voiceLike = type and 0xFFFF == VOICE_TYPE ||
            (favorite && voiceLengthAttr.containsMatchIn(content))
        if (!voiceLike) return null
        val durationMs = parseDurationMs(content)

        val short = normalizeShortName(imgPath)
        val file = if (short.isNotBlank()) locateVoiceFile(context, imgPath, short) else null
        return VoiceData(
            shortName = short,
            file = file,
            durationMs = durationMs,
            msgType = type and 0xFFFF,
            content = content,
            fromFavorite = favorite,
            talker = talker
        )
    }

    /** 会话内 / 收藏语音统一走：读数据 → 复制 → 构造并写入新消息。 */
    fun forward(
        context: Context,
        classLoader: ClassLoader,
        target: String,
        data: VoiceData
    ): Result {
        if (!validTarget(target)) return Result(false, "目标会话无效")
        val src = data.file
            ?: return Result(false, "语音文件已失效（未找到本地文件或 URI 不可读）")
        if (!src.isFile || src.length() < MIN_FILE_SIZE) {
            return Result(false, "语音文件已失效（大小为 ${src.length()}）")
        }

        // 复制：优先写到微信按新短名计算出的语音路径；失败则复用原语音文件，绝不中断转发
        val newShort = "amr_" + System.currentTimeMillis().toString(16) +
            (System.nanoTime() % 0xFFFFL).toString(16).padStart(4, '0')
        val expected = expectedVoicePath(classLoader, newShort)
        val dest = expected ?: if (data.shortName.isNotBlank()) {
            File(src.parentFile, "msg_$newShort.amr")
        } else {
            return Result(false, "无法定位微信语音目录，复制失败")
        }
        val copied = runCatching {
            dest.parentFile?.mkdirs()
            src.inputStream().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
            dest.isFile && dest.length() >= MIN_FILE_SIZE
        }.getOrDefault(false)
        if (!copied && data.shortName.isBlank()) {
            return Result(false, "语音文件复制失败")
        }
        val usedShort = if (copied) newShort else data.shortName
        if (!copied) {
            xlog("copy failed, reuse original voice file=${src.name}")
        }

        val self = selfWxId(classLoader).ifBlank { "weixin" }
        val durationMs = data.durationMs.coerceAtLeast(1000L).coerceAtMost(60_000L)
        val content = "$self:$durationMs:0"
        val createTime = System.currentTimeMillis() / 1000L
        MessageStorageBridge.ensureReady(classLoader)
        xlog("forward start ready=${MessageStorageBridge.ready()} target=$target " +
            "short=$usedShort dur=${durationMs}ms favorite=${data.fromFavorite}")

        // 1) 构造 e9 并交给微信自己的消息插入入口（内部 doNotify → 列表重新 bind → 气泡样式重新应用）
        val msg = MessageStorageBridge.newMessage(classLoader, target)
        if (msg != null) {
            val fields = mapOf<String, Any?>(
                "field_talker" to target,
                "field_content" to content,
                "field_imgPath" to usedShort,
                "field_type" to VOICE_TYPE,
                "field_isSend" to 1,
                "field_status" to 3,
                "field_createTime" to createTime,
                "field_msgId" to 0L,
                "field_msgSvrId" to 0L,
                "field_msgSeq" to 0L,
                "field_talkerId" to 0,
                "field_flag" to 0,
                "field_fromUsername" to self,
                "field_toUsername" to target,
                "field_reserved" to "",
                "field_lvbuffer" to null
            )
            fields.forEach { (k, v) -> MessageStorageBridge.setField(msg, k, v) }
            val inserted = MessageStorageBridge.insert(msg)
            if (inserted != null && inserted > 0L) {
                xlog("voice message inserted id=$inserted talkerLen=${target.length} short=$usedShort dur=${durationMs}ms favorite=${data.fromFavorite} copied=$copied")
                return Result(true, "已写入语音消息")
            }
        }

        // 2) DB 层兜底
        val cv = ContentValues().apply {
            put("talker", target)
            put("content", content)
            put("imgPath", usedShort)
            put("type", VOICE_TYPE)
            put("isSend", 1)
            put("status", 3)
            put("createTime", createTime)
            put("msgSvrId", 0L)
            put("msgSeq", 0L)
            put("talkerId", 0)
            put("flag", 0)
        }
        val inserted = MessageStorageBridge.insertValues(cv)
        if (inserted != null && inserted >= 0L) {
            MessageStorageBridge.notifyStorage()
            xlog("voice message inserted via DB id=$inserted short=$usedShort copied=$copied")
            return Result(true, "已写入语音消息（DB 兜底）")
        }
        return Result(false, "写入新语音消息失败（消息库入口不可用）")
    }

    // ── 数据读取 ────────────────────────────────────────────────────────────

    private fun normalizeShortName(raw: String): String {
        val t = raw.trim()
        if (t.isBlank() || t.startsWith("content://", true)) return ""
        if (t.contains('/') || t.contains('\\')) return ""
        return t.removePrefix("msg_").removeSuffix(".amr")
    }

    /** 语音短名 → 本地文件；支持 content:// URI 与微信 voice2 目录。 */
    private fun locateVoiceFile(context: Context, raw: String, short: String): File? {
        if (raw.startsWith("content://", true)) {
            return runCatching {
                val out = File(context.cacheDir, "okk_voice_$short.amr")
                context.contentResolver.openInputStream(android.net.Uri.parse(raw))?.use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                } ?: return null
                out.takeIf { it.isFile && it.length() >= MIN_FILE_SIZE }
            }.getOrNull()
        }
        val direct = File(raw)
        if (direct.isFile && direct.length() >= MIN_FILE_SIZE) return direct

        val candidates = listOf("msg_$short.amr", "$short.amr")
        val roots = listOfNotNull(
            runCatching { context.dataDir }.getOrNull(),
            runCatching { context.filesDir }.getOrNull(),
            File("/storage/emulated/0/Android/media/com.tencent.mm")
        ).distinctBy { it.absolutePath }
        for (root in roots) {
            val voice2 = findVoice2Dir(root) ?: continue
            val hit = findFile(voice2, candidates)
            if (hit != null) return hit
        }
        return null
    }

    private fun findVoice2Dir(root: File): File? {
        if (!root.isDirectory) return null
        if (root.name == "voice2") return root
        val stack = ArrayDeque<File>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 4000) {
            val dir = stack.removeFirst()
            visited++
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (c in children) {
                if (!c.isDirectory) continue
                if (c.name == "voice2") return c
                if (c.name.startsWith(".")) continue
                stack.addLast(c)
            }
        }
        return null
    }

    private fun findFile(root: File, names: List<String>): File? {
        val stack = ArrayDeque<File>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 6000) {
            val dir = stack.removeFirst()
            visited++
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (c in children) {
                if (c.isFile && c.name in names && c.length() >= MIN_FILE_SIZE) return c
                if (c.isDirectory) stack.addLast(c)
            }
        }
        return null
    }

    /** 微信按短名计算出的语音完整路径（f71.d1.k → c1 的 String 字段）。 */
    private fun expectedVoicePath(classLoader: ClassLoader, short: String): File? {
        return runCatching {
            val d1 = classLoader.loadClass("f71.d1")
            val k = d1.declaredMethods.firstOrNull {
                it.name == "k" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            } ?: return null
            k.isAccessible = true
            val info = k.invoke(null, short) ?: return null
            var c: Class<*>? = info.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (f.type != String::class.java) continue
                    f.isAccessible = true
                    val v = f.get(info) as? String ?: continue
                    if (v.contains("voice2") && (v.contains('/') || v.contains('\\'))) {
                        return@runCatching File(v)
                    }
                }
                c = c.superclass
            }
            null
        }.getOrNull()
    }

    private fun parseDurationMs(content: String): Long {
        plainVoiceContent.find(content)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { raw ->
            return if (raw > 120L) raw else raw * 1000L
        }
        voiceLengthAttr.find(content)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { raw ->
            return if (raw > 120L) raw else raw * 1000L
        }
        return 1000L
    }

    private fun validTarget(target: String): Boolean {
        val t = target.trim()
        if (t.isEmpty() || t.length > 128) return false
        if (t.equals("notifymessage", true)) return false
        if (t.startsWith("content://") || t.contains('/')) return false
        // 文件传输助手是用户指定的测试目标，明确放行
        if (t.equals("filehelper", true)) return true
        return t.endsWith("@chatroom") || t.endsWith("@im.chatroom") ||
            t.startsWith("wxid_") || t.matches(Regex("[a-zA-Z][\\w@.\\-]{2,80}"))
    }

    private fun selfWxId(cl: ClassLoader): String = runCatching {
        val y1 = cl.loadClass("l41.y1")
        val m = y1.declaredMethods.firstOrNull {
            it.name == "u" && it.parameterTypes.isEmpty() && it.returnType == String::class.java
        } ?: return ""
        m.isAccessible = true
        (m.invoke(null) as? String).orEmpty()
    }.getOrDefault("")

    private fun strGetter(msg: Any, name: String): String = runCatching {
        val m = msg.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.isEmpty() && it.returnType == String::class.java
        } ?: return@runCatching ""
        (m.invoke(msg) as? String).orEmpty()
    }.getOrDefault("")

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching {
            io.github.lovkem1.okk.core.xposed.XposedBridge.log("[$TAG] $msg")
        }
    }
}
