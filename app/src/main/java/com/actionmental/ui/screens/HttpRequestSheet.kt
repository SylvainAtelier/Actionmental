package com.actionmental.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.actionmental.core.action.Action
import com.actionmental.core.http.HttpCall
import com.actionmental.platform.HttpBackend
import com.actionmental.platform.HttpReply
import com.actionmental.ui.ShortcutEditorViewModel
import com.actionmental.ui.components.AmChip
import com.actionmental.ui.components.AmLabel
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.components.SettingDetails
import com.actionmental.ui.components.SettingSwitch
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors
import kotlinx.coroutines.launch

/**
 * API 请求的配置。按做决定的顺序排：方法 → 网址 → 请求体 → 密钥，请求头这类少用的收在「高级」里。
 * 「测试请求」用的就是表单里此刻的内容（含还没保存的密钥），响应直接摆在旁边 —— 宽屏在右栏，窄屏在下面。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HttpRequestSheet(
    current: Action.HttpRequest?,
    vm: ShortcutEditorViewModel,
    onConfirm: (Action.HttpRequest) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = amColors
    val id = remember { current?.id ?: vm.newHttpId() }
    var method by remember { mutableStateOf(current?.method ?: Action.HttpRequest.Method.GET) }
    var url by remember { mutableStateOf(current?.url.orEmpty()) }
    var body by remember { mutableStateOf(current?.body.orEmpty()) }
    var headers by remember { mutableStateOf(current?.headers.orEmpty()) }
    var contentType by remember { mutableStateOf(current?.contentType ?: Action.HttpRequest.JSON) }
    var auth by remember { mutableStateOf(current?.auth ?: Action.HttpRequest.Auth.NONE) }
    var authName by remember { mutableStateOf(current?.authName.orEmpty()) }
    var title by remember { mutableStateOf(current?.title.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var showPage by remember { mutableStateOf(current?.showPage ?: false) }
    var timeout by remember { mutableStateOf((current?.timeoutSeconds ?: Action.HttpRequest.DEFAULT_TIMEOUT_SECONDS).toString()) }
    var testInput by remember { mutableStateOf("") }
    var response by remember { mutableStateOf<HttpReply?>(null) }
    val scope = rememberCoroutineScope()

    val request = Action.HttpRequest(
        id = id,
        url = url.trim(),
        method = method,
        headers = headers.trim(),
        body = body,
        contentType = contentType.trim(),
        auth = auth,
        authName = authName.trim(),
        title = title.trim(),
        showPage = showPage,
        timeoutSeconds = timeout.toIntOrNull()?.coerceIn(1, HttpBackend.MAX_TIMEOUT_SECONDS)
            ?: Action.HttpRequest.DEFAULT_TIMEOUT_SECONDS,
    )
    val problem = HttpCall.problem(request)
    val hasSavedKey = remember(id) { vm.httpHasKey(request) }
    val needsKey = auth != Action.HttpRequest.Auth.NONE && key.isEmpty() && !hasSavedKey
    val ready = problem == null && !needsKey

    InputSheet(
        title = "API 请求",
        subtitle = "按下快捷键时调用这个接口，2xx 算成功，响应显示在顶部提示或结果页里",
        confirmText = "设为 API 请求",
        confirmEnabled = ready,
        footnote = "API Key 只加密保存在本机，不进配置导出与备份",
        onConfirm = {
            if (key.isNotEmpty()) vm.saveHttpKey(request, key)
            onConfirm(request)
        },
        onDismiss = onDismiss,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 600.dp
            val form = @Composable { modifier: Modifier ->
                Column(modifier) {
                    AmLabel("方法 · METHOD")
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Action.HttpRequest.Method.entries.forEach {
                            AmChip(it.name, selected = it == method, onClick = { method = it; response = null })
                        }
                    }
                    Spacer(Modifier.height(AmSpace.s2))
                    LabeledField("网址 · URL", url, "https://api.example.com/hook", keyboard = KeyboardType.Uri) {
                        url = it
                        response = null
                    }
                    // 输入过才提示，不在空表单上先报错
                    if (url.isNotBlank() && problem != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(problem, style = AmType.data, color = c.accent)
                    }
                    if (method.hasBody) {
                        Spacer(Modifier.height(AmSpace.s2))
                        MultiLineField("请求体 · BODY", body, "{\"event\": \"synced\"}") { body = it }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "网址、请求头、请求体里可写 {{input}}（触发时输入）与 {{clipboard}}（当前剪贴板）",
                        style = AmType.data,
                        color = c.inkMuted,
                    )
                    Spacer(Modifier.height(AmSpace.s1))
                    SettingSwitch(
                        title = "在结果页显示响应",
                        description = if (request.needsInput) "含 {{input}} 的请求总是在结果页里输入并显示"
                        else "关闭时只在顶部提示里显示几行结论",
                        checked = request.opensPage,
                        enabled = !request.needsInput,
                        onCheckedChange = { showPage = it },
                    )

                    Spacer(Modifier.height(AmSpace.s3))
                    AmLabel("API KEY")
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Action.HttpRequest.Auth.entries.forEach {
                            AmChip(it.label, selected = it == auth, onClick = { auth = it })
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(auth.hint, style = AmType.data, color = c.inkMuted)
                    if (auth == Action.HttpRequest.Auth.HEADER || auth == Action.HttpRequest.Auth.QUERY) {
                        Spacer(Modifier.height(AmSpace.s2))
                        LabeledField(
                            if (auth == Action.HttpRequest.Auth.HEADER) "请求头名称" else "参数名称",
                            authName,
                            if (auth == Action.HttpRequest.Auth.HEADER) "X-API-Key" else "api_key",
                        ) { authName = it }
                    }
                    if (auth != Action.HttpRequest.Auth.NONE) {
                        Spacer(Modifier.height(AmSpace.s2))
                        PasswordField(
                            key,
                            if (hasSavedKey) "已保存 · 留空则沿用" else "只加密保存在本机",
                            enabled = true,
                            onDone = {},
                            label = "密钥",
                        ) { key = it }
                        if (url.trim().startsWith("http://", ignoreCase = true)) {
                            Spacer(Modifier.height(4.dp))
                            Text("当前是 http:// · 密钥会明文传输，只建议在家里的局域网里用", style = AmType.data, color = c.warn)
                        }
                    }

                    Spacer(Modifier.height(AmSpace.s2))
                    SettingDetails("请求头与内容类型") {
                        MultiLineField("请求头 · HEADERS", headers, "每行一条，如 Accept: application/json") { headers = it }
                        if (method.hasBody) {
                            LabeledField("内容类型 · CONTENT-TYPE", contentType, Action.HttpRequest.JSON) { contentType = it }
                        }
                        LabeledField(
                            "超时秒数",
                            timeout,
                            Action.HttpRequest.DEFAULT_TIMEOUT_SECONDS.toString(),
                            keyboard = KeyboardType.Number,
                        ) { value -> timeout = value.filter(Char::isDigit).take(3) }
                    }
                    LabeledField("名称 · 可选", title, "列表与提示里显示的名字，默认用主机名") { title = it }
                }
            }
            val tester = @Composable { modifier: Modifier ->
                Column(modifier) {
                    if (request.needsInput) {
                        LabeledField("测试输入", testInput, "代入 {{input}} 的内容") { testInput = it }
                        Spacer(Modifier.height(AmSpace.s1))
                    }
                    AmSecondaryButton(
                        if (testing) "正在请求…" else "测试请求",
                        onClick = {
                            testing = true
                            response = null
                            scope.launch {
                                response = vm.testHttp(request, testInput, key)
                                testing = false
                            }
                        },
                        enabled = ready && !testing,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(AmSpace.s1))
                    ResponsePanel(testing, response)
                }
            }
            if (wide) {
                Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s3)) {
                    form(Modifier.weight(1f))
                    tester(Modifier.weight(1f))
                }
            } else {
                Column {
                    form(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(AmSpace.s3))
                    tester(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun MultiLineField(label: String, value: String, placeholder: String, onValueChange: (String) -> Unit) {
    val c = amColors
    Column {
        AmLabel(label)
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            minLines = 3,
            maxLines = 8,
            textStyle = AmType.data.copy(color = c.ink),
            placeholder = { Text(placeholder, style = AmType.data, color = c.inkFaint) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AmShape.key + 2.dp),
        )
    }
}

/** 测试结果：不保存，只为在保存前看一眼接口回了什么。 */
@Composable
private fun ResponsePanel(testing: Boolean, response: HttpReply?) {
    val c = amColors
    val shape = RoundedCornerShape(AmShape.key + 2.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.surfaceSunken, shape)
            .padding(12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        when {
            testing -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.inkMid)
                Spacer(Modifier.width(AmSpace.s1))
                Text("正在请求…", style = AmType.secondary, color = c.inkMid)
            }
            response == null -> Text("测试结果会显示在这里，不会保存", style = AmType.secondary, color = c.inkMuted)
            else -> {
                ResponseStatus(response.result)
                Spacer(Modifier.height(AmSpace.s1))
                // 和结果页是同一个正文：测试时看到的就是触发时看到的
                ResponseBody(response, wide = false, modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp))
            }
        }
    }
}
