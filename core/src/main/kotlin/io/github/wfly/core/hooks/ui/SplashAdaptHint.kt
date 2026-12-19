package io.github.wfly.core.hooks.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.animation.AnimationSet
import android.view.animation.ScaleAnimation
import android.view.animation.TranslateAnimation
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.wfly.core.xposed.XposedBridge
import java.lang.ref.WeakReference

/**
 * 地球启动页上的「功能适配中」提示。
 *
 * 需求：刚进启动页就要出现、要醒目、**不是弹窗**（不影响触摸）、进主界面立刻消失。
 * 做法：往 LauncherUI 的 decorView 里贴一层不可点击的浮层（胶囊 + 呼吸动画），
 * 轮询到首页底栏真正显示后淡出移除；另有超时兜底，避免异常时残留。
 */
object SplashAdaptHint {

    private const val TAG = "WFly-SplashHint"
    private const val TAG_VIEW = "wfly_splash_adapt_hint"
    private const val POLL_MS = 160L
    private const val MAX_LIFE_MS = 25_000L

    private val handler = Handler(Looper.getMainLooper())
    private var hostRef: WeakReference<Activity>? = null
    private var viewRef: WeakReference<View>? = null
    private var startedAt = 0L
    private var dismissed = false

    private val poller = object : Runnable {
        override fun run() {
            val act = hostRef?.get()
            if (act == null || act.isFinishing || dismissed) {
                dismissNow()
                return
            }
            if (homeReady(act) || System.currentTimeMillis() - startedAt > MAX_LIFE_MS) {
                dismissNow()
                return
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    /** 每次 LauncherUI 显示时调用；同一 Activity 只贴一次，重复调用无副作用 */
    fun maybeShow(activity: Activity) {
        if (!io.github.wfly.core.compat.FeatureSuspend.SPLASH_HINT_ENABLED) return
        if (!activity.javaClass.name.contains("LauncherUI")) return
        // 没有暂不适配的功能就不打扰用户
        if (io.github.wfly.core.compat.FeatureSuspend.KEYS.isEmpty()) return
        if (hostRef?.get() === activity && viewRef?.get() != null && !dismissed) return
        dismissNow()
        runCatching {
            val decor = activity.window?.decorView as? ViewGroup ?: return
            val density = activity.resources.displayMetrics.density
            fun dp(v: Int) = (v * density + 0.5f).toInt()

            val pill = LinearLayout(activity).apply {
                tag = TAG_VIEW
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(22), dp(12), dp(22), dp(12))
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = GradientDrawable().apply {
                    cornerRadius = dp(26).toFloat()
                    setColor(Color.parseColor("#E607C160"))   // 微信绿，高不透明
                    setStroke(dp(1), Color.parseColor("#66FFFFFF"))
                }
                if (android.os.Build.VERSION.SDK_INT >= 21) elevation = dp(12).toFloat()
                addView(TextView(activity).apply {
                    text = io.github.wfly.core.compat.FeatureSuspend.LOADING_HINT
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTextColor(Color.WHITE)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    letterSpacing = 0.08f
                    isClickable = false
                })
            }

            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(140) }
            decor.addView(pill, lp)

            // 呼吸 + 上浮，足够醒目但不遮挡中间的地球
            val pulse = AnimationSet(true).apply {
                interpolator = AccelerateDecelerateInterpolator()
                addAnimation(ScaleAnimation(0.96f, 1.04f, 0.96f, 1.04f,
                        Animation.RELATIVE_TO_SELF, 0.5f, Animation.RELATIVE_TO_SELF, 0.5f).apply {
                    duration = 900
                    repeatMode = Animation.REVERSE
                    repeatCount = Animation.INFINITE
                })
                addAnimation(AlphaAnimation(0f, 1f).apply { duration = 260 })
                addAnimation(TranslateAnimation(0f, 0f, dp(24).toFloat(), 0f).apply { duration = 260 })
            }
            pill.startAnimation(pulse)

            hostRef = WeakReference(activity)
            viewRef = WeakReference(pill)
            startedAt = System.currentTimeMillis()
            dismissed = false
            handler.removeCallbacks(poller)
            handler.postDelayed(poller, POLL_MS)
            xlog("shown on ${activity.javaClass.simpleName}")
        }.onFailure { xlog("show fail: ${it.javaClass.simpleName}/${it.message}") }
    }

    /** 首页真正可用（底栏已显示）即视为进入完成 */
    private fun homeReady(activity: Activity): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        val found = arrayOfNulls<Boolean>(1)
        fun visit(v: View, depth: Int) {
            if (found[0] == true || depth > 18 || v !is ViewGroup) return
            val n = v.childCount.coerceAtMost(80)
            for (i in 0 until n) {
                val c = v.getChildAt(i)
                val name = c.javaClass.simpleName
                if (name.contains("LauncherUIBottomTabView") && c.isShown && c.height > 0) {
                    found[0] = true
                    return
                }
                visit(c, depth + 1)
            }
        }
        visit(decor, 0)
        return found[0] == true
    }

    fun dismissNow() {
        handler.removeCallbacks(poller)
        dismissed = true
        val v = viewRef?.get()
        viewRef = null
        if (v != null) {
            runCatching {
                val fade = AlphaAnimation(1f, 0f).apply { duration = 180 }
                fade.setAnimationListener(object : Animation.AnimationListener {
                    override fun onAnimationEnd(a: Animation?) {
                        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
                    }
                    override fun onAnimationStart(a: Animation?) {}
                    override fun onAnimationRepeat(a: Animation?) {}
                })
                v.startAnimation(fade)
            }.onFailure {
                runCatching { (v.parent as? ViewGroup)?.removeView(v) }
            }
        }
        hostRef = null
    }

    private fun xlog(msg: String) {
        runCatching { XposedBridge.log("[$TAG] $msg") }
    }
}
