package io.github.wfly.core.hooks

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import io.github.wfly.core.xposed.XC_MethodHook
import io.github.wfly.core.xposed.XposedBridge
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 下载重定向：通过拦截微信保存到手机的入口方法 (ScopedStorageUtil.c)，
 * 并利用用户通过 SAF (Storage Access Framework) 授权的 Uri 进行复制。
 * 完美绕过 Android 11+ scoped storage 权限限制，实现任意目录保存。
 */
object DownloadRedirectHook {
    private const val TAG = "WFly-DownloadRedirect"
    const val KEY_ENABLED = "download_redirect_enabled"
    const val KEY_DIR = "download_redirect_dir"
    const val KEY_TREE_URI = "download_redirect_tree_uri"
    const val DEFAULT_DIR = "/storage/emulated/0/Android/media/com.tencent.mm/WFly/download"

    private val installed = AtomicBoolean(false)
    /** ScopedStorageUtil 入口是否 hook 成功（install 自检关键点） */
    private val scopedStorageHooked = AtomicBoolean(false)

    /** 用户新选中的目录（点“保存”才落盘），由设置弹窗写入、WFlySettingsDialog 的 onActivityResult hook 缓存 */
    @Volatile
    private var pendingTreeUriValue: String? = null

    /** 最近一次真正搬运成功的时间/落地路径；Toast 只在这个时候改写，避免「提示成功但文件没搬」 */
    @Volatile
    private var lastRedirectAt = 0L
    @Volatile
    private var lastRedirectPath = ""

    fun setPendingTreeUri(uri: String) {
        pendingTreeUriValue = uri
    }

    /** 取出并清空待保存目录；null 表示没有新选择 */
    fun takePendingTreeUri(): String? {
        val v = pendingTreeUriValue
        pendingTreeUriValue = null
        return v
    }

    fun install(context: Context, classLoader: ClassLoader, modulePath: String?) {
        if (!installed.compareAndSet(false, true)) return
        // 暂不适配：设置页置灰的同时不安装 hook，避免提示成功但文件没搬
        if (io.github.wfly.core.compat.FeatureSuspend.contains(KEY_ENABLED)) {
            xlog("install skipped: suspended (${io.github.wfly.core.compat.FeatureSuspend.HINT})")
            return
        }
        xlog("installing...")
        locateAndHookScopedStorageUtil(classLoader)
        hookExportFileRedirect(classLoader)
        locateAndHookToastMsg(classLoader)
        // install 自检：关键入口（ScopedStorageUtil）必须 hook 到，否则保存重定向不可能生效
        io.github.wfly.core.startup.FeatureHookRegistry.reportEffective(
            "DownloadRedirect",
            scopedStorageHooked.get(),
            if (scopedStorageHooked.get()) "保存入口已拦截" else "ScopedStorageUtil 入口未命中"
        )
    }

