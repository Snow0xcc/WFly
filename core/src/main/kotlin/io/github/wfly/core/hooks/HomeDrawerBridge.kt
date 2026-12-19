package io.github.wfly.core.hooks

import android.app.Activity

/**
 * core → loader 的单向桥（core 不依赖 loader）。
 *
 * 侧边栏已下线，仅保留「悬浮快捷入口 → 打开模块设置」这一条用途，
 * 由 loader 侧在安装时赋值。
 */
object HomeDrawerBridge {
    @Volatile var openSettings: ((Activity) -> Unit)? = null
}
