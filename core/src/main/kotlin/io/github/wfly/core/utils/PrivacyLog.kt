package io.github.wfly.core.utils

/**
 * 敏感标识脱敏：wxid、昵称、消息正文不得明文进入 logcat / 框架日志。
 * 只保留长度与少量特征前缀，便于定位问题而不泄露用户数据。
 */
object PrivacyLog {
    /** wxid / room id：保留前 2 + 后 2 位，中间打码。 */
    @JvmStatic
    fun id(value: Any?): String {
        val s = value?.toString().orEmpty()
        return when {
            s.isEmpty() -> "<empty>"
            s.length <= 4 -> "*".repeat(s.length)
            else -> "${s.take(2)}…${s.takeLast(2)}(len=${s.length})"
        }
    }

    /** 昵称 / 任意文本：只输出字符数，不输出内容。 */
    @JvmStatic
    fun text(value: Any?): String {
        val s = value?.toString().orEmpty()
        return "len=${s.length}"
    }

    /** SQL 语句：仅保留模板（剔除单引号内的参数值）。 */
    @JvmStatic
    fun sql(statement: String?): String =
        statement?.replace(Regex("'[^']*'"), "'?'") ?: "<null>"
}
