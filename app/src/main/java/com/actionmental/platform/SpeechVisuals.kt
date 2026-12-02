package com.actionmental.platform

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import androidx.core.graphics.ColorUtils

private fun View.dp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

/**
 * The microphone itself is the main control. Every look is told by shape as well as colour: a filled
 * disc with a square stop glyph while recording (with a halo that follows the voice), a ring while
 * working (filling with the upload share when it is known, turning otherwise), a check when done,
 * "!" on failure.
 */
internal class SpeechOrb(context: Context, private val colors: ClipTranslatePage.Colors) : View(context) {
    enum class Look { MIC, RECORDING, WORKING, DONE, FAILED }

    var core = dp(112f)
    var look = Look.MIC
    /** Voice level, 0..1, while recording. */
    var level = 0f
    /** Spinner angle while the share of work done is unknown. */
    var angle = 0f
    /** Share of work done while it is measurable; null turns the ring instead. */
    var progress: Float? = null
    var tappable = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val oval = RectF()
    private val mic = context.getDrawable(com.actionmental.R.drawable.ic_speech_microphone)?.mutate()
    private val onAccent = if (ColorUtils.calculateLuminance(colors.accent) > 0.179) Color.BLACK else Color.WHITE

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (core * 1.5f).toInt()
        setMeasuredDimension(size, size)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Button::class.java.name
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = core / 2f
        val room = width / 2f - radius
        paint.style = Paint.Style.FILL
        if (look == Look.RECORDING) {
            paint.color = ColorUtils.setAlphaComponent(colors.accent, 0x24)
            canvas.drawCircle(cx, cy, radius + room * level, paint)
            paint.color = ColorUtils.setAlphaComponent(colors.accent, 0x38)
            canvas.drawCircle(cx, cy, radius + room * level * 0.55f, paint)
        }
        val share = progress
        if (look == Look.WORKING) {
            val stroke = dp(4f)
            val ring = radius + stroke * 2
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = colors.line
            canvas.drawCircle(cx, cy, ring, paint)
            paint.color = colors.accent
            oval.set(cx - ring, cy - ring, cx + ring, cy + ring)
            when {
                share != null -> canvas.drawArc(oval, -90f, 360f * share.coerceIn(0f, 1f), false, paint)
                // Reduced motion: a still, nearly closed arc still reads as "in progress".
                !ValueAnimator.areAnimatorsEnabled() -> canvas.drawArc(oval, -90f, 300f, false, paint)
                else -> canvas.drawArc(oval, angle - 90f, 100f, false, paint)
            }
        }
        val filled = look == Look.RECORDING
        paint.style = Paint.Style.FILL
        paint.color = if (filled) colors.accent else colors.surface
        canvas.drawCircle(cx, cy, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2f)
        paint.color = if (filled) colors.accent else if (isEnabled) colors.accentInk else colors.line
        canvas.drawCircle(cx, cy, radius - dp(1f), paint)
        paint.style = Paint.Style.FILL
        when {
            filled -> {
                val half = core * 0.13f
                paint.color = onAccent
                oval.set(cx - half, cy - half, cx + half, cy + half)
                canvas.drawRoundRect(oval, dp(6f), dp(6f), paint)
            }
            look == Look.WORKING && share != null -> glyph(canvas, "${(share * 100).toInt().coerceIn(0, 100)}%", colors.ink, cx, cy, 0.24f)
            look == Look.DONE -> glyph(canvas, "✓", colors.ink, cx, cy, 0.36f)
            look == Look.FAILED -> glyph(canvas, "!", colors.error, cx, cy, 0.36f)
            mic != null -> {
                val half = (core * 0.2f).toInt()
                mic.setTint(if (isEnabled) colors.ink else colors.muted)
                mic.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
                mic.draw(canvas)
            }
        }
    }

    private fun glyph(canvas: Canvas, value: String, color: Int, cx: Float, cy: Float, scale: Float) {
        text.color = color
        text.textSize = core * scale
        canvas.drawText(value, cx, cy - (text.descent() + text.ascent()) / 2, text)
    }
}

/** A rolling level history; a flat line at rest reads as "not listening". */
internal class SpeechWave(context: Context, private val colors: ClipTranslatePage.Colors) : View(context) {
    private val values = FloatArray(32)
    private var head = 0
    var active = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun push(value: Float) {
        values[head % values.size] = value
        head++
    }

    fun clear() {
        values.fill(0f)
        head = 0
    }

    override fun onDraw(canvas: Canvas) {
        val gap = dp(3f)
        val bar = (width - gap * (values.size - 1)) / values.size
        val min = dp(3f)
        paint.color = if (active) colors.accent else colors.line
        for (i in values.indices) {
            val value = if (active) values[(head + i) % values.size] else 0f
            val h = (height * value).coerceAtLeast(min)
            val x = i * (bar + gap)
            rect.set(x, (height - h) / 2, x + bar, (height + h) / 2)
            canvas.drawRoundRect(rect, bar / 2, bar / 2, paint)
        }
    }
}
