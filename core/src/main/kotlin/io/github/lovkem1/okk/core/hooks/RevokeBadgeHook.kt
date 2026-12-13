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
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import io.github.lovkem1.okk.core.R

/**
 * 防撤回「已撤回」胶囊标签（RT WeChat 样式移植）。
 *
 * RT 的做法：源头拦截撤回 → msgSvrId 记入集合 → 消息行 bind 时在气泡旁
 * 用自定义 Drawable(e53) 画橙色圆角胶囊（10sp，文字 0xFFF2B85A / 描边 0xFF9A5A00）。
 *
 * OKK 移植要点（v2 修复位置）：
 * - 标签绝对定位到「气泡右侧外缘、垂直居中」，与 RT 一致；
 * - 不再依赖 LayoutParams.gravity（微信消息行是 RelativeLayout，用 FrameLayout
 *   Params 会让 gravity 失效、标签跑到屏幕左上角）；
 * - 找不到气泡的系统提示行（如「XX撤回了一条消息」）不贴标签。
 */
object RevokeBadgeHook {
    private const val TAG = "OKK-RevokeBadge"

    // RT e53 配色
    private const val LABEL_TEXT = "已撤回"
    // 醒目增强：RT 原图是亮橙字 + 深橙描边 + 淡橙底；这里加深底色与描边、加大字号
    private const val BADGE_TEXT_COLOR = 0xFFFFFFFF.toInt()          // 白字（对比更强）
    private const val BADGE_STROKE_COLOR = 0xFFFF8F00.toInt()        // 亮橙描边 1.5dp
    private const val BADGE_FILL_COLOR = 0xFFF57C00.toInt()          // 实心橙底（醒目）
    private const val BADGE_TEXT_SIZE_SP = 13f

    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val firstHitLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private val tagOverlay = R.id.abc_tag_revoke_badge_overlay

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { ModuleLog.i(msg) }
    }

    fun isEnabled(): Boolean = AppFeatureConfig.load().revokeBadge

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        xlog("installed enabled=${isEnabled()}")
    }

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
        if (!RevokeBadgeRegistry.contains(msgId, msgSvrId, newMsgId)) {
            removeBadge(itemView)
            return
        }
        if (firstHitLogged.compareAndSet(false, true)) {
            xlog("badge hit msgId=$msgId svr=$msgSvrId new=$newMsgId isSend=$isSend")
        }
        showBadge(itemView, isSend)
    }

    private fun removeBadge(itemView: View) {
        val overlay = itemView.getTag(tagOverlay) as? View ?: return
        overlay.visibility = View.GONE
    }

    /** 递归找气泡 View：ChatEnhanceHook 给气泡打了 abc_tag_bubble_is_send */
    private fun findBubble(root: View): View? {
        if (root.getTag(R.id.abc_tag_bubble_is_send) != null) return root
        if (root !is ViewGroup) return null
        for (i in 0 until root.childCount) {
            val found = findBubble(root.getChildAt(i))
            if (found != null) return found
        }
        return null
    }

    /** 根据 itemView 实际类型生成 MATCH_PARENT 参数（避免类型不匹配 gravity 失效） */
    private fun matchParentParams(view: View): ViewGroup.LayoutParams = when (view) {
        is RelativeLayout -> RelativeLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        is FrameLayout -> FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        is LinearLayout -> LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        else -> ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun showBadge(itemView: View, isSend: Boolean) {
        val bubble = findBubble(itemView)
        if (bubble == null) {
            // 系统提示行等没有气泡，不贴标签
            removeBadge(itemView)
            if (firstHitLogged.compareAndSet(false, true)) {
                xlog("badge skipped: no bubble in row")
            }
            return
        }
        val parent = itemView as? ViewGroup ?: run { removeBadge(itemView); return }

        var overlay = itemView.getTag(tagOverlay) as? FrameLayout
        if (overlay == null || overlay.parent !== itemView) {
            overlay = FrameLayout(itemView.context).apply {
                isClickable = false
                isFocusable = false
                layoutParams = matchParentParams(itemView)
                addView(createLabelView(context), FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ))
            }
            parent.addView(overlay)
            itemView.setTag(tagOverlay, overlay)
        }
        overlay.visibility = View.VISIBLE
        val label = overlay.getChildAt(0)

        // 延迟到 layout 完成后按气泡实际坐标定位（bind 时 View 可能还没 measure）
        itemView.post {
            if (overlay.parent == null || bubble.parent == null) return@post
            val bl = IntArray(2); bubble.getLocationInWindow(bl)
            val il = IntArray(2); itemView.getLocationInWindow(il)
            val bubbleLeft = bl[0] - il[0]
            val bubbleTop = bl[1] - il[1]
            val left = bubbleLeft + bubble.width + dp(itemView, 4f)
            val top = bubbleTop + (bubble.height - label.height) / 2
            val lp = label.layoutParams as FrameLayout.LayoutParams
            lp.leftMargin = left.coerceAtLeast(0)
            lp.topMargin = top.coerceAtLeast(0)
            label.layoutParams = lp
        }
    }

    private fun createLabelView(ctx: android.content.Context): TextView = TextView(ctx).apply {
        text = LABEL_TEXT
        setTextColor(BADGE_TEXT_COLOR)
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, BADGE_TEXT_SIZE_SP)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 10f), dp(ctx, 4f), dp(ctx, 10f), dp(ctx, 4f))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 999f).toFloat()
            setColor(BADGE_FILL_COLOR)
            setStroke(dp(ctx, 2f), BADGE_STROKE_COLOR)
        }
    }

    private fun dp(view: View, value: Float): Int = dp(view.context, value)

    private fun dp(ctx: android.content.Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun trackedCount(): Int = RevokeBadgeRegistry.sizeForDebug()
}
