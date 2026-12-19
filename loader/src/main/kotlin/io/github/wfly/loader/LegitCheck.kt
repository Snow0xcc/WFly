package io.github.wfly.loader

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.io.File

/**
 * 运行时签名自校验：确认当前加载的模块 APK 由正式证书签名，
 * 防止别人对 APK 重签名后“换个域名/作者名”倒卖伪装成正版。
 *
 * 策略（防脆弱性）：
 *  - 直接对模块 APK 文件做 PackageManager.getPackageArchiveInfo（不依赖包可见性，跨进程可靠）。
 *  - 读不到 / 无法解析（极端厂商环境）→ 默认放行，避免误伤正规用户，仅打日志。
 *  - 读到但哈希不匹配（被重签）→ 拒绝注入核心 Hook（模块静默失效，攻击者需先破解此校验）。
 *
 * 目标哈希 = module APK 内 SigningCert.DER 的 SHA256 十六进制，与正式发布证书一致。
 */
object LegitCheck {
    private const val TAG = "WFly-Legit"

    // 正式签名证书 SHA256：构建时由环境变量 WFLY_EXPECTED_SHA256 注入
    // （见 loader/build.gradle.kts，不再硬编码，避免与 keystore / SOP 记录漂移）。
    // 允许带冒号或大小写混写，统一归一化为「大写、无冒号」后比对；为空则跳过官方证书比对。
    private val EXPECTED_SHA256: String =
        runCatching { io.github.wfly.loader.BuildConfig.EXPECTED_SIGN_SHA256 }
            .getOrDefault("")
            .replace(":", "")
            .trim()
            .uppercase()

    /** 构建时注入：是否放行自定义签名（见 loader/build.gradle.kts + gradle.properties） */
    private val ALLOW_CUSTOM_SIGNATURE: Boolean =
        runCatching { io.github.wfly.loader.BuildConfig.ALLOW_CUSTOM_SIGNATURE }.getOrDefault(false)

    /** 构建时注入：可信自定义证书 SHA256（可空） */
    private val customSha: String =
        runCatching { io.github.wfly.loader.BuildConfig.CUSTOM_SIGN_SHA256 }.getOrDefault("")

    @Volatile
    private var cachedResult: Boolean? = null

    /** 是否为本机正式签名。moduleApkPath 来自 LSPosed 注入的模块 sourceDir。 */
    fun isLegit(context: Context, moduleApkPath: String?): Boolean {
        cachedResult?.let { return it }

        // 拿不到路径：无法判定，默认放行（避免误伤）
        val apk = moduleApkPath?.takeIf { it.isNotBlank() && File(it).isFile } ?: run {
            xlog("module path unavailable -> allow")
            return true
        }

        val pm = runCatching { context.packageManager }.getOrNull()
        if (pm == null) {
            xlog("packageManager unavailable -> allow")
            return true
        }

        // 能否读取签名（真正判定依据）
        val readResult = readSignatureSha256(pm, apk)
        val decided = when {
            readResult == null -> {
                // 读不到签名（非标准解析）-> 放行避免误伤
                xlog("cannot read APK signature -> allow")
                true
            }
            EXPECTED_SHA256.isNotEmpty() && readResult.equals(EXPECTED_SHA256, ignoreCase = true) -> {
                xlog("signature MATCH official sha256=$readResult")
                true
            }
            customSha.isNotBlank() &&
                readResult.equals(customSha, ignoreCase = true) -> {
                // 精确匹配构建时配置的可信自定义证书
                xlog("signature MATCH custom sha256=$readResult")
                true
            }
            EXPECTED_SHA256.isEmpty() && customSha.isBlank() && !ALLOW_CUSTOM_SIGNATURE -> {
                // 未注入正式指纹、也未配置自定义指纹、且未放行 -> 无法判定，放行并告警（避免误伤）。
                // 正式发布包必须通过 WFLY_EXPECTED_SHA256 注入指纹，否则失去防重签能力。
                xlog("EXPECTED_SIGN_SHA256 not injected -> allow (release build should set WFLY_EXPECTED_SHA256) got=$readResult")
                true
            }
            ALLOW_CUSTOM_SIGNATURE -> {
                // 定制版：允许用自定义证书签名后仍能注入（方便本地重编译使用）
                xlog("signature not official but custom signatures allowed -> allow sha256=$readResult")
                true
            }
            else -> {
                // 能读到签名但不匹配，且未放行自定义 -> 判定为重签，拦截
                xlog("signature MISMATCH got=$readResult -> block")
                false
            }
        }
        cachedResult = decided
        return decided
    }

    private fun xlog(msg: String) {
        runCatching {
            io.github.wfly.core.xposed.XposedBridge.log("[$TAG] $msg")
        }
    }

    /** 读取模块 APK 内首个签名证书(DER)的 SHA256 十六进制；读不到返回 null。 */
    private fun readSignatureSha256(pm: PackageManager, apk: String): String? = runCatching {
        val info: PackageInfo = pm.getPackageArchiveInfo(apk, PackageManager.GET_SIGNATURES)
            ?: return@runCatching null
        val sigs: Array<Signature> = info.signatures ?: return@runCatching null
        val bytes = sigs.firstOrNull()?.toByteArray() ?: return@runCatching null
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val d = md.digest(bytes)
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append("%02X".format(b))
        sb.toString()
    }.getOrNull()
}
