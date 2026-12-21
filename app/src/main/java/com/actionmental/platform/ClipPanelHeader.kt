package com.actionmental.platform

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils

/**
 * A pill that looks [visualDp] tall but takes a [TARGET_DP] touch target; negative vertical margins
 * keep the extra target out of the layout, so the header does not grow for it.
 */
internal fun headerPill(
    context: Context,
    @DrawableRes icon: Int,
    fill: Int,
    stroke: Int,
    ink: Int,
    ripple: Int,
    visualDp: Float,
    textSp: Float,
    onClick: () -> Unit,
): TextView = TextView(context).apply {
    val density = context.resources.displayMetrics.density
    fun px(dp: Float) = (dp * density).toInt()
    val inset = px((TARGET_DP - visualDp) / 2f)
    val radius = px(visualDp / 2f).toFloat()
    fun shape(color: Int, line: Int) = InsetDrawable(GradientDrawable().apply {
        cornerRadius = radius
        setColor(color)
        if (line != Color.TRANSPARENT) setStroke(px(1f).coerceAtLeast(1), line)
    }, 0, inset, 0, inset)
    background = RippleDrawable(ColorStateList.valueOf(ripple), shape(fill, stroke), shape(Color.WHITE, Color.TRANSPARENT))
    // After the background: an inset drawable reports its insets as padding.
    setPadding(px(10f), 0, px(12f), 0)
    gravity = Gravity.CENTER_VERTICAL
    minHeight = px(TARGET_DP)
    isSingleLine = true
    ellipsize = TextUtils.TruncateAt.END
    setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
    setTextColor(ink)
    context.getDrawable(icon)?.mutate()?.let { glyph ->
        val size = px(16f)
        glyph.setBounds(0, 0, size, size)
        glyph.setTint(ink)
        setCompoundDrawablesRelative(glyph, null, null, null)
        compoundDrawablePadding = px(6f)
    }
    setOnClickListener { onClick() }
    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(TARGET_DP)).apply {
        topMargin = -inset
        bottomMargin = -inset
    }
}

private const val TARGET_DP = 44f

/**
 * The clipboard-guard status beside the item count: hidden until something was blocked or the
 * guard cannot let pastes through. Shield icon and words carry the state; colour only reinforces it
 * (accent when guarding, the warning tone when degraded), so it reads without colour vision.
 */
internal class ClipGuardChip(
    context: Context,
    private val palette: ClipPalette,
    private val translate: (String) -> String,
    private val labelOf: (String) -> String,
    onOpen: () -> Unit,
) {
    private var warn: Boolean? = null

    val view: TextView = headerPill(context, com.actionmental.R.drawable.ic_panel_shield, Color.TRANSPARENT,
        Color.TRANSPARENT, palette.emphasis, palette.ripple, visualDp = 28f, textSp = 12f, onClick = onOpen).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun bind(state: ClipGuard.State) {
        val total = state.blocked.sumOf { it.count }
        val degraded = state.degraded
        if (!state.enabled || (total == 0 && !degraded)) {
            view.visibility = View.GONE
            return
        }
        view.visibility = View.VISIBLE
        val text = if (degraded) translate("拦截生效 · 暂不能放行粘贴") else {
            val apps = state.blocked.take(MAX_NAMES).joinToString(translate("、")) { labelOf(it.packageName) }
            val more = state.blocked.size - MAX_NAMES
            translate("已拦截 %d 次").format(total) + translate("：") + apps +
                if (more > 0) " " + translate("等 %d 个").format(more) else ""
        }
        view.text = "$text  ›"
        view.contentDescription = text + translate("，打开读取屏障设置")
        if (warn != degraded) {
            warn = degraded
            val ink = if (degraded) palette.error else palette.emphasis
            val tint = if (degraded) palette.error else palette.accent
            view.setTextColor(ink)
            view.compoundDrawablesRelative[0]?.setTint(ink)
            ((view.background as RippleDrawable).getDrawable(0) as InsetDrawable).drawable?.let { face ->
                (face as GradientDrawable).setColor(ColorUtils.blendARGB(palette.surface, tint, if (palette.dark) 0.22f else 0.12f))
            }
        }
    }

    private companion object {
        const val MAX_NAMES = 2
    }
}
