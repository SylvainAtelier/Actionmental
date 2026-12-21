package com.actionmental.platform

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import com.actionmental.R
import com.actionmental.ui.theme.AmColors

/**
 * 剪贴板按钮旁滑出的一条提示：「已拦截 X 读取剪贴板 ›」。点它看记录，4 秒后自己收回按钮的角标里。
 *
 * 单独一个不可聚焦的窗口，贴着按钮、朝屏幕中间展开；窗口之外的触摸照常落到底下的应用。
 * 不给「允许」之类的按钮：被拦下的多是应用切到前台时的嗅探，不是用户要粘贴，一次误触就把内容交出去了。
 */
internal class ClipGuardNotice(
    private val context: Context,
    private val wm: WindowManager,
    private val onOpen: () -> Unit,
) {
    private var view: View? = null
    private val hide = Runnable { dismiss() }

    /**
     * @param onRight 按钮贴在右侧：提示从按钮左边往左展开
     * @param edgeOffset 提示靠按钮那一侧离屏幕边缘的距离
     * @param centerY 按钮中心的纵坐标
     * @param room 留给提示的最大宽度
     */
    fun show(colors: AmColors, icon: Drawable?, text: String, onRight: Boolean, edgeOffset: Int, centerY: Int, room: Int) {
        dismissNow()
        val height = dp(40f)
        val pill = GradientDrawable().apply {
            cornerRadius = height / 2f
            setColor(colors.surface.toArgb())
            setStroke(dp(1f), colors.line.toArgb())
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = height
            setPadding(dp(10f), 0, dp(12f), 0)
            background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(colors.accent.toArgb(), 0x30)), pill, null)
            elevation = dp(6f).toFloat()
            isClickable = true
            contentDescription = text
            setOnClickListener {
                dismiss()
                onOpen()
            }
        }
        // 盾形标记：不靠颜色单独表意，图标和文字一起说「拦下了」
        root.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_clip_guard)
            imageTintList = ColorStateList.valueOf(colors.accent.toArgb())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(16f), dp(16f)).apply { marginEnd = dp(6f) })
        if (icon != null) {
            root.addView(ImageView(context).apply {
                setImageDrawable(icon)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { marginEnd = dp(8f) })
        }
        root.addView(TextView(context).apply {
            this.text = text
            setTextColor(colors.ink.toArgb())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            // 图标、箭头与内边距固定占这么宽，剩下的给文字，长应用名从中间省略
            maxWidth = (room - dp(if (icon != null) 96f else 68f)).coerceAtLeast(dp(80f))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(TextView(context).apply {
            this.text = "›"
            setTextColor(colors.inkFaint.toArgb())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6f) })

        val window = dp(48f)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(room, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        val params = WindowManager.LayoutParams(
            root.measuredWidth.coerceAtMost(room),
            window,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or if (onRight) Gravity.END else Gravity.START
            x = edgeOffset
            y = centerY - window / 2
            windowAnimations = 0
            title = TAG
        }
        // 48dp 的窗口里垂直居中一条 40dp 的提示：触控区比看到的高一圈
        val frame = android.widget.FrameLayout(context).apply {
            addView(root, android.widget.FrameLayout.LayoutParams(params.width, height, Gravity.CENTER_VERTICAL))
        }
        wm.addView(frame, params)
        view = frame

        val shift = dp(12f).toFloat() * if (onRight) 1 else -1
        if (ValueAnimator.areAnimatorsEnabled()) {
            frame.alpha = 0f
            frame.translationX = shift
            frame.animate().alpha(1f).translationX(0f).setDuration(ENTER_MS).setInterpolator(DecelerateInterpolator()).start()
        }
        frame.postDelayed(hide, VISIBLE_MS)
    }

    /** 收起：比出现快，往按钮那边退回去。 */
    fun dismiss() {
        val current = view ?: return
        current.removeCallbacks(hide)
        if (!ValueAnimator.areAnimatorsEnabled()) return dismissNow()
        val toward = dp(12f).toFloat() * if ((current.layoutParams as WindowManager.LayoutParams).gravity and Gravity.END == Gravity.END) 1 else -1
        current.animate().alpha(0f).translationX(toward).setDuration(EXIT_MS).setInterpolator(AccelerateInterpolator())
            .withEndAction { if (view === current) dismissNow() }
            .start()
    }

    fun dismissNow() {
        val current = view ?: return
        view = null
        current.removeCallbacks(hide)
        current.animate().cancel()
        runCatching { wm.removeViewImmediate(current) }
    }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()

    private companion object {
        const val TAG = "Actionmental:clipguard"
        const val ENTER_MS = 220L
        const val EXIT_MS = 150L
        const val VISIBLE_MS = 4_000L
    }
}
