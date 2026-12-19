// 「支持开发」二级菜单：与设置页其它弹窗（重置确认）同一套 Miuix + material3 AlertDialog 风格。
package io.github.wfly.loader.ui

import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.wfly.core.hooks.SupportDevConfig
import io.github.wfly.core.utils.ModuleResources
import io.github.wfly.loader.ModulePathHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val QR_HEIGHT = 180.dp

/**
 * 支持开发二级菜单。
 *
 * 微信 / 支付宝都只展示收款码图片，长按保存到相册 `Pictures/WFly/`，
 * 再用对应 App「扫一扫 → 相册」识别。不做任何跳转。
 *
 * 图片取自模块 APK 的 assets（模块跑在微信进程，`R.drawable` 的 id 取不到）。
 */
@Composable
fun SupportDevDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var wechatQr by remember { mutableStateOf<Bitmap?>(null) }
    var alipayQr by remember { mutableStateOf<Bitmap?>(null) }
    var wechatFailed by remember { mutableStateOf(false) }
    var alipayFailed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (wechatQr == null && !wechatFailed) {
            val bmp = loadAsset(context.applicationContext, SupportDevConfig.WECHAT_ASSET)
            if (bmp != null) wechatQr = bmp else wechatFailed = true
        }
        if (alipayQr == null && !alipayFailed) {
            val bmp = loadAsset(context.applicationContext, SupportDevConfig.ALIPAY_ASSET)
            if (bmp != null) alipayQr = bmp else alipayFailed = true
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MiuixTheme.colorScheme.surface,
        title = { Text("支持开发", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                QrBlock(
                    title = "微信",
                    desc = "长按下方收款码保存到相册，再用微信「扫一扫 → 相册」识别。",
                    bitmap = wechatQr,
                    failed = wechatFailed,
                    onSave = { bmp -> saveToGallery(context, bmp, "wfly-wechat-qr") }
                )

                Spacer(Modifier.height(14.dp))

                QrBlock(
                    title = "支付宝",
                    desc = "长按下方收款码保存到相册，再用支付宝「扫一扫 → 相册」识别。",
                    bitmap = alipayQr,
                    failed = alipayFailed,
                    onSave = { bmp -> saveToGallery(context, bmp, "wfly-alipay-qr") }
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

/** 单个渠道：标题 + 说明 + 收款码（长按保存）。 */
@Composable
private fun QrBlock(
    title: String,
    desc: String,
    bitmap: Bitmap?,
    failed: Boolean,
    onSave: (Bitmap) -> Unit
) {
    Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    Spacer(Modifier.height(4.dp))
    Text(
        desc,
        fontSize = 12.sp,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    )
    Spacer(Modifier.height(8.dp))

    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "$title 收款码",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .height(QR_HEIGHT)
                .clip(RoundedCornerShape(12.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .pointerInput(bitmap) {
                    detectTapGestures(onLongPress = { onSave(bitmap) })
                }
        )
    } else {
        Text(
            if (failed) "收款码图片加载失败" else "收款码加载中…",
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier
                .fillMaxWidth()
                .height(QR_HEIGHT)
                .clip(RoundedCornerShape(12.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .padding(12.dp)
        )
    }
}

private fun saveToGallery(context: Context, bitmap: Bitmap, name: String) {
    val saved = SupportDevConfig.saveImageToGallery(context, bitmap, name)
    Toast.makeText(
        context,
        if (saved != null) "已保存到相册 Pictures/WFly" else "保存失败，请检查存储权限",
        Toast.LENGTH_SHORT
    ).show()
}

private suspend fun loadAsset(context: Context, assetPath: String): Bitmap? =
    withContext(Dispatchers.IO) {
        runCatching {
            ModuleResources.bitmap(context, ModulePathHolder.modulePath, assetPath)
        }.getOrNull()
    }
