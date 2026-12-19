package io.github.wfly.core.compat

import android.content.Context
import android.util.Log
import io.github.wfly.core.xposed.XposedBridge
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object DexKitCache {
    private const val TAG = "WFly-DexKitCache"

    @Volatile private var isLoaded = false
    private val cacheMap = ConcurrentHashMap<String, String>()
    @Volatile private var cacheFile: File? = null
    /** 内存与磁盘是否不一致；probe 收尾的 flush 只在该标记为 true 时落盘。 */
    @Volatile private var dirty = false

    private fun ensureLoaded(context: Context) {
        if (isLoaded) return
        synchronized(this) {
            if (isLoaded) return
            val ver = WeChatVersion.resolve(context)
            val dir = File("/storage/emulated/0/Android/media/com.tencent.mm/WFly")
            if (!dir.exists()) dir.mkdirs()
            cacheFile = File(dir, "dexkit_cache_${ver.versionCode}.json")
            val readFile = cacheFile
            if (readFile != null && readFile.isFile) {
                runCatching {
                    val json = JSONObject(readFile.readText())
                    json.keys().forEach { k ->
                        cacheMap[k] = json.getString(k)
                    }
                    xlog("loaded ${cacheMap.size} entries for v${ver.versionCode} from ${readFile.parentFile?.name}")
                }.onFailure { xlog("load err: $it") }
            }
            isLoaded = true
        }
    }

    /**
     * 每次 put 立即落盘。
     *
     * 曾尝试 dirty + 800ms 后台节流落盘，但启动期密集 put 后用户若在主界面就绪前
     * 杀掉微信后台，定时器来不及触发，适配结果整批丢失 → 重进读到旧缓存，
     * 被迫反复重进才落盘成功（现场日志：连续三次均 loaded 19 entries 不增长）。
     * 落盘是低频事件（每版本仅一批 30~40 项），同步写代价可接受，可靠性优先。
     */
    @Synchronized
    private fun save() {
        val file = cacheFile ?: return
        val tmp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            val json = JSONObject()
            cacheMap.forEach { (k, v) -> json.put(k, v) }
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            dirty = false
        }.onFailure { xlog("save err: $it") }
    }

    /** 探针完成等明确节点的主动落盘：仅在 dirty 时写，避免无谓 IO。 */
    @Synchronized
    fun flush() {
        if (!dirty) return
        save()
    }

    fun isDirty(): Boolean = dirty

    fun get(context: Context, key: String): String? {
        ensureLoaded(context)
        return cacheMap[key]
    }

    fun put(context: Context, key: String, value: String) {
        ensureLoaded(context)
        if (cacheMap[key] != value) {
            cacheMap[key] = value
            dirty = true
            save()
        }
    }

    /** 值为 null 时不缓存（避免瞬时失败被永久固化），并清除旧的负结果。 */
    fun putNullable(context: Context, key: String, value: String?) {
        ensureLoaded(context)
        if (value == null) {
            if (cacheMap.remove(key) != null) {
                dirty = true
                save()
            }
        } else {
            put(context, key, value)
        }
    }

    fun getList(context: Context, key: String): List<String>? {
        val str = get(context, key) ?: return null
        if (str == "EMPTY") return emptyList()
        return str.split(",").filter { it.isNotBlank() }
    }

    fun putList(context: Context, key: String, list: List<String>) {
        // 负结果不落盘：一次瞬时失败（native 未就绪）不应永久毒化该版本缓存。
        // 但如果此前已有缓存，必须清掉旧结果并落盘。
        if (list.isEmpty()) {
            ensureLoaded(context)
            if (cacheMap.remove(key) != null) {
                dirty = true
                save()
            }
            return
        }
        put(context, key, list.joinToString(","))
    }

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { XposedBridge.log("[$TAG] $msg") }
    }
}
