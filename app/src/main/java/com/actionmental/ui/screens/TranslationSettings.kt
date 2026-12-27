package com.actionmental.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.actionmental.core.translate.ModelService
import com.actionmental.core.translate.TranslationLanguage
import com.actionmental.core.translate.TranslationSettings
import com.actionmental.ui.components.AmPrimaryButton
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.components.SettingBlock
import com.actionmental.ui.components.SettingDivider
import com.actionmental.ui.components.SettingItem
import com.actionmental.ui.components.SettingNote
import com.actionmental.ui.components.SettingsSection
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.i18n.localize
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors
import java.util.UUID
import androidx.compose.material3.Text as RawText

/** Secrets never enter this state; only their presence and sanitized operation results do. */
data class TranslationSettingsUiState(
    val settings: TranslationSettings = TranslationSettings(),
    /** Ids of the services that have a key saved on this device. */
    val keyedServices: Set<String> = emptySet(),
    /** Bumped after every key change, which the settings themselves do not reflect. */
    val keyRevision: Int = 0,
    /** A separate speech key, for accounts whose translation key cannot call speech to text. */
    val speechTokenConfigured: Boolean = false,
    val speechTokenSaving: Boolean = false,
    val speechTokenMessage: String? = null,
    val speechTokenFailed: Boolean = false,
)

data class TranslationSettingsActions(
    val onSelectService: (String) -> Unit,
    /** Adds or replaces a service; a blank key keeps the saved one. */
    val onSaveService: (ModelService, String) -> Unit,
    val onDeleteService: (ModelService) -> Unit,
    val onClearServiceKey: (ModelService) -> Unit,
    /** Both take the form as typed: an unsaved service and a key that may be blank. */
    val onTestService: suspend (ModelService, String) -> Result<Unit>,
    val onListModels: suspend (ModelService, String) -> Result<List<String>>,
    val onLanguagesChange: (List<TranslationLanguage>) -> Unit,
    val onSaveSpeechToken: (String) -> Unit = {},
    val onClearSpeechToken: () -> Unit = {},
)

/** Stateless persistence boundary: the caller owns encrypted storage, networking and errors. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TranslationSettings(
    state: TranslationSettingsUiState,
    actions: TranslationSettingsActions,
    modifier: Modifier = Modifier,
) {
    val c = amColors
    var editorOpen by remember { mutableStateOf(false) }
    var editingLanguage by remember { mutableStateOf<TranslationLanguage?>(null) }
    var deletingLanguage by remember { mutableStateOf<TranslationLanguage?>(null) }
    SettingsSection("翻译 · TRANSLATION", modifier) {
        SettingBlock("目标语言", description = "按这里的顺序显示在翻译面板；语言名称与翻译提示可分别编辑。") {
            val languages = state.settings.languages
            languages.forEachIndexed { index, language ->
                key(language.id) {
                    if (index > 0) SettingDivider()
                    SettingItem(
                        title = language.name,
                        description = language.prompt,
                        descriptionMaxLines = 2,
                        translate = false,
                        stackBelow = 440.dp,
                        trailing = {
                            Row {
                                IconButton(onClick = { editingLanguage = language; editorOpen = true }) {
                                    Icon(Icons.Outlined.Edit, localize("编辑目标语言") + ": " + language.name, tint = c.ink)
                                }
                                IconButton(onClick = {
                                    val ordered = languages.toMutableList()
                                    ordered[index] = ordered[index - 1].also { ordered[index - 1] = language }
                                    actions.onLanguagesChange(ordered)
                                }, enabled = index > 0) {
                                    Icon(Icons.Outlined.ArrowUpward, localize("上移目标语言") + ": " + language.name)
                                }
                                IconButton(onClick = {
                                    val ordered = languages.toMutableList()
                                    ordered[index] = ordered[index + 1].also { ordered[index + 1] = language }
                                    actions.onLanguagesChange(ordered)
                                }, enabled = index < languages.lastIndex) {
                                    Icon(Icons.Outlined.ArrowDownward, localize("下移目标语言") + ": " + language.name)
                                }
                                IconButton(onClick = { deletingLanguage = language }, enabled = languages.size > 1) {
                                    Icon(Icons.Outlined.DeleteOutline, localize("删除目标语言") + ": " + language.name)
                                }
                            }
                        },
                    )
                }
            }
            AmSecondaryButton(
                "添加目标语言",
                icon = Icons.Outlined.Add,
                onClick = { editingLanguage = null; editorOpen = true },
                enabled = languages.size < 30,
            )
            if (languages.size <= 1) {
                SettingNote("至少保留一种目标语言。")
            }
            if (languages.size >= 30) {
                SettingNote("最多添加 30 种目标语言；删除一项后可继续添加。")
            }
        }
        SettingDivider()

        SpeechTokenBlock(state, actions)
    }

    deletingLanguage?.let { language ->
        AlertDialog(
            onDismissRequest = { deletingLanguage = null },
            title = { Text("删除目标语言？") },
            text = { RawText(language.name, color = c.ink) },
            confirmButton = {
                AmPrimaryButton("删除", onClick = {
                    actions.onLanguagesChange(state.settings.languages.filterNot { it.id == language.id })
                    deletingLanguage = null
                }, destructive = true, enabled = state.settings.languages.size > 1)
            },
            dismissButton = { AmSecondaryButton("取消", onClick = { deletingLanguage = null }) },
        )
    }
    if (editorOpen) {
        key(editingLanguage?.id) {
            TranslationLanguageEditor(editingLanguage, onDismiss = { editorOpen = false }, onSave = { language ->
                val languages = state.settings.languages
                actions.onLanguagesChange(
                    if (editingLanguage == null) languages + language
                    else languages.map { if (it.id == language.id) language else it },
                )
                editorOpen = false
            })
        }
    }
}

/**
 * Speech to text uses the MiniMax service's key unless a dedicated one is saved here: some MiniMax plans
 * cover text models but not speech, and the panel itself has no room for typing a secret.
 */
