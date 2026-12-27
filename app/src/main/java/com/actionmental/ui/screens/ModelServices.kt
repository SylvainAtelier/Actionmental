package com.actionmental.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.actionmental.core.translate.ModelService
import com.actionmental.core.translate.ReasoningEffort
import com.actionmental.ui.components.AmChip
import com.actionmental.ui.components.AmPrimaryButton
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.components.SettingDetails
import com.actionmental.ui.components.SettingDivider
import com.actionmental.ui.components.SettingNote
import com.actionmental.ui.components.SettingsSection
import com.actionmental.ui.components.amFocusRing
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.i18n.localize
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors
import com.actionmental.ui.translationFailureMessage
import java.util.UUID
import kotlinx.coroutines.launch
import androidx.compose.material3.Text as RawText

/** Providers whose Responses endpoint is documented. */
private enum class ServiceTemplate(val label: String, val baseUrl: String) {
    OPENAI("OpenAI", "https://api.openai.com/v1"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1"),
    CUSTOM("自定义", ""),
}

/** Saved model services: a tap on a row switches every text feature to it, editing is a separate target. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelServices(state: TranslationSettingsUiState, actions: TranslationSettingsActions, modifier: Modifier = Modifier) {
    val current = state.settings.service
    var editing by remember { mutableStateOf<ModelService?>(null) }
    var adding by remember { mutableStateOf(false) }

    SettingsSection("模型服务 · MODELS", modifier) {
        SettingNote("翻译、问答、口述整理和语音指令都用选中的服务，点一下即可切换。只在你使用这些功能或测试连接时联网。")
        SettingDivider()
        Column(Modifier.selectableGroup()) {
            state.settings.services.forEach { service ->
                key(service.id) {
                    ServiceRow(
                        service = service,
                        selected = service.id == current.id,
                        needsKey = service.builtIn && service.id !in state.keyedServices,
                        onSelect = { actions.onSelectService(service.id) },
                        onEdit = { editing = service },
                    )
                }
            }
        }
        ConnectionTest(current, "", enabled = !current.builtIn || current.id in state.keyedServices, actions = actions) {
            AmSecondaryButton("添加服务", icon = Icons.Outlined.Add, onClick = { adding = true })
        }
    }

    if (adding || editing != null) {
        val close = { adding = false; editing = null }
        ServiceSheet(editing, state, actions, close)
    }
}

@Composable
private fun ServiceRow(service: ModelService, selected: Boolean, needsKey: Boolean, onSelect: () -> Unit, onEdit: () -> Unit) {
    val c = amColors
    val shape = RoundedCornerShape(AmShape.key)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 56.dp)
                .clip(shape)
                .amFocusRing(shape)
                .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RadioButton(selected = selected, onClick = null,
                colors = RadioButtonDefaults.colors(selectedColor = c.accent, unselectedColor = c.inkMuted))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                RawText(service.name, style = AmType.body, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                RawText(service.model, style = AmType.secondary, color = c.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (needsKey) Text("未填写 API Key", style = AmType.secondary, color = c.warn)
            }
        }
        IconButton(onClick = onEdit) {
            Icon(Icons.Outlined.Edit, localize("编辑服务") + ": " + service.name, tint = c.inkMid)
        }
    }
}

/** Outcome of one request made from the form; a new input gets a new instance, so late answers never land on it. */
private class Probe {
    var running by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var failed by mutableStateOf(false)