    /**
     * 8.0.7x~8.0.8x 真正的「保存到手机」入口在 ExportFileUtil：
     *   exportImageImpl / exportVideoImpl / b / d (Context, src, dest) -> String
     *   g (Context, src, dest, z6) -> String
     * 保存流程已经不再走 ScopedStorageUtil.c（8.0.80 实测），所以这里改为：
     * 调用原方法拿到它自己算出的落地路径 → 复制到配置目录 → 把返回值改成我们的路径。
     * 不改参数，失败最多是多一份副本，不会破坏微信自身的保存。
     */
    private fun hookExportFileRedirect(cl: ClassLoader) {
        runCatching {
            val clazz = Class.forName("com.tencent.mm.platformtools.ExportFileUtil", false, cl)
            var hooked = 0
            for (m in clazz.declaredMethods) {
                val params = m.parameterTypes
                if (params.size < 3) continue
                if (params[0].name != "android.content.Context") continue
                if (params[1] != String::class.java || params[2] != String::class.java) continue
                if (m.returnType != String::class.java) continue
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching {
                            if (!isEnabled()) return
                            val res = param.result as? String ?: return
                            if (res.isBlank() || res.startsWith("content://")) return
                            val src = File(res)
                            if (!src.isFile || src.length() <= 0L) return
                            val dir = saveDir()
                            if (src.absolutePath.startsWith(dir)) return
                            val target = File(dir, src.name)
                            target.parentFile?.mkdirs()
                            src.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o) } }
                            if (target.length() <= 0L) return
                            // 复制成功后尽力删掉微信默认目录里的原件，避免同一份文件留两处
                            if (src.absolutePath.contains("/Download/") ||
                                src.absolutePath.contains("/WeiXin") ||
                                src.absolutePath.contains("/MicroMsg/")
                            ) {
                                runCatching { src.delete() }
                            }
                            lastRedirectAt = android.os.SystemClock.elapsedRealtime()
                            lastRedirectPath = target.absolutePath
                            param.result = target.absolutePath
                            xlog("export redirect ok -> ${target.absolutePath}")
                        }.onFailure {
                            xlog("export redirect fail: ${it.javaClass.simpleName}/${it.message}")
                        }
                    }
                })
                hooked++
            }
            xlog("hooked ExportFileUtil export methods=$hooked")
        }.onFailure { xlog("locate ExportFileUtil export fail: ${it.message}") }
    }

    // ── 1.1 替换微信保存成功后的 Toast 弹窗文本 ──
    private fun locateAndHookToastMsg(cl: ClassLoader) {
        // 1. 拦截 ExportFileUtil.m (常用的文件保存提示入口)
        runCatching {
            val clazz = Class.forName("com.tencent.mm.platformtools.ExportFileUtil", false, cl)
            val m = clazz.declaredMethods.firstOrNull { cand ->
                cand.name == "m" && cand.parameterCount == 2 &&
                    cand.parameterTypes[0] == Context::class.java &&
                    cand.parameterTypes[1] == String::class.java
            }
            if (m != null) {
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching {
                            if (!isEnabled()) return
                            val msg = param.args.getOrNull(1) as? String ?: return
                            val newMsg = rewriteToastMsg(msg)
                            if (newMsg != null) {
                                param.args[1] = newMsg
                                xlog("ExportFileUtil toast rewritten: $newMsg")
                            }
                        }
                    }
                })
                xlog("hooked ExportFileUtil.m")
            }
        }.onFailure { xlog("locate ExportFileUtil fail: ${it.message}") }

        // 2. 全局拦截 Android 原生 Toast.makeText，兜底替换所有包含 WeiXin 路径的提示
        runCatching {
            val toastClass = android.widget.Toast::class.java
            val makeTextMethods = toastClass.declaredMethods.filter { 
                it.name == "makeText" && it.parameterTypes.size >= 2 && 
                it.parameterTypes[1] == CharSequence::class.java 
            }
            
            for (m in makeTextMethods) {
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching {
                            if (!isEnabled()) return
                            val msg = param.args.getOrNull(1)?.toString() ?: return
                            val newMsg = rewriteToastMsg(msg)
                            if (newMsg != null) {
                                param.args[1] = newMsg
                                xlog("Toast.makeText rewritten: $newMsg")
                            }
                        }
                    }
                })
            }
            xlog("hooked Toast.makeText")
        }.onFailure { xlog("locate Toast.makeText fail: ${it.message}") }
    }

    private fun rewriteToastMsg(msg: String): String? {
        if (msg.isBlank()) return null
        // 1. 忽略模块设置、配置、对话框类 Toast
        if (msg.contains("设置") || msg.contains("配置") || msg.contains("快捷") || 
            msg.contains("分组") || msg.contains("模式") || msg.contains("开关") ||
            msg.contains("气泡") || msg.contains("贴图") || msg.contains("修改") ||
            msg.contains("本地")) {
            return null
        }
        // 2. 忽略失败提示
        if (msg.contains("失败") || msg.contains("fail", true)) {
            return null
        }
        // 3. 仅对图片、视频、文件保存或含微信路径的提示生效
        val isFileSaveToast = msg.contains("WeiXin", ignoreCase = true) ||
            msg.contains("WeChat", ignoreCase = true) ||
            msg.contains("MicroMsg", ignoreCase = true) ||
            msg.contains("Pictures", ignoreCase = true) ||
            msg.contains("DCIM", ignoreCase = true) ||
            msg.contains("相册") || msg.contains("图片") || msg.contains("视频") ||
            msg.contains("文件")

        if (isFileSaveToast && (msg.contains("保存") || msg.contains("下载") || msg.contains("Download"))) {
            // 只有「本次真的搬走了文件」才改写提示。否则就是把微信默认路径伪装成配置路径，
            // 用户以为生效、实际文件还在原地——这是之前「重定向失效但提示成功」的直接原因。
            val at = lastRedirectAt
            val path = lastRedirectPath
            if (at <= 0L || path.isBlank() || android.os.SystemClock.elapsedRealtime() - at > 10_000L) return null
            return "已保存到: $path"
        }
        return null
    }

    // ── 1. ScopedStorageUtil 保存入口 ──
    // 8.0.76: u6.c(Context, src, dest, Uri, y6) -> boolean
    // 8.0.79: v6.c(Context, src, dest, Uri, z6) -> boolean（类重命名 u6→v6，末参数 y6→z6）
    // 两个版本都尝试，末参数类型不写死（只校验前 3 参 + 第 4 参 Uri），提升跨版本兼容。
    private fun locateAndHookScopedStorageUtil(cl: ClassLoader) {
        // 类名密文：v6（8.0.79）优先，u6（8.0.76）兜底
        val classCandidates = listOf(
            "hSwCwDZD3C5BwTVKxztAw3RH1ykC3jcCxzRJ0DRJx3RB3Dk=" to "v6(8.0.79)",
            "hS8CwDZD3C5BwTVKxztAw3RH1ykC3jcCxzRJ0DRJx3RB3Dk=" to "u6(8.0.76)"
        )
        runCatching {
            var clazz: Class<*>? = null
            var hitLabel = ""
            for ((enc, label) in classCandidates) {
                val c = runCatching {
                    Class.forName(io.github.wfly.core.common.SecureStrings.d(enc), false, cl)
                }.getOrNull()
                if (c != null) { clazz = c; hitLabel = label; break }
            }
            if (clazz == null) {
                xlog("ScopedStorageUtil class not found (tried v6/u6)")
                return
            }
            val m = clazz.declaredMethods.firstOrNull { cand ->
                cand.returnType == Boolean::class.javaPrimitiveType &&
                    cand.parameterCount == 5 &&
                    cand.parameterTypes.getOrNull(0)?.name == "android.content.Context" &&
                    cand.parameterTypes.getOrNull(1)?.name == "java.lang.String" &&
                    candidateIsStringOrCharSequence(cand.parameterTypes.getOrNull(2)) &&
                    candidateIsUri(cand.parameterTypes.getOrNull(3))
            }
            if (m == null) {
                xlog("ScopedStorageUtil.c not found in $hitLabel")
                return
            }
            scopedStorageHooked.set(true)

            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isEnabled()) return

                        val ctx = param.args.getOrNull(0) as? Context ?: return
                        val src = param.args.getOrNull(1) as? String ?: return
                        val dest = param.args.getOrNull(2) as? String ?: return
                        val srcFile = File(src)
                        val fileName = File(dest).name

                        // 入口命中日志：用来确认该版本保存是否仍走这里（之前只有安装日志，无法判断）
                        xlog("entry hit file=$fileName dest=$dest tree=${saveTreeUri().take(20)}")

                        if (!srcFile.isFile) {
                            xlog("source missing: $src")
                            return
                        }

                        val treeUriStr = saveTreeUri()
                        val savedPath = if (treeUriStr.isNotBlank()) {
                            copyViaSaf(ctx, srcFile, Uri.parse(treeUriStr), fileName)
                        } else {
                            copyToDir(ctx, srcFile, fileName)
                        }

                        if (savedPath.isNullOrBlank()) {
                            // 搬运失败：放行微信原逻辑，Toast 也保持原文，不制造「假成功」
                            xlog("redirect failed -> fallback original")
                            return
                        }
                        lastRedirectAt = android.os.SystemClock.elapsedRealtime()
                        lastRedirectPath = savedPath
                        param.result = true
                        xlog("redirect ok -> $savedPath")
                    }.onFailure { xlog("redirect hook fail: ${it.stackTraceToString()}") }
                }
            })
            xlog("hooked ScopedStorageUtil.c ${clazz.name}.${m.name}")
        }.onFailure { xlog("locate ScopedStorageUtil fail: ${it.message}") }
    }

    /** 第 2 个 src 参数历史上是 String，个别版本可能是 CharSequence，放宽校验 */
    private fun candidateIsStringOrCharSequence(t: Class<*>?): Boolean =
        t == String::class.java || t == CharSequence::class.java

    /** 第 4 个参数是 SAF 的 Uri；个别版本可能声明为其子类，按 isAssignableFrom 判断 */
    private fun candidateIsUri(t: Class<*>?): Boolean =
        t != null && Uri::class.java.isAssignableFrom(t)

    // ── 实际搬运（无 SAF 授权也必须有路径，否则「重定向」等于没做） ──────────────

    /** SAF 目录复制（用户授权过 tree uri 时），返回落地路径 */
    private fun copyViaSaf(ctx: Context, src: File, treeUri: Uri, fileName: String): String? = runCatching {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val newFileUri = DocumentsContract.createDocument(ctx.contentResolver, docUri, "*/*", fileName)
            ?: run {
                xlog("SAF createDocument null")
                return@runCatching null
            }
        ctx.contentResolver.openOutputStream(newFileUri)?.use { out ->
            src.inputStream().use { it.copyTo(out) }
        } ?: return@runCatching null
        formatTreeUriToPath(treeUri.toString()).trimEnd('/') + "/" + fileName
    }.getOrElse {
        xlog("SAF copy fail: ${it.javaClass.simpleName}/${it.message}")
        null
    }

    /**
     * 直接复制到设置目录。默认目录在微信自己的 media 目录下（微信进程有写权限），
     * 自定义公共目录可能 EACCES，退回 MediaStore 落到公共 Download 下。
     */
    private fun copyToDir(ctx: Context, src: File, fileName: String): String? {
        val dir = saveDir()
        runCatching {
            val target = File(dir, fileName)
            target.parentFile?.mkdirs()
            src.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o) } }
            if (target.length() > 0L) return target.absolutePath
        }.onFailure { xlog("direct copy fail $dir: ${it.javaClass.simpleName}/${it.message}") }

        return runCatching { copyViaMediaStore(ctx, src, fileName, dir) }
            .getOrElse {
                xlog("mediastore copy fail: ${it.javaClass.simpleName}/${it.message}")
                null
            }
    }

    /** MediaStore 插入公共下载目录（Android 10+ 免存储权限），返回展示路径 */
    private fun copyViaMediaStore(ctx: Context, src: File, fileName: String, dir: String): String? {
        if (android.os.Build.VERSION.SDK_INT < 29) return null
        val rel = mediaRelativePath(dir)
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mimeOf(fileName))
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, rel)
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(COLLECTION(), values) ?: return null
        ctx.contentResolver.openOutputStream(uri)?.use { out ->
            src.inputStream().use { it.copyTo(out) }
        } ?: return null
        values.clear()
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
        runCatching { ctx.contentResolver.update(uri, values, null, null) }
        return "/storage/emulated/0/" + rel.trim('/') + "/" + fileName
    }

    @android.annotation.SuppressLint("NewApi")
    private fun COLLECTION(): Uri =
        android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** 配置目录 → MediaStore RELATIVE_PATH；非标准根目录时落到 Download/<末级目录>/ */
    private fun mediaRelativePath(dir: String): String {
        val d = dir.trim()
            .removePrefix("/storage/emulated/0/")
            .removePrefix("/sdcard/")
            .trim('/')
        val first = d.substringBefore('/')
        val allowed = setOf("Download", "Documents", "Movies", "Pictures", "Music")
        return if (first in allowed) "$d/" else "Download/${d.substringAfter('/', "WFly")}/"
    }

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    // ── 配置 ─────────────────────────────────────────────────────────────────

    fun formatTreeUriToPath(uriStr: String): String {
        if (uriStr.isBlank()) return DEFAULT_DIR
        if (!uriStr.startsWith("content://")) return uriStr
        return runCatching {
            val uri = Uri.parse(uriStr)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val decoded = Uri.decode(docId)
            when {
                decoded.startsWith("primary:", ignoreCase = true) -> {
                    val rel = decoded.substring(8).trimStart('/')
                    if (rel.isBlank()) "/storage/emulated/0" else "/storage/emulated/0/$rel"
                }
                decoded.startsWith("raw:", ignoreCase = true) -> {
                    decoded.substring(4)
                }
                decoded.contains(":") -> {
                    val volume = decoded.substringBefore(":")
                    val rel = decoded.substringAfter(":").trimStart('/')
                    if (volume.matches(Regex("(?i)[A-F0-9]{4}-[A-F0-9]{4}"))) {
                        if (rel.isBlank()) "/storage/$volume" else "/storage/$volume/$rel"
                    } else if (rel.startsWith("storage/")) {
                        "/$rel"
                    } else {
                        if (rel.isBlank()) "/$volume" else "/storage/emulated/0/$rel"
                    }
                }
                else -> decoded
            }
        }.getOrElse {
            runCatching { Uri.decode(uriStr) }.getOrDefault(uriStr)
        }
    }

    fun isEnabled(): Boolean = runCatching {
        PublicConfigStore.getBoolean(KEY_ENABLED, false)
    }.getOrDefault(false)

    fun saveDir(): String = runCatching {
        PublicConfigStore.getString(KEY_DIR, DEFAULT_DIR)
    }.getOrDefault(DEFAULT_DIR).ifBlank { DEFAULT_DIR }

    fun saveTreeUri(): String = runCatching {
        PublicConfigStore.getString(KEY_TREE_URI, "")
    }.getOrDefault("")

    fun setEnabled(on: Boolean) {
        PublicConfigStore.putBoolean(KEY_ENABLED, on, false)
    }

    fun setSaveDir(dir: String) {
        val normalized = dir.trim().replace('\\', '/').trimEnd('/').ifBlank { DEFAULT_DIR }
        PublicConfigStore.putPersisted(KEY_DIR, normalized)
    }

    fun setSaveTreeUri(uri: String) {
        PublicConfigStore.putPersisted(KEY_TREE_URI, uri)
    }

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { XposedBridge.log("[$TAG] $msg") }
    }
}