@Composable
private fun SpeechTokenBlock(state: TranslationSettingsUiState, actions: TranslationSettingsActions) {
    // Intentionally not saveable: never persist a token draft in saved instance state.
    var token by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val busy = state.speechTokenSaving
    SettingBlock(
        "语音转文字 Token（可选）",
        description = when {
            state.speechTokenConfigured -> "已配置专用 Token · 本机加密保存"
            ModelService.MINIMAX_ID in state.keyedServices -> "未配置 · 语音转文字使用 MiniMax 服务的 API Key"
            else -> "未配置 · 填写此项或 MiniMax 服务的 API Key 后即可使用语音转文字"
        },
    ) {
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            placeholder = { Text(if (state.speechTokenConfigured) "输入新 Token 以替换" else "粘贴 API Token") },
            singleLine = true,
            enabled = !busy,
            textStyle = AmType.body,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            trailingIcon = {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = localize(if (visible) "隐藏 Token" else "显示 Token"),
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AmPrimaryButton(
                if (busy) "正在保存…" else "保存",
                icon = Icons.Outlined.Check,
                onClick = {
                    val pending = token.trim()
                    token = ""
                    visible = false
                    actions.onSaveSpeechToken(pending)
                },
                enabled = token.isNotBlank() && !busy,
            )
            if (state.speechTokenConfigured) {
                AmSecondaryButton("移除", icon = Icons.Outlined.DeleteOutline, onClick = actions.onClearSpeechToken,
                    enabled = !busy, accent = true)
            }
        }
        when {
            busy -> Progress("正在保存 Token…")
            state.speechTokenMessage != null -> Feedback(state.speechTokenMessage, state.speechTokenFailed)
            else -> SettingNote("仅在语音转文字点击「完成」或「转写」后上传录音。")
        }
    }
}

@Composable
private fun Progress(message: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = amColors.inkMid)
        Feedback(message, false)
    }
}

@Composable
internal fun Feedback(message: String, failed: Boolean) {
    Text(message, style = AmType.secondary,
        color = if (failed) MaterialTheme.colorScheme.error else amColors.inkMid,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun TranslationLanguageEditor(
    language: TranslationLanguage?,
    onDismiss: () -> Unit,
    onSave: (TranslationLanguage) -> Unit,
) {
    val c = amColors
    val id = rememberSaveable { language?.id ?: UUID.randomUUID().toString() }
    var name by rememberSaveable { mutableStateOf(language?.name.orEmpty()) }
    var prompt by rememberSaveable { mutableStateOf(language?.prompt.orEmpty()) }
    val nameFocus = remember { FocusRequester() }
    val promptFocus = remember { FocusRequester() }
    var submitted by remember { mutableStateOf(false) }
    var discardConfirmation by remember { mutableStateOf(false) }
    val validName = name.trim().isNotEmpty() && name.trim().length <= 80
    val validPrompt = prompt.trim().isNotEmpty() && prompt.trim().length <= 2000
    val dirty = name != language?.name.orEmpty() || prompt != language?.prompt.orEmpty()
    val dismiss = { if (dirty) discardConfirmation = true else onDismiss() }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (language == null) "添加目标语言" else "编辑目标语言", style = AmType.cardTitle) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.55f).dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, label = { Text("语言名称") },
                    supportingText = { Text(if (submitted && !validName) "请输入 1–80 个字符的语言名称。" else "显示在语言选择器中，例如：日语（敬语）。") },
                    isError = submitted && !validName, singleLine = true, textStyle = AmType.body,
                    modifier = Modifier.fillMaxWidth().focusRequester(nameFocus),
                )
                OutlinedTextField(
                    value = prompt, onValueChange = { prompt = it }, label = { Text("翻译提示") },
                    supportingText = { Text(if (submitted && !validPrompt) "请输入 1–2000 个字符的翻译提示。" else "描述目标语言、语气或地区，例如：译为自然、礼貌的日语。") },
                    isError = submitted && !validPrompt, minLines = 3, maxLines = 7, textStyle = AmType.body,
                    modifier = Modifier.fillMaxWidth().focusRequester(promptFocus),
                )
                Text("稳定 ID · 编辑名称或排序不会改变", style = AmType.secondary, color = c.inkMuted)
                RawText(id, style = AmType.data, color = c.inkMuted)
            }
        },
        confirmButton = {
            AmPrimaryButton("保存", onClick = {
                submitted = true
                when {
                    !validName -> nameFocus.requestFocus()
                    !validPrompt -> promptFocus.requestFocus()
                    else -> onSave(TranslationLanguage(id, name.trim(), prompt.trim()))
                }
            })
        },
        dismissButton = { AmSecondaryButton("取消", onClick = dismiss) },
    )
    if (discardConfirmation) {
        AlertDialog(
            onDismissRequest = { discardConfirmation = false },
            title = { Text("放弃未保存的修改？", style = AmType.cardTitle) },
            text = { Text("返回后，本次输入的语言名称和翻译提示不会保存。") },
            confirmButton = { AmPrimaryButton("放弃修改", onClick = onDismiss, destructive = true) },
            dismissButton = { AmSecondaryButton("继续编辑", onClick = { discardConfirmation = false }) },
        )
    }
}
