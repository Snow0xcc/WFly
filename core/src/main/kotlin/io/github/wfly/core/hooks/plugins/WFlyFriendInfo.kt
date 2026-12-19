package io.github.wfly.core.hooks.plugins

import androidx.annotation.Keep

@Keep
data class WFlyFriendInfo(
    val wxid: String,
    val alias: String,
    val nickname: String,
    val remark: String
)
