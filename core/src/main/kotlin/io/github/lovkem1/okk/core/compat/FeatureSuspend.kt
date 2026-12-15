package io.github.lovkem1.okk.core.compat

/**
 * 暂不适配的功能清单（当前为空：主题壁纸、存储重定向、虚拟定位已恢复可用）。
 *
 * 若后续某个版本又出现确实无法生效的功能，把它的配置 key 加回 [KEYS]：
 * 设置页自动置灰、点击给提示、对应 hook 也不安装。
 */
object FeatureSuspend {
    /** 点击置灰项时的统一提示 */
    const val HINT = "饼需慢慢画"

    /** 状态页 / 首屏加载时的辅助说明 */
    const val LOADING_HINT = "功能适配中"

    /**
     * 是否在启动页展示「功能适配中」浮层。
     * 用户要求先关掉：默认 false；需要时改回 true 即可，浮层实现仍在 SplashAdaptHint。
     */
    const val SPLASH_HINT_ENABLED = false

    val KEYS: Set<String> = emptySet()

    fun contains(key: String?): Boolean = key != null && key in KEYS
}
