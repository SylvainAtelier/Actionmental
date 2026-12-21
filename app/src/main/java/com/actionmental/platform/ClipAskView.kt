package com.actionmental.platform

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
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
import com.actionmental.core.clip.ClipPolicy
import com.actionmental.core.translate.AskConversation
import com.actionmental.core.translate.AskRequest
import com.actionmental.core.translate.AskTurn
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.core.CorePlugin
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin

/**
 * The question-and-answer mode of the translation page: a conversation and a composer under it, or
 * the list of saved conversations in its place. Owns the turns; the panel runs the request and
 * reports back through [answer] / [fail], and keeps the history on disk.
 *
 * Who said what is told apart by position (questions right, answers full width), a role label and
 * the surface, never by colour alone. Answers render as Markdown.
 */
internal class ClipAskView(
    context: Context,
    initial: AskConversation?,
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
        /** A new exchange: remember it and write it to the history. */
        fun saved(conversation: AskConversation)
        /** Another conversation (or none) is open; remembered so a closed panel reopens on it. */
        fun switched(conversation: AskConversation?)
        /** Loads the saved conversations; the panel hands them to [showHistory]. */
        fun loadHistory()
        fun delete(id: Long)
        fun clearHistory()
        fun focus(field: EditText, focused: Boolean)
        /** Content grew; the page scrolls it into view. */
        fun changed()
    }

    private var conversationId: Long? = initial?.id
    private val turns = initial?.turns.orEmpty().toMutableList()
    /** The question waiting for its answer. */
    private var pending: String? = null
    private var error: String? = null
    val loading: Boolean get() = pending != null
    var inserting = false

    /** null while the conversation shows; the saved conversations while the history list does. */
    private var history: List<AskConversation>? = null
    val showingHistory: Boolean get() = history != null
    /** The first tap on "clear all" only arms it; the second, within a few seconds, clears. */
    private var clearArmedAt = 0L

    private val markwon = Markwon.builder(context)
        .usePlugin(StrikethroughPlugin.create())
        .usePlugin(TablePlugin.create(context))
        .usePlugin(object : AbstractMarkwonPlugin() {
            // Answers stay selectable; a link movement method would take over selection.
            override fun configure(registry: io.noties.markwon.MarkwonPlugin.Registry) {
                registry.require(CorePlugin::class.java) { it.hasExplicitMovementMethod(true) }
            }

            override fun configureTheme(builder: MarkwonTheme.Builder) {
                builder.codeBackgroundColor(palette.field)
                    .codeBlockBackgroundColor(palette.field)
                    .codeTextColor(palette.ink)
                    .linkColor(palette.accentInk)
                    .blockQuoteColor(palette.line)
                    .headingBreakHeight(0)
                    .thematicBreakColor(palette.line)
            }
        })
        .build()

    private val heading = TextView(context).apply {
        setTextColor(palette.mid)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val note = TextView(context).apply {
        setTextColor(palette.muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(context, 10), 0, dp(context, 8), 0)
    }

    private val restart: Button = textButton(tr("新对话")) {
        if (loading) host.cancel()
        pending = null
        error = null
        conversationId = null
        turns.clear()
        host.switched(null)
        render()
        input.requestFocus()
    }.apply { contentDescription = tr("开始新对话，当前对话保留在历史记录里") }

    private val clearAll: Button = textButton(tr("清空")) {
        val now = System.currentTimeMillis()
        if (now - clearArmedAt > CONFIRM_WINDOW_MS) {
            clearArmedAt = now
            render()
            view.postDelayed({ render() }, CONFIRM_WINDOW_MS + 50)
        } else {
            clearArmedAt = 0L
            host.clearHistory()
        }
    }

    private val messages = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val historyList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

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

    private val composer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 12) })
        addView(send, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 8) })
    }

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 48)
            addView(heading)
            addView(note, LinearLayout.LayoutParams(0, -2, 1f))
            addView(restart, LinearLayout.LayoutParams(-2, -2))
            addView(clearAll, LinearLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, -2))
        addView(messages, LinearLayout.LayoutParams(-1, -2))
        addView(historyList, LinearLayout.LayoutParams(-1, -2))
        addView(composer, LinearLayout.LayoutParams(-1, -2))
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
        val now = System.currentTimeMillis()
        val id = conversationId ?: now
        conversationId = id
        host.saved(AskConversation(id, turns.toList(), now))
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

    /** Opens the history list and asks the panel for its contents; again closes it. */
    fun toggleHistory() {
        if (showingHistory) closeHistory() else {
            history = emptyList()
            clearArmedAt = 0L
            render()
            host.loadHistory()
        }
    }

    fun closeHistory() {
        if (!showingHistory) return
        history = null
        render()
    }

    fun showHistory(conversations: List<AskConversation>) {
        if (!showingHistory) return
        history = conversations
        render()
    }

    private fun open(conversation: AskConversation) {
        if (loading) host.cancel()
        pending = null
        error = null
        conversationId = conversation.id
        turns.clear()
        turns += conversation.turns
        history = null
        host.switched(conversation)
        render()
    }

    fun render() {
        val context = messages.context
        val list = history
        heading.text = tr(if (list != null) "历史对话" else "对话")
        note.text = tr(if (list != null) "仅保存在本机，最多 30 个" else "自动保存到本机历史")
        messages.visibility = if (list == null) View.VISIBLE else View.GONE
        composer.visibility = messages.visibility
        historyList.visibility = if (list != null) View.VISIBLE else View.GONE
        restart.visibility = if (list == null && (turns.isNotEmpty() || pending != null)) View.VISIBLE else View.GONE
        clearAll.visibility = if (!list.isNullOrEmpty()) View.VISIBLE else View.GONE
        val armed = System.currentTimeMillis() - clearArmedAt <= CONFIRM_WINDOW_MS
        clearAll.text = tr(if (armed) "再点一次清空" else "清空")
        clearAll.setTextColor(if (armed) palette.error else palette.ink)
        clearAll.contentDescription = tr(if (armed) "再点一次清空全部历史对话" else "清空全部历史对话")
        if (list != null) renderHistory(context, list) else renderConversation(context)
        input.isEnabled = !inserting
        refreshSend()
        host.changed()
    }

    private fun renderConversation(context: Context) {
        messages.removeAllViews()
        if (turns.isEmpty() && pending == null) {
            messages.addView(placeholder(context, tr("向模型提问，回答可复制或输入到原输入框。")), LinearLayout.LayoutParams(-1, -2))
        }
        turns.forEachIndexed { index, turn ->
            messages.addView(if (turn.fromUser) question(context, turn.text) else answerView(context, turn.text, index == turns.lastIndex))
        }
        pending?.let { question ->
            messages.addView(question(context, question))
            messages.addView(status(context, tr("正在思考… · 可点「停止」取消"), palette.accentInk))
        }
        error?.let { messages.addView(status(context, it, palette.error)) }
    }

    private fun renderHistory(context: Context, list: List<AskConversation>) {
        historyList.removeAllViews()
        if (list.isEmpty()) {
            historyList.addView(placeholder(context, tr("还没有保存的对话")), LinearLayout.LayoutParams(-1, -2))
            return
        }
        val now = System.currentTimeMillis()
        list.forEach { conversation -> historyList.addView(historyRow(context, conversation, now)) }
    }

    /** Title, size and age; the open conversation carries an accent bar plus the word "current". */
    private fun historyRow(context: Context, conversation: AskConversation, now: Long) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(context, 56)
        val current = conversation.id == conversationId
        val radius = dp(context, 12).toFloat()
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(palette.ripple),
            GradientDrawable().apply {
                cornerRadius = radius
                setColor(if (current) ColorUtils.blendARGB(palette.surface, palette.accent, if (palette.dark) 0.2f else 0.1f) else palette.surface)
            },
            GradientDrawable().apply { cornerRadius = radius; setColor(android.graphics.Color.WHITE) },
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { open(conversation) }
        addView(View(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(context, 2).toFloat(); setColor(palette.accent) }
            visibility = if (current) View.VISIBLE else View.INVISIBLE
        }, LinearLayout.LayoutParams(dp(context, 3), dp(context, 32)).apply { marginEnd = dp(context, 11) })
        val rounds = conversation.turns.count { it.fromUser }
        val meta = listOfNotNull(
            tr("当前").takeIf { current },
            tr("%d 轮").format(rounds),
            tr(ClipPolicy.age(now, conversation.updatedAtMs)),
        ).joinToString(" · ")
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 8), 0, dp(context, 8))
            addView(TextView(context).apply {
                text = conversation.title
                setTextColor(palette.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                if (current) typeface = Typeface.DEFAULT_BOLD
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(TextView(context).apply {
                text = meta
                setTextColor(if (current) palette.accentInk else palette.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                isSingleLine = true
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(textButton(tr("删除")) { host.delete(conversation.id) }.apply {
            contentDescription = tr("删除对话") + " " + conversation.title
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(context, 8) })
        contentDescription = conversation.title + "，" + meta
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 4) }
    }

    private fun placeholder(context: Context, message: String) = TextView(context).apply {
        text = message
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

    /** Rendered as Markdown; copy and insert hand over the Markdown source. */
    private fun answerView(context: Context, text: String, latest: Boolean) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(role(context, tr("回答"), end = false), LinearLayout.LayoutParams(-1, -2))
        addView(TextView(context).apply {
            setTextColor(palette.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(0f, 1.4f)
            markwon.setMarkdown(this, text)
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

    private companion object {
        const val CONFIRM_WINDOW_MS = 4_000L
    }
}
