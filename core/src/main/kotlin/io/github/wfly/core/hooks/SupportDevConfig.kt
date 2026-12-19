package io.github.wfly.core.hooks

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import io.github.wfly.core.xposed.XposedBridge

/**
 * 「支持开发」二级菜单的资产与动作层。
 *
 * 微信 / 支付宝都只展示收款码图片，**不做任何跳转**：长按保存到相册
 * （`Pictures/WFly/`），再由用户在自己 App 里「扫一扫 → 相册」识别。
 *
 * 图片取自模块 APK 的 assets（模块跑在微信进程，`R.drawable` 的 id 取不到）。
 */
object SupportDevConfig {
    private const val TAG = "WFly-SupportDev"

    const val WECHAT_ASSET = "support/support_wechat.png"
    const val ALIPAY_ASSET = "support/support_alipay.jpg"

    private fun log(msg: String) {
        runCatching { Log.i(TAG, msg) }
        runCatching { XposedBridge.log("[$TAG] $msg") }
    }

    /**
     * 保存图片到相册 `Pictures/WFly/`。
     *
     * 统一压成 JPEG：带透明通道的图先铺白底，避免二维码区域变黑。
     *
     * @return 成功时的 content uri 字符串，失败返回 null。
     */
    fun saveImageToGallery(context: Context, bitmap: Bitmap, displayName: String): String? = runCatching {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$displayName.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/WFly"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching null
        resolver.openOutputStream(uri)?.use { out ->
            flattenOnWhite(bitmap).compress(Bitmap.CompressFormat.JPEG, 98, out)
        } ?: return@runCatching null
        if (Build.VERSION.SDK_INT >= 29) {
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        log("save qr ok name=$displayName uri=$uri")
        uri.toString()
    }.onFailure {
        log("save qr fail name=$displayName: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /** 有透明通道的图层压 JPEG 会变黑，先合成到白底。 */
    private fun flattenOnWhite(src: Bitmap): Bitmap {
        if (!src.hasAlpha()) return src
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(src, 0f, 0f, null)
        }
        return out
    }
}