    suspend fun <T> run(call: suspend () -> Result<T>, onSuccess: (T) -> String?) {
        running = true
        message = null
        call().onSuccess { failed = false; message = onSuccess(it) }
            .onFailure { failed = true; message = translationFailureMessage(it) }
        running = false
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionTest(
    service: ModelService,
    apiKey: String,
    enabled: Boolean,
    actions: TranslationSettingsActions,
    leading: @Composable () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val probe = remember(service, apiKey) { Probe() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            leading()
            AmSecondaryButton(
                if (probe.running) "正在测试…" else "测试连接",
                icon = Icons.Outlined.NetworkCheck,
                onClick = { scope.launch { probe.run({ actions.onTestService(service, apiKey) }) { "连接成功" } } },
                enabled = enabled && !probe.running,
            )
        }
        probe.message?.let { Feedback(it, probe.failed) }
    }
}

private enum class Removal { SERVICE, KEY }

/** Everything typed here, the key included, stays in this form until it is saved; tests use the form as it stands. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServiceSheet(
    saved: ModelService?,
    state: TranslationSettingsUiState,
    actions: TranslationSettingsActions,
    onDismiss: () -> Unit,
) {
    val c = amColors
    val id = remember { saved?.id ?: UUID.randomUUID().toString() }
    var template by remember { mutableStateOf(ServiceTemplate.OPENAI) }
    var name by remember { mutableStateOf(saved?.name ?: template.label) }
    var address by remember { mutableStateOf(saved?.baseUrl ?: template.baseUrl) }
    // Intentionally not saveable: never persist a key draft in saved instance state.
    var typedKey by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(saved?.model.orEmpty()) }
    var effort by remember { mutableStateOf(saved?.effort) }
    var removal by remember { mutableStateOf<Removal?>(null) }

    val apiKey = typedKey.trim()
    val service = ModelService(id, name.trim(), ModelService.cleanAddress(address), model.trim(), effort)
    val builtIn = service.builtIn
    val hasKey = id in state.keyedServices
    val moved = saved != null && saved.origin != service.origin
    val keyUsable = apiKey.isEmpty() || ModelService.validKey(apiKey)
    val canRequest = service.validAddress && keyUsable && (!builtIn || hasKey || apiKey.isNotEmpty())

    InputSheet(
        title = if (saved == null) "添加模型服务" else "编辑模型服务",
        subtitle = "需要服务商支持 OpenAI Responses API",
        confirmText = if (saved == null) "保存并使用" else "保存",
        confirmEnabled = service.valid && keyUsable,
        footnote = "API Key 只加密保存在本机，不进配置导出与备份",
        onConfirm = { actions.onSaveService(service, apiKey); onDismiss() },
        onDismiss = onDismiss,
    ) {
        val endpoint = @Composable { modifier: Modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(AmSpace.s2)) {
                if (saved == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ServiceTemplate.entries.forEach { choice ->
                        AmChip(choice.label, selected = choice == template, onClick = {
                            template = choice
                            name = if (choice == ServiceTemplate.CUSTOM) "" else choice.label
                            address = choice.baseUrl
                        })
                    }
                }
                LabeledField("名称", name, "列表里显示的名字") { name = it.take(40) }
                Column {
                    LabeledField("服务地址 · BASE URL", address, "https://api.example.com/v1", keyboard = KeyboardType.Uri) { address = it }
                    if (address.isNotBlank() && !service.validAddress) {
                        FieldNote("请填写以 http:// 或 https:// 开头的完整地址")
                    } else if (service.baseUrl.startsWith("http://", ignoreCase = true)) {
                        FieldNote("当前是 http://，文字和 API Key 会明文传输，只建议在家里的局域网里用")
                    }
                }
            }
        }
        val access = @Composable { modifier: Modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(AmSpace.s2)) {
                Column {
                    PasswordField(
                        typedKey,
                        when {
                            hasKey && !moved -> "已保存，留空则沿用"
                            builtIn -> "粘贴 API Key"
                            else -> "本地服务可留空"
                        },
                        enabled = true,
                        onDone = {},
                        label = "API KEY",
                    ) { typedKey = it }
                    if (!keyUsable) FieldNote("API Key 只能包含英文字母、数字和符号")
                    else if (hasKey && moved && apiKey.isEmpty()) FieldNote("服务地址变了，请重新填写 API Key；留空会移除旧的")
                }
                ModelField(model, service, apiKey, canRequest, actions) { model = it }
                SettingDetails("思考强度") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (listOf(null) + ReasoningEffort.entries).forEach { choice ->
                            AmChip(choice?.label ?: "服务默认", selected = choice == effort, onClick = { effort = choice })
                        }
                    }
                    SettingNote("强度越高回答越慢。部分模型不接受此项，请求被拒绝时选「服务默认」。")
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(AmSpace.s2)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                when {
                    // The built-in address is fixed: its key is shared with speech to text.
                    builtIn -> access(Modifier.fillMaxWidth())
                    maxWidth >= 560.dp -> Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s3)) {
                        endpoint(Modifier.weight(1f))
                        access(Modifier.weight(1f))
                    }
                    else -> Column(verticalArrangement = Arrangement.spacedBy(AmSpace.s2)) {
                        endpoint(Modifier.fillMaxWidth())
                        access(Modifier.fillMaxWidth())
                    }
                }
            }
            ConnectionTest(service, apiKey, enabled = service.valid && canRequest, actions = actions)
            if (saved != null && (hasKey || !builtIn)) {
                SettingDivider()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasKey) AmSecondaryButton("移除 API Key", onClick = { removal = Removal.KEY }, accent = true)
                    if (!builtIn) AmSecondaryButton("删除服务", icon = Icons.Outlined.DeleteOutline,
                        onClick = { removal = Removal.SERVICE }, accent = true)
                }
            }
        }
    }

    val asked = removal
    if (saved != null && asked != null) {
        val whole = asked == Removal.SERVICE
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text(if (whole) "删除这个模型服务？" else "移除 API Key？") },
            text = {
                if (whole) RawText(saved.name, color = c.ink)
                else Text("移除后需要重新填写才能使用。")
            },
            confirmButton = {
                AmPrimaryButton(if (whole) "删除" else "移除", onClick = {
                    removal = null
                    if (whole) { actions.onDeleteService(saved); onDismiss() } else actions.onClearServiceKey(saved)
                }, destructive = true)
            },
            dismissButton = { AmSecondaryButton("取消", onClick = { removal = null }) },
        )
    }
}

/** Free text first, because not every service lists its models; a fetched list narrows as the user types. */
@Composable
private fun ModelField(
    model: String,
    service: ModelService,
    apiKey: String,
    canFetch: Boolean,
    actions: TranslationSettingsActions,
    onChange: (String) -> Unit,
) {
    val c = amColors
    val scope = rememberCoroutineScope()
    // Another address or key means another list.
    var models by remember(service.baseUrl, apiKey) { mutableStateOf<List<String>>(emptyList()) }
    val probe = remember(service.baseUrl, apiKey) { Probe() }
    var open by remember(service.baseUrl, apiKey) { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LabeledField("模型 · MODEL", model, "填写模型名，或从服务器获取") {
            onChange(it)
            filter = it.trim()
            open = models.isNotEmpty()
        }
        AmSecondaryButton(
            if (probe.running) "正在获取…" else "获取模型",
            icon = Icons.Outlined.Refresh,
            onClick = {
                scope.launch {
                    probe.run({ actions.onListModels(service, apiKey) }) { found ->
                        models = found
                        filter = ""
                        open = found.isNotEmpty()
                        if (found.isEmpty()) "服务器未返回可用模型" else null
                    }
                }
            },
            enabled = canFetch && !probe.running,
        )
        probe.message?.let { Feedback(it, probe.failed) }
        val shown = remember(models, filter) { models.filter { it.contains(filter, ignoreCase = true) } }
        if (open && shown.isNotEmpty()) {
            val shape = RoundedCornerShape(AmShape.key + 2.dp)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 240.dp).border(1.dp, c.line, shape).clip(shape)) {
                items(shown, key = { it }) { entry ->
                    RawText(entry, style = AmType.body, color = c.ink, modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { onChange(entry); open = false }
                        .defaultMinSize(minHeight = AmSpace.rowMin)
                        .padding(horizontal = 12.dp, vertical = 12.dp))
                }
            }
        }
    }
}

@Composable
private fun FieldNote(text: String) {
    Text(text, style = AmType.secondary, color = amColors.warn, modifier = Modifier.padding(top = 4.dp))
}
