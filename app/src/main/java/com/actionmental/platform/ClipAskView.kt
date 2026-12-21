package com.actionmental.platform

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import com.actionmental.core.translate.AskRequest
import com.actionmental.core.translate.AskTurn

/**
 * The question-and-answer mode of the translation page: a conversation and a composer under it.
 * Owns the turns; the panel runs the request and reports back through [answer] / [fail].
 *
 * Who said what is told apart by position (questions right, answers full width), a role label and
 * the surface, never by colour alone.
 */
internal class ClipAskView(
    context: Context,
    initial: List<AskTurn>,
    private val palette: ClipTranslatePage.Colors,
    private val tr: (String) -> String,
    /** A quiet label-row button, as the page draws them. */
    private val textButton: (String, () -> Unit) -> Button,
    primaryButton: (String, () -> Unit) -> Button,
    private val host: Host,
) {
    interface Host {
        /** Starts the request for [question] after [history]; the panel answers via [answer] or [fail]. */
        fun send(history: List<AskTurn>, question: String)
        fun cancel()
        fun copy(text: String)
        fun insert(text: String)
        /** The conversation changed; it outlives the page so a closed panel does not lose it. */
        fun saved(turns: List<AskTurn>)
        fun focus(field: EditText, focused: Boolean)
        /** Content grew; the page scrolls it into view. */
        fun changed()
    }

    private val turns = initial.toMutableList()
    /** The question waiting for its answer. */
    private var pending: String? = null
    private var error: String? = null
    val loading: Boolean get() = pending != null
    var inserting = false

    private val messages = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val restart = textButton(tr("新对话")) {
        if (loading) host.cancel()
        pending = null
        error = null
        turns.clear()
        host.saved(turns.toList())
        render()
        input.requestFocus()
    }.apply { contentDescription = tr("清空对话，开始新对话") }

    private val inputId = View.generateViewId()
    val input = EditText(context).apply {
        id = inputId
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(palette.ink)
        setHintTextColor(palette.muted)
        hint = tr("输入问题，可连续追问")
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        setSaveEnabled(false)
        minLines = 2
        maxLines = 6
        gravity = Gravity.TOP or Gravity.START
        filters = arrayOf(android.text.InputFilter.LengthFilter(AskRequest.MAX_QUESTION))
        background = fieldBackground(context)
        setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        setOnFocusChangeListener { _, focused -> host.focus(this, focused) }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refreshSend()
        })
    }

    /** Send, or stop while waiting: one place for the one thing to do next. */
    val send: Button = primaryButton(tr("发送")) { if (loading) host.cancel() else submit() }

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 48)
            addView(TextView(context).apply {
                text = tr("对话")
                setTextColor(palette.mid)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                ViewCompat.setAccessibilityHeading(this, true)
            })
            addView(TextView(context).apply {
                text = tr("关闭面板不丢失 · 只在本机内存")
                setTextColor(palette.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(context, 10), 0, dp(context, 8), 0)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(restart, LinearLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, -2))
        addView(messages, LinearLayout.LayoutParams(-1, -2))
        addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 12) })
        addView(send, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 8) })
    }

    init {
        render()
    }

    /** True while the composer has focus: typed keys belong to it. */
    val editing: Boolean get() = input.hasFocus()

    fun submit() {
        val question = input.text.toString().trim()
        if (question.isEmpty() || loading || inserting) return
        pending = question
        error = null
        input.setText("")
        render()
        host.send(turns.toList(), question)
    }

    fun answer(text: String) {
        val question = pending ?: return
        pending = null
        turns += AskTurn(true, question)
        turns += AskTurn(false, text)
        host.saved(turns.toList())
        render()
    }

    /** The question goes back into the composer, so nothing typed is lost. */
    fun fail(message: String) {
        val question = pending
        pending = null
        error = message
        if (question != null && input.text.isBlank()) input.setText(question)
        render()
    }

    fun render() {
        val context = messages.context
        messages.removeAllViews()
        if (turns.isEmpty() && pending == null) {
            messages.addView(TextView(context).apply {
                text = tr("向模型提问，回答可复制或输入到原输入框。")
                setTextColor(palette.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(0f, 1.3f)
                gravity = Gravity.CENTER
                val pad = dp(context, 20)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 14).toFloat()
                    setStroke(dp(context, 1).coerceAtLeast(1), palette.line, dp(context, 5).toFloat(), dp(context, 4).toFloat())
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        turns.forEachIndexed { index, turn ->
            messages.addView(if (turn.fromUser) question(context, turn.text) else answerView(context, turn.text, index == turns.lastIndex))
        }
        pending?.let { question ->
            messages.addView(question(context, question))
            messages.addView(status(context, tr("正在思考… · 可点「停止」取消"), palette.accentInk))
        }
        error?.let { messages.addView(status(context, it, palette.error)) }
        restart.visibility = if (turns.isEmpty() && pending == null) View.GONE else View.VISIBLE
        input.isEnabled = !inserting
        refreshSend()
        host.changed()
    }

    private fun refreshSend() {
        send.text = tr(if (loading) "停止" else "发送")
        val enabled = !inserting && (loading || input.text.isNotBlank())
        send.isEnabled = enabled
        send.alpha = if (enabled) 1f else 0.38f
    }

    private fun role(context: Context, label: String, end: Boolean) = TextView(context).apply {
        text = label
        setTextColor(palette.muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = if (end) Gravity.END else Gravity.START
        setPadding(dp(context, 4), 0, dp(context, 4), dp(context, 4))
    }

    /** Right-aligned and capped at most of the width, so a question never reads as an answer. */
    private fun question(context: Context, text: String) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.END
        addView(role(context, tr("提问"), end = true), LinearLayout.LayoutParams(-1, -2))
        addView(object : TextView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = (MeasureSpec.getSize(widthMeasureSpec) * 0.85f).toInt()
                super.onMeasure(MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST), heightMeasureSpec)
            }
        }.apply {
            this.text = text
            setTextColor(palette.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(0f, 1.35f)
            setTextIsSelectable(true)
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 14).toFloat()
                setColor(palette.field)
                setStroke(dp(context, 1).coerceAtLeast(1), palette.line)
            }
        }, LinearLayout.LayoutParams(-2, -2))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 12) }
    }

    private fun answerView(context: Context, text: String, latest: Boolean) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(role(context, tr("回答"), end = false), LinearLayout.LayoutParams(-1, -2))
        addView(TextView(context).apply {
            this.text = text
            setTextColor(palette.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(0f, 1.4f)
            setTextIsSelectable(true)
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 14).toFloat()
                setColor(ColorUtils.blendARGB(palette.surface, palette.accent, if (palette.dark) 0.16f else 0.08f))
                setStroke(dp(context, 1).coerceAtLeast(1),
                    ColorUtils.blendARGB(palette.line, palette.accent, if (latest) 0.7f else 0.35f))
            }
        }, LinearLayout.LayoutParams(-1, -2))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(textButton(tr("复制")) { host.copy(text) }.apply {
                iconLabel(com.actionmental.R.drawable.ic_panel_copy, tr("复制"), palette.ink)
                contentDescription = tr("复制这条回答")
            }, LinearLayout.LayoutParams(-2, -2))
            addView(textButton(tr("输入")) { host.insert(text) }.apply {
                iconLabel(com.actionmental.R.drawable.ic_panel_insert, tr("输入"), palette.ink)
                contentDescription = tr("把这条回答输入到原输入框")
                isEnabled = !inserting
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(context, 8) })
        }, LinearLayout.LayoutParams(-1, -2))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 8) }
    }

    /** A tone bar plus words, the same status idiom as the translation result. */
    private fun status(context: Context, message: String, tone: Int) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        addView(View(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(context, 2).toFloat(); setColor(tone) }
        }, LinearLayout.LayoutParams(dp(context, 3), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(context, 10) })
        addView(TextView(context).apply {
            text = message
            setTextColor(tone)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.3f)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 12) }
    }

    private fun fieldBackground(context: Context) = android.graphics.drawable.StateListDrawable().apply {
        fun face(stroke: Int, width: Int) = GradientDrawable().apply {
            cornerRadius = dp(context, 14).toFloat()
            setColor(palette.field)
            setStroke(width, stroke)
        }
        val hair = dp(context, 1).coerceAtLeast(1)
        addState(intArrayOf(android.R.attr.state_focused), face(palette.accent, hair * 2))
        addState(intArrayOf(), face(palette.line, hair))
    }

    private fun dp(context: Context, value: Int) = (context.resources.displayMetrics.density * value).toInt()
}
