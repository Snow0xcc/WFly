package io.github.lovkem1.okk.core.hooks

import android.text.Spanned
import android.text.style.ReplacementSpan
import android.view.View
import android.widget.TextView
import io.github.lovkem1.okk.core.xposed.XposedBridge

/**
 * 系统撤回提示的装饰清理（共享给头衔 / 实名尾字 / 聊天增强绑定入口）。
 *
 * 撤回提示复用原消息行时，旧消息的徽章 span、实名尾注、以及各 Hook 的 post 延迟任务
 * 会把装饰画到撤回提示上；同时以 sender 为 key 的绑定缓存会把旧装饰状态带回来。
 * 这里统一判定与清理，最终只保留微信原有的撤回提示文本。
 */
object RevokeNoticeDecoration {
    private const val RECALL_TYPE = 10000
    private val TAG_ROLE = 0x7E0A0002
    private val TAG_SENDER_TITLE = 0x7E0A0003
    private val TAG_SENDER_REALNAME = 0x7E000001
    private val TAG_BIND_RETRY = 0x7E000002

    private val badgePrefixes = listOf("群主", "管理员", "成员")

    fun isRevokeNotice(message: Any): Boolean {
        val type = (MessageStorageBridge.getField(message, "field_type") as? Number)?.toInt()
            ?: (MessageStorageBridge.getField(message, "type") as? Number)?.toInt()
            ?: 0
        val content = (MessageStorageBridge.getField(message, "field_content") as? String)
            ?: (MessageStorageBridge.getField(message, "content") as? String)
            ?: ""
        return type == RECALL_TYPE || isRevokeNoticeText(content)
    }

    fun isRevokeNoticeText(text: CharSequence?): Boolean {
        val t = text?.toString().orEmpty()
        if (t.isBlank() || t.length > 120) return false
        return t.contains("撤回了一条消息") || t.contains("撤回一条消息") ||
            t.contains("recalled a message", ignoreCase = true) ||
            AntiRevokeLogic.looksLikeRevoke(t)
    }

    /** 清理一行撤回提示上的全部模块装饰与缓存绑定。 */
    fun clear(holder: Any, itemView: View) {
        val nickname = MessageBindingIdentity.nicknameView(holder, itemView)
        if (nickname != null) {
            clearTextView(nickname)
            MemberTitleHook.forget(nickname)
            RealNameTailHook.forget(nickname)
        } else {
            collectTextViews(itemView).forEach {
                clearTextView(it)
                MemberTitleHook.forget(it)
                RealNameTailHook.forget(it)
            }
        }
    }

    /** 清掉 TextView 上的徽章/尾注 span 与装饰 tag，只留下微信原文本。 */
    fun clearTextView(tv: TextView) {
        val text = tv.text ?: return
        val spanned = text as? Spanned
        val hasBadge = spanned?.getSpans(0, text.length, ReplacementSpan::class.java)
            ?.isNotEmpty() == true
        val plain = text.toString()
        val notice = isRevokeNoticeText(plain)
        if (!hasBadge && !notice && !plain.contains(" (")) return

        tv.setTag(TAG_ROLE, null)
        tv.setTag(TAG_SENDER_TITLE, null)
        tv.setTag(TAG_SENDER_REALNAME, null)
        tv.setTag(TAG_BIND_RETRY, null)

        var cleaned = plain
        for (p in badgePrefixes) {
            if (cleaned.startsWith(p)) {
                cleaned = cleaned.removePrefix(p).removePrefix("\u2009").removePrefix(" ")
                break
            }
        }
        val annot = cleaned.lastIndexOf(" (")
        if (annot >= 0 && cleaned.endsWith(")")) {
            cleaned = cleaned.substring(0, annot)
        }
        if (cleaned != plain) {
            runCatching { tv.setText(cleaned) }
                .onFailure { runCatching { XposedBridge.log("[OKK-RevokeDecor] clear fail: ${it.message}") } }
        }
    }

    /** 供 post 延迟任务在执行时复核：TextView 现在是否已变成撤回提示。 */
    fun guardPost(tv: TextView): Boolean {
        if (!isRevokeNoticeText(tv.text)) return false
        clearTextView(tv)
        return true
    }

    private fun collectTextViews(view: View, out: MutableList<TextView> = ArrayList()): List<TextView> {
        if (view is TextView) out += view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) collectTextViews(view.getChildAt(i), out)
        }
        return out
    }
}
