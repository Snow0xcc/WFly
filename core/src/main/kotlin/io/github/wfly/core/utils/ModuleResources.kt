package io.github.wfly.core.utils

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import java.util.zip.ZipFile

/**
 * 模块自身资源访问。
 *
 * 模块 hook 在微信进程里运行，`context.resources` 是微信的 Resources，
 * 用编译期 `R.drawable.xxx` 的 id 取图，拿到的要么是微信同 id 资源，
 * 要么直接 Resources$NotFoundException——这是收款码图片不显示的根因。
 *
 * 三条路按可靠性排序：
 *  1. **assets + ZipFile**：assets 不会被 aapt 改名（res/drawable 会被重命名成 res/S5.png），
 *     也不受 Android 11 包可见性 / 隐藏 API 限制。微信进程里唯一稳的路。
 *  2. 模块自身进程（设置页 Compose）：直接读自己的 assets。
 *  3. 兜底：独立 AssetManager/Resources（部分 ROM 上 addAssetPath 被隐藏 API 拦截）。
 */
object ModuleResources {
    private const val MODULE_PACKAGE = "io.github.wfly"
    private const val TAG = "WFly-ModuleRes"

    /** 由 loader 在入口处设置模块 APK 路径（core 不依赖 loader） */
    @Volatile var modulePath: String? = null

    @Volatile private var cached: Resources? = null
    @Volatile private var cachedPath: String? = null

    private val bitmapCache = HashMap<String, Bitmap>()

    private fun log(msg: String) {
        runCatching { android.util.Log.i(TAG, msg) }
        runCatching { io.github.wfly.core.xposed.XposedBridge.log("[$TAG] $msg") }
    }

    /**
     * 从模块 APK 的 assets 读位图，失败返回 null（调用方兜底）。
     * @param assetPath 相对 assets 的路径，如 "support/support_wechat.png"
     */
    @Synchronized
    fun bitmap(context: Context, modulePath: String?, assetPath: String): Bitmap? {
        val path = modulePath ?: this.modulePath ?: pathFromPackageManager(context)
        val key = "${path ?: "-"}|$assetPath"
        bitmapCache[key]?.let { if (!it.isRecycled) return it }

        var out: Bitmap? = null
        var from = "none"

        // 1) 模块自身进程：assets 就是自己的，直接开
        if (context.packageName == MODULE_PACKAGE) {
            out = runCatching {
                context.assets.open(assetPath).use { BitmapFactory.decodeStream(it) }
            }.onFailure { log("own assets fail $assetPath: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull()
            if (out != null) from = "ownAssets"
        }

        // 2) 微信进程：zip 直读模块 APK 的 assets 条目
        if (out == null && !path.isNullOrBlank()) {
            out = runCatching {
                ZipFile(path).use { zip ->
                    val entry = zip.getEntry("assets/$assetPath")
                        ?: zip.entries().toList().firstOrNull { it.name.endsWith("/$assetPath") }
                        ?: return@use null
                    zip.getInputStream(entry).use { BitmapFactory.decodeStream(it) }
                }
            }.onFailure { log("zip fail $assetPath path=$path: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull()
            if (out != null) from = "apkZip"
        }

        // 3) 兜底：独立 Resources（旧方案）
        if (out == null) {
            val name = assetPath.substringAfterLast('/').substringBeforeLast('.')
            out = drawable(context, path, name)?.let { drawableToBitmap(it) }
            if (out != null) from = "resources"
        }

        log("load $assetPath from=$from ok=${out != null} size=${out?.width}x${out?.height} path=${path ?: "null"}")
        if (out != null) bitmapCache[key] = out
        return out
    }

    fun drawable(context: Context, modulePath: String?, name: String): Drawable? {
        val res = resources(context, modulePath) ?: return null
        val id = res.getIdentifier(name, "drawable", MODULE_PACKAGE)
        if (id == 0) return null
        return runCatching {
            @Suppress("DEPRECATION")
            res.getDrawable(id, null)
        }.getOrNull()
    }

    fun resources(context: Context, modulePath: String?): Resources? {
        val path = modulePath ?: this.modulePath ?: pathFromPackageManager(context)
        if (path.isNullOrBlank()) return cached
        if (path == cachedPath && cached != null) return cached

        // 方案 A：模块已作为普通 App 安装，直接 createPackageContext 拿到它的 Resources
        runCatching {
            val flag = if (Build.VERSION.SDK_INT >= 29)
                Context.CONTEXT_IGNORE_SECURITY or Context.CONTEXT_INCLUDE_CODE
            else Context.CONTEXT_IGNORE_SECURITY
            val modCtx = context.createPackageContext(MODULE_PACKAGE, flag)
            val r = modCtx.resources
            if (r.getIdentifier("support_wechat", "drawable", MODULE_PACKAGE) != 0) {
                cached = r
                cachedPath = path
                return r
            }
            log("createPackageContext ok but drawable missing (res 可能已被 aapt 改名)")
        }.onFailure { log("createPackageContext fail: ${it.javaClass.simpleName}: ${it.message}") }

        // 方案 B：从模块 APK 路径新建 AssetManager（反射 addAssetPath）
        val res = runCatching {
            val amCls = Class.forName("android.content.res.AssetManager")
            val ctor = amCls.getDeclaredConstructor()
            ctor.isAccessible = true
            val am = ctor.newInstance() as android.content.res.AssetManager
            val addAssetPath = amCls.getMethod("addAssetPath", String::class.java)
            val ok = addAssetPath.invoke(am, path) as? Int ?: 0
            if (ok == 0) return@runCatching null
            val r = Resources(am, context.resources.displayMetrics, context.resources.configuration)
            if (r.getIdentifier("support_wechat", "drawable", MODULE_PACKAGE) == 0) return@runCatching null
            r
        }.onFailure { log("addAssetPath fail: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()

        if (res != null) {
            cached = res
            cachedPath = path
        } else {
            log("resources unavailable path=$path")
        }
        return res ?: cached
    }

    private fun pathFromPackageManager(context: Context): String? = runCatching {
        context.packageManager.getApplicationInfo(MODULE_PACKAGE, PackageManager.GET_META_DATA).sourceDir
    }.onFailure {
        log("sourceDir lookup fail: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    private fun drawableToBitmap(d: Drawable): Bitmap? = runCatching {
        val w = d.intrinsicWidth.takeIf { it > 0 } ?: 512
        val h = d.intrinsicHeight.takeIf { it > 0 } ?: 512
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        d.setBounds(0, 0, w, h)
        d.draw(c)
        bmp
    }.getOrNull()

    fun invalidate() {
        cached = null
        cachedPath = null
        synchronized(this) { bitmapCache.clear() }
    }
}
