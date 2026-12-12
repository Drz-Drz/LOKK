package io.github.lovkem1.okk.core.hooks

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.github.lovkem1.okk.core.R
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 防撤回「已撤回」胶囊标签（RT WeChat 样式移植）。
 *
 * RT 的做法：源头拦截撤回后把 msgSvrId 记入集合，消息行 bind 时在气泡旁
 * 贴一个自定义 Drawable(e53) 画的橙色圆角胶囊（10sp，文字 0xFFF2B85A /
 * 描边 0xFF9A5A00）。
 *
 * OKK 移植：不改微信原布局树结构，只在 itemView 上叠加一个 FrameLayout
 * 承载 TextView 胶囊（Overlay），bind 时按 msgSvrId/msgId/newMsgId 查
 * [RevokeBadgeRegistry]，命中即显示，否则移除。避免触碰微信气泡本身，
 * 与气泡皮肤/头衔/实名等功能互不干扰。
 */
object RevokeBadgeHook {
    private const val TAG = "OKK-RevokeBadge"

    // RT e53 配色
    private const val LABEL_TEXT = "已撤回"
    private const val BADGE_TEXT_COLOR = 0xFFF2B85A.toInt()
    private const val BADGE_STROKE_COLOR = 0xFF9A5A00.toInt()
    private const val BADGE_FILL_COLOR = 0x33FFF2B8.toInt() // 淡橙底，轻微
    private const val BADGE_TEXT_SIZE_SP = 10f

    private val installed = AtomicBoolean(false)
    private val firstBoundLogged = AtomicBoolean(false)
    private val firstHitLogged = AtomicBoolean(false)
    private val tagOverlay = R.id.abc_tag_revoke_badge_overlay

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { ModuleLog.i(msg) }
    }

    fun isEnabled(): Boolean =
        AppFeatureConfig.load().revokeBadge

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        xlog("installed enabled=${isEnabled()}")
    }

    /**
     * 由 ChatEnhanceHook 在消息行 bind 时调用。
     * @param msgId 本地消息 id  @param msgSvrId 服务器 id  @param newMsgId 新消息 id
     * @param isSend 是否自己发出
     */
    fun onMessageBound(
        holder: Any,
        itemView: View,
        message: Any,
        msgId: Long,
        msgSvrId: Long,
        newMsgId: Long,
        isSend: Boolean
    ) {
        if (!isEnabled()) {
            removeBadge(itemView)
            return
        }
        val hit = RevokeBadgeRegistry.contains(msgId, msgSvrId, newMsgId)
        if (!hit) {
            removeBadge(itemView)
            return
        }
        if (firstHitLogged.compareAndSet(false, true)) {
            xlog("badge hit msgId=$msgId svr=$msgSvrId new=$newMsgId isSend=$isSend")
        }
        showBadge(itemView, isSend)
    }

    private fun removeBadge(itemView: View) {
        val overlay = itemView.getTag(tagOverlay) as? FrameLayout ?: return
        overlay.visibility = View.GONE
    }

    private fun showBadge(itemView: View, isSend: Boolean) {
        var overlay = itemView.getTag(tagOverlay) as? FrameLayout
        if (overlay == null || overlay.parent !== itemView) {
            overlay = createOverlay(itemView)
            itemView.setTag(tagOverlay, overlay)
        }
        overlay.visibility = View.VISIBLE
        // 贴在消息行右侧、垂直居中；isSend 时略靠左避免挡住头像区
        val lp = overlay.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        lp.rightMargin = dp(itemView.context, if (isSend) 6f else 4f)
        overlay.layoutParams = lp
    }

    private fun createOverlay(itemView: View): FrameLayout {
        val ctx = itemView.context
        val overlay = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = false
            isFocusable = false
        }
        val tv = TextView(ctx).apply {
            text = LABEL_TEXT
            setTextColor(BADGE_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, BADGE_TEXT_SIZE_SP)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 7f), dp(ctx, 2f), dp(ctx, 7f), dp(ctx, 2f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 999f).toFloat()
                setColor(BADGE_FILL_COLOR)
                setStroke(dp(ctx, 1f), BADGE_STROKE_COLOR)
            }
        }
        overlay.addView(tv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER })
        // itemView 本身必须是能叠加子 View 的容器（微信消息行通常是 RelativeLayout/FrameLayout）
        (itemView as? ViewGroup)?.addView(overlay)
        return overlay
    }

    private fun dp(view: View, value: Float): Int =
        dp(view.context, value)

    private fun dp(ctx: android.content.Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** 仅供诊断：当前记录的被撤回消息数 */
    fun trackedCount(): Int = RevokeBadgeRegistry.sizeForDebug()
}
