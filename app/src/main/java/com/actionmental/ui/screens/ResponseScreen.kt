package com.actionmental.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.actionmental.core.action.Action
import com.actionmental.platform.HttpReply
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.i18n.localize
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.material3.Text as RawText

/**
 * 结果页的外壳：窄屏是贴底的抽屉，≥600dp 是居中的卡片。点面板外面、按返回或 Esc 关闭。
 * 请求在窗口拿到焦点之后才发 —— `{{clipboard}}` 要到那时才读得到系统剪贴板。
 */
@Composable
fun ResponseScreen(
    request: Action.HttpRequest,
    preset: HttpReply?,
    fetch: suspend (String?) -> HttpReply,
    onClose: () -> Unit,
) {
    val c = amColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reply by remember { mutableStateOf(preset) }
    var loading by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val ready = !request.needsInput || input.isNotBlank()

    fun send() {
        if (!ready) return
        job?.cancel()
        job = scope.launch {
            loading = true
            reply = fetch(input.takeIf { request.needsInput })
            loading = false
        }
    }

    val focused = LocalWindowInfo.current.isWindowFocused
    var started by remember { mutableStateOf(preset != null || request.needsInput) }
    LaunchedEffect(focused) {
        if (focused && !started) {
            started = true
            send()
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) { detectTapGestures { onClose() } },
    ) {
        val wide = maxWidth >= 600.dp
        val shape = if (wide) RoundedCornerShape(AmShape.sheet)
        else RoundedCornerShape(topStart = AmShape.sheet, topEnd = AmShape.sheet)
        Box(if (wide) Modifier.fillMaxSize().safeDrawingPadding() else Modifier.fillMaxSize().statusBarsPadding()) {
            Column(
                Modifier
                    .align(if (wide) Alignment.Center else Alignment.BottomCenter)
                    .then(
                        if (wide) Modifier.widthIn(max = 720.dp).fillMaxWidth(0.92f).fillMaxHeight(0.88f)
                        else Modifier.fillMaxWidth().fillMaxHeight(0.88f),
                    )
                    .clip(shape)
                    .background(c.surface)
                    .border(1.dp, c.line, shape)
                    // 面板里的空白处不算「点外面」
                    .pointerInput(Unit) { detectTapGestures { } }
                    .then(if (wide) Modifier else Modifier.navigationBarsPadding())
                    .imePadding(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = AmSpace.s3, end = 4.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        RawText(
                            request.displayName,
                            style = AmType.cardTitle,
                            color = c.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                        when {
                            loading -> Text("正在请求…", style = AmType.secondary, color = c.inkMuted)
                            reply != null -> ResponseStatus(reply!!.result)
                        }
                    }
                    IconButton(onClick = ::send, enabled = ready && !loading) {
                        Icon(Icons.Filled.Refresh, localize("重新请求"), tint = c.inkMid)
                    }
                    val output = reply?.result?.output
                    IconButton(
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText(request.displayName, output))
                        },
                        enabled = output != null,
                    ) {
                        Icon(Icons.Filled.ContentCopy, localize("复制全部"), tint = if (output != null) c.inkMid else c.inkFaint)
                    }
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, localize("关闭"), tint = c.inkMid) }
                }

                if (request.needsInput) {
                    val focus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focus.requestFocus() }
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        singleLine = true,
                        textStyle = AmType.body.copy(color = c.ink),
                        placeholder = { Text("输入后按回车发送", style = AmType.body, color = c.inkFaint) },
                        trailingIcon = {
                            IconButton(onClick = ::send, enabled = ready && !loading) {
                                Icon(Icons.Filled.Search, localize("发送请求"), tint = c.inkMid)
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { send() }),
                        shape = RoundedCornerShape(AmShape.key + 2.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AmSpace.s3, vertical = AmSpace.s1)
                            .focusRequester(focus),
                    )
                }

                Box(Modifier.fillMaxWidth().weight(1f)) {
                    val shown = reply
                    when {
                        shown != null -> ResponseBody(
                            shown,
                            wide,
                            // 重新请求时旧结果留在原地淡下去，版面不跳
                            Modifier.fillMaxSize().alpha(if (loading) 0.4f else 1f),
                        )
                        loading -> CircularProgressIndicator(
                            Modifier.align(Alignment.Center).size(28.dp),
                            strokeWidth = 2.5.dp,
                            color = c.inkMid,
                        )
                        request.needsInput -> Text(
                            "输入内容后发出请求，结果显示在这里",
                            style = AmType.secondary,
                            color = c.inkMuted,
                            modifier = Modifier.align(Alignment.Center).padding(AmSpace.s3),
                        )
                    }
                }
            }
        }
    }
}
