package com.actionmental.platform

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ImageSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.widget.TextViewCompat

/**
 * Page actions in one row when every label fits at its natural width; otherwise the last (primary)
 * action takes a full-width row of its own below the rest, in the thumb zone. Labels are never
 * squeezed into a second line. Unbounded (wrap_content) rows keep their natural widths.
 */
internal class ActionRow(context: Context, private val gap: Int) : ViewGroup(context) {
    private var split = false

    private val shown get() = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val children = shown
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        children.forEach { it.measure(unspecified, unspecified) }
        val natural = children.sumOf { it.measuredWidth } + gap * (children.size - 1).coerceAtLeast(0)
        val rowHeight = children.maxOfOrNull { it.measuredHeight } ?: 0
        val mode = MeasureSpec.getMode(widthMeasureSpec)
        val available = MeasureSpec.getSize(widthMeasureSpec)
        if (children.isEmpty()) { setMeasuredDimension(if (mode == MeasureSpec.EXACTLY) available else 0, 0); return }
        split = children.size > 1 && mode != MeasureSpec.UNSPECIFIED && natural > available
        val width = when {
            split || mode == MeasureSpec.EXACTLY -> available
            else -> natural
        }
        fun exact(view: View, w: Int) = view.measure(MeasureSpec.makeMeasureSpec(w.coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY))
        if (split) {
            val rest = children.dropLast(1)
            val each = (width - gap * (rest.size - 1)) / rest.size
            rest.forEach { exact(it, each) }
            exact(children.last(), width)
            setMeasuredDimension(width, rowHeight * 2 + gap)
        } else {
            // Spare width goes out in proportion to each label, so the primary keeps its larger share.
            val spare = width - natural
            val total = children.sumOf { it.measuredWidth }.coerceAtLeast(1)
            children.forEach { exact(it, it.measuredWidth + spare * it.measuredWidth / total) }
            setMeasuredDimension(width, rowHeight)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val children = shown
        if (children.isEmpty()) return
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val width = r - l
        fun place(view: View, x: Int, y: Int) {
            val left = if (rtl) width - x - view.measuredWidth else x
            view.layout(left, y, left + view.measuredWidth, y + view.measuredHeight)
        }
        val row = if (split) children.dropLast(1) else children
        var x = 0
        row.forEach { place(it, x, 0); x += it.measuredWidth + gap }
        if (split) place(children.last(), 0, row.first().measuredHeight + gap)
    }
}

/** One line, shrinking to 12sp before it would ever spill out of the button. */
internal fun Button.singleLineLabel() {
    isSingleLine = true
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
    TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 12, 14, 1, TypedValue.COMPLEX_UNIT_SP)
}

/**
 * The label with a line icon beside it, inline so it stays centred with the text in any width.
 * [trailing] puts the icon after the label, as for a dropdown chevron.
 */
internal fun TextView.iconLabel(@DrawableRes icon: Int, label: String, tint: Int, trailing: Boolean = false) {
    val drawable = context.getDrawable(icon)?.mutate()
    if (drawable == null) { text = label; return }
    val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 18f, resources.displayMetrics).toInt()
    drawable.setBounds(0, 0, size, size)
    drawable.setTint(tint)
    val span = ImageSpan(drawable, ImageSpan.ALIGN_CENTER)
    text = SpannableStringBuilder().apply {
        if (trailing) {
            append(label).append("  ")
            setSpan(span, length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            append("  ").append(label)
            setSpan(span, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    contentDescription = label
}
