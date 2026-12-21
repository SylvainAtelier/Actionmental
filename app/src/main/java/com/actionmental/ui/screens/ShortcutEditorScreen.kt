package com.actionmental.ui.screens

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import com.actionmental.core.shortcut.DesktopName
import com.actionmental.platform.DesktopIcon
import com.actionmental.ui.i18n.localize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.actionmental.core.action.Action
import com.actionmental.core.action.ActionCatalog
import com.actionmental.core.key.KeyCatalog
import com.actionmental.core.key.KeyCombo
import com.actionmental.core.key.SystemKeyPolicy
import com.actionmental.core.shortcut.AppScope
import com.actionmental.ui.ShortcutEditorViewModel
import com.actionmental.ui.components.AmCard
import com.actionmental.ui.components.AmComboField
import com.actionmental.ui.components.AmKeyPickerSheet
import com.actionmental.ui.components.AmLabel
import com.actionmental.ui.components.AmPrimaryButton
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.components.AmSwitch
import com.actionmental.ui.components.KeyComboRow
import com.actionmental.ui.components.StatusDot
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors

/** 编辑页里同一时刻最多打开一个弹层。 */
private enum class EditorSheet {
    KEY, ACTION, APP, URL, SHELL, TERMUX, SYNC, HTTP, SEQUENCE, ADB_TCPIP, SEND_KEY, SEND_KEY_CATALOG, SYMBOL,
}

/**
 * 编辑 + 录制 + 冲突确认（PRD 15）。
 *
 * 组合键有两条等价的输入路径：录制（按下就是它）与目录选择（键盘上没有的键也能绑）。
 * 动作、按键、应用三个选择器共用同一个二级弹层组件，所以「点开一级 → 挑一条」
 * 在整个应用里是同一个动作。冲突时必须弹层确认，不允许静默覆盖。
 */
@Composable
fun ShortcutEditorScreen(
    modifier: Modifier = Modifier,
    shortcutId: String?,
    presetCombo: KeyCombo?,
    onDone: () -> Unit,
) {
    val c = amColors
    val vm: ShortcutEditorViewModel = viewModel()

    // 装载必须发生在首帧之前，不能放进 LaunchedEffect：ViewModel 挂在 Activity 上，
    // 关掉编辑页并不会销毁它，晚一帧装载会先闪一下上一次编辑的草稿和冲突弹层。
    // 返回值只是为了满足 remember 的契约（它不接受 Unit）：真正要记住的是
    // 「这组参数已经装载过」，重组时不该再装一次。
    remember(shortcutId, presetCombo) {
        vm.load(shortcutId, presetCombo)
        shortcutId to presetCombo
    }

    val draft by vm.draft.collectAsStateWithLifecycle()
    val recording by vm.recording.collectAsStateWithLifecycle()
    val recordingSendKey by vm.recordingSendKey.collectAsStateWithLifecycle()
    val sendKeyCombo by vm.sendKeyCombo.collectAsStateWithLifecycle()
    val conflict by vm.conflict.collectAsStateWithLifecycle()
    val apps by vm.apps.collectAsStateWithLifecycle()
    val appsLoading by vm.appsLoading.collectAsStateWithLifecycle()
    val activities by vm.activities.collectAsStateWithLifecycle()
    val desktopPinned by vm.desktopPinned.collectAsStateWithLifecycle()
    // 桌面上的移除系统不通知；从桌面的确认框回来时也要重查一次
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshDesktop() }

    // 关闭请求是一次性事件，只有本次在场的收集者会收到，因此不会被上一轮的保存结果误触发。
    LaunchedEffect(vm) { vm.closeRequests.collect { onDone() } }
    LaunchedEffect(recording?.combo) { if (recording?.combo != null) vm.acceptRecorded() }

    // 离开编辑页时收回录制态：录制由全局的 KeyPipeline 持有，留着会一直吞掉按键。
    DisposableEffect(vm) { onDispose { vm.cancelRecording() } }

    var sheet by remember { mutableStateOf<EditorSheet?>(null) }
    var openGroup by remember { mutableStateOf<String?>(null) }

    // 编排的某一步也用下面这些表单：确认或取消后回到编排弹层，而不是关掉
    val steps by vm.steps.collectAsStateWithLifecycle()
    val stepSlot by vm.stepSlot.collectAsStateWithLifecycle()
    val target: Action? = stepSlot.let { slot -> if (slot == null) draft.action else steps?.getOrNull(slot) }
    val back: () -> Unit = {
        sheet = if (stepSlot != null) EditorSheet.SEQUENCE else null
        vm.leaveStep()
    }
    val commit: (Action) -> Unit = { action ->
        sheet = if (stepSlot != null) EditorSheet.SEQUENCE else null
        vm.setAction(action)
    }
    val openDirect: (String, Action?) -> EditorSheet = { groupId, current ->
        when (groupId) {
            ActionCatalog.GROUP_APP -> EditorSheet.APP
            ActionCatalog.GROUP_URL -> EditorSheet.URL
            ActionCatalog.GROUP_TERMUX -> EditorSheet.TERMUX
            ActionCatalog.GROUP_SYNC -> EditorSheet.SYNC
            ActionCatalog.GROUP_HTTP -> EditorSheet.HTTP
            ActionCatalog.GROUP_SEQUENCE -> {
                vm.editSequence()
                EditorSheet.SEQUENCE
            }
            ActionCatalog.GROUP_ADB_TCPIP -> EditorSheet.ADB_TCPIP
            ActionCatalog.GROUP_SYMBOL -> EditorSheet.SYMBOL
            ActionCatalog.GROUP_SEND_KEY -> {
                vm.editSendKey((current as? Action.SendKey)?.combo)
                EditorSheet.SEND_KEY
            }
            else -> EditorSheet.SHELL
        }
    }

    val combo = draft.combo
    val hasMainKey = combo != null && combo.keyCode != KeyEvent.KEYCODE_UNKNOWN

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(AmSpace.screen),
        verticalArrangement = Arrangement.spacedBy(AmSpace.s2),
    ) {
        ScreenTitle(
            if (draft.isNew) "新建快捷键" else "编辑快捷键",
            "SHORTCUT EDITOR",
        ) {
            AmSecondaryButton("关闭", onDone)
        }

        AmComboField(
            label = "快捷键 · KEY COMBINATION",
            combo = combo,
            recording = recording != null && !recordingSendKey,
            onStartRecording = vm::startRecording,
            onCancelRecording = vm::cancelRecording,
            onOpenCatalog = {
                openGroup = KeyCatalog.openGroupFor(combo)
                sheet = EditorSheet.KEY
            },
            onToggleModifier = vm::toggleModifier,
            modifier = Modifier.fillMaxWidth(),
            showRaw = true,
        )

        // 系统抢先执行的组合（目前只有 Meta）：能匹配、能拦，但拦不掉系统自己那份动作
        SystemKeyPolicy.reservation(combo)?.let { note ->
            AmCard(Modifier.fillMaxWidth(), alert = true) {
                AmLabel("系统会抢先执行 · SYSTEM RESERVED", color = c.warn)
                Spacer(Modifier.height(4.dp))
                Text(note, style = AmType.secondary, color = c.inkMid)
            }
        }

        // --- 动作 -----------------------------------------------------------
        AmCard(Modifier.fillMaxWidth()) {
            AmLabel("动作 · ACTION")
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(c.surfaceSunken, RoundedCornerShape(AmShape.key + 2.dp))
                    .clickable {
                        openGroup = draft.action?.let(ActionCatalog::groupOf)?.takeUnless { it.direct }?.id
                        sheet = EditorSheet.ACTION
                    }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    val action = draft.action
                    Text(
                        action?.label ?: "未选择动作",
                        style = AmType.body,
                        color = if (action == null) c.inkFaint else c.ink,
                        maxLines = 1,
                    )
                    val detail = if (action == null) "点击选择这个快捷键要做什么" else action.detail
                    detail?.let {
                        Text(it, style = AmType.data, color = c.inkMuted, maxLines = 1)
                    }
                }
                if (draft.action?.requiresPrivilege == true) {
                    AmLabel("需 SHIZUKU", color = c.warn)
                    Spacer(Modifier.width(4.dp))
                }
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = c.inkFaint,
                )
            }

            Spacer(Modifier.height(AmSpace.s2))
            AmLabel("名称 · LABEL（留空则用动作名）")
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
                value = draft.label,
                onValueChange = vm::setLabel,
                singleLine = true,
                placeholder = {
                    Text(
                        draft.action?.label ?: "先选一个动作",
                        style = AmType.secondary,
                        color = c.inkFaint,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AmShape.key + 2.dp),
            )
        }

        // --- 桌面按钮 --------------------------------------------------------
        DesktopCard(
            action = draft.action,
            name = draft.action?.let { action ->
                draft.label.trim().ifBlank {
                    DesktopName.of(action).let { if (DesktopName.isBuiltIn(action)) localize(it) else it }
                }
            }.orEmpty(),
            pinned = !draft.isNew && draft.id in desktopPinned,
            supported = vm.desktopSupported,
            isNew = draft.isNew,
            enabled = hasMainKey && draft.action != null,
            onPin = vm::saveAndPin,
        )

        // --- 作用范围 --------------------------------------------------------
        AmCard(Modifier.fillMaxWidth()) {
            AmLabel("作用范围 · SCOPE")
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("设备范围", style = AmType.body, color = c.ink)
                    Text(draft.deviceScope.label, style = AmType.data, color = c.inkFaint)
                }
            }
            Spacer(Modifier.height(AmSpace.s1))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("应用范围", style = AmType.body, color = c.ink)
                    Text(draft.appScope.label, style = AmType.data, color = c.inkFaint)
                }
                AmSecondaryButton(
                    if (draft.appScope.mode == AppScope.Mode.GLOBAL) "全局" else "限定",
                    onClick = { vm.setAppScope(AppScope.GLOBAL) },
                )
            }
            Spacer(Modifier.height(AmSpace.s1))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("启用", style = AmType.body, color = c.ink, modifier = Modifier.weight(1f))
                AmSwitch(checked = draft.enabled, onCheckedChange = vm::setEnabled, label = "启用")
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s1)) {
            AmPrimaryButton(
                "保存",
                onClick = { vm.save() },
                enabled = hasMainKey && draft.action != null,
                modifier = Modifier.weight(1f),
            )
            if (!draft.isNew) {
                AmSecondaryButton(
                    "删除",
                    onClick = { vm.delete() },
                    accent = true,
                )
            }
        }
        Spacer(Modifier.height(AmSpace.s4))
    }

    when (sheet) {
        EditorSheet.KEY -> AmKeyPickerSheet(
            selectedKeyCode = combo?.keyCode,
            openGroupId = openGroup,
            onOpenGroup = { openGroup = it },
            onPick = { keyCode -> vm.setMainKey(keyCode); sheet = null },
            selectedCombo = combo,
            onPickSymbol = { symbol -> vm.setSymbol(symbol); sheet = null },
            onDismiss = { sheet = null },
        )

        EditorSheet.ACTION -> ActionPickerSheet(
            current = target,
            openGroupId = openGroup,
            onOpenGroup = { openGroup = it },
            onPickAction = commit,
            onPickDirect = { groupId ->
                openGroup = null
                sheet = openDirect(groupId, target)
            },
            onDismiss = back,
            forStep = stepSlot != null,
        )

        EditorSheet.SEQUENCE -> SequenceSheet(
            steps = steps.orEmpty(),
            onEditStep = { index ->
                val step = steps.orEmpty()[index]
                vm.editStep(index)
                val group = ActionCatalog.groupOf(step)
                if (group?.direct == true) {
                    sheet = openDirect(group.id, step)
                } else {
                    openGroup = group?.id
                    sheet = EditorSheet.ACTION
                }
            },
            onAddStep = {
                vm.editStep(steps.orEmpty().size)
                openGroup = null
                sheet = EditorSheet.ACTION
            },
            onMove = vm::moveStep,
            onRemove = vm::removeStep,
            onConfirm = { vm.confirmSequence(); sheet = null },
            onDismiss = { vm.closeSequence(); sheet = null },
        )

        EditorSheet.HTTP -> HttpRequestSheet(
            current = target as? Action.HttpRequest,
            vm = vm,
            onConfirm = commit,
            onDismiss = back,
        )

        EditorSheet.APP -> AppActivityPickerSheet(
            apps = apps,
            loading = appsLoading,
            onShown = vm::ensureApps,
            activities = activities,
            current = target as? Action.LaunchApp,
            openPackage = openGroup,
            onOpenPackage = { pkg ->
                openGroup = pkg
                pkg?.let(vm::loadActivities)
            },
            onPick = { app, entry -> commit(vm.launchAction(app, entry)) },
            onRescan = vm::refreshApps,
            onDismiss = back,
        )

        EditorSheet.URL -> UrlSheet(
            current = target as? Action.OpenUrl,
            onConfirm = { url, title -> commit(Action.OpenUrl(url, title)) },
            onDismiss = back,
        )

        EditorSheet.SHELL -> ShellSheet(
            current = target as? Action.Shell,
            onConfirm = { command, title -> commit(Action.Shell(command, title)) },
            onDismiss = back,
        )

        EditorSheet.TERMUX -> TermuxSheet(
            current = target as? Action.Termux,
            vm = vm,
            onConfirm = commit,
            onDismiss = back,
        )

        EditorSheet.SYNC -> FolderSyncSheet(
            current = target as? Action.FolderSync,
            vm = vm,
            onConfirm = commit,
            onDismiss = back,
        )

        EditorSheet.ADB_TCPIP -> AdbTcpipSheet(
            current = target as? Action.AdbTcpip,
            vm = vm,
            onConfirm = commit,
            onDismiss = back,
        )

        EditorSheet.SEND_KEY -> SendKeySheet(
            current = target as? Action.SendKey,
            vm = vm,
            onOpenCatalog = {
                vm.cancelRecording()
                openGroup = KeyCatalog.openGroupFor(sendKeyCombo)
                sheet = EditorSheet.SEND_KEY_CATALOG
            },
            onConfirm = commit,
            onDismiss = back,
        )

        EditorSheet.SEND_KEY_CATALOG -> AmKeyPickerSheet(
            selectedKeyCode = sendKeyCombo?.keyCode,
            openGroupId = openGroup,
            onOpenGroup = { openGroup = it },
            onPick = { keyCode -> vm.setSendKeyMain(keyCode); sheet = EditorSheet.SEND_KEY },
            selectedCombo = sendKeyCombo,
            onPickSymbol = { symbol -> vm.setSendKeySymbol(symbol); sheet = EditorSheet.SEND_KEY },
            onDismiss = { sheet = EditorSheet.SEND_KEY },
            subtitle = "修饰键在上一层勾选，这里只定主键",
        )

        EditorSheet.SYMBOL -> SymbolSheet(
            current = target as? Action.TypeSymbol,
            onConfirm = commit,
            onDismiss = back,
        )

        null -> Unit
    }

    conflict?.let { ConflictSheet(it, vm) }
}

// --- 桌面按钮 ---------------------------------------------------------------

/**
 * 桌面按钮的配置与预览。
 *
 * 预览就是桌面上那一个的样子（同一张位图、同样的裁切），名称字段改一个字这里跟着变 ——
 * 所以「名称」同时就是桌面按钮的配置，不另开一套表单。
 * 已钉住时不再给按钮，只说明修改会自动同步；桌面不支持时如实说，不给一个点了没反应的按钮。
 */
@Composable
private fun DesktopCard(
    action: Action?,
    name: String,
    pinned: Boolean,
    supported: Boolean,
    isNew: Boolean,
    enabled: Boolean,
    onPin: () -> Unit,
) {
    val c = amColors
    AmCard(Modifier.fillMaxWidth()) {
        AmLabel("桌面按钮 · HOME SCREEN")
        Spacer(Modifier.height(AmSpace.s1))
        Row(verticalAlignment = Alignment.CenterVertically) {
            DesktopIconPreview(action, name)
            Spacer(Modifier.width(AmSpace.s2))
            Column(Modifier.weight(1f)) {
                // 名字已经按桌面的规则处理过语言，不再经 Text 的逐词翻译，免得预览与桌面上的不一样
                androidx.compose.material3.Text(
                    if (action == null) localize("未选择动作") else name,
                    style = AmType.body,
                    color = if (action == null) c.inkFaint else c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        action == null -> "选好动作后，可放到桌面一键执行"
                        !supported -> "当前桌面不支持添加快捷方式"
                        pinned -> "改名称或动作，桌面上的会自动同步"
                        else -> "轻点图标即执行 · 图标与文字取自名称"
                    },
                    style = AmType.data,
                    color = c.inkFaint,
                )
            }
            Spacer(Modifier.width(AmSpace.s1))
            when {
                pinned -> AmLabel("已在桌面", color = c.ok)
                supported && action != null -> AmSecondaryButton(
                    if (isNew) "保存并添加" else "添加到桌面",
                    onClick = onPin,
                    enabled = enabled,
                )
            }
        }
    }
}

/** 桌面会把自适应图标裁到中间三分之二，预览照样放大 1.5 倍再裁，看到的就是桌面上的样子。 */
@Composable
private fun DesktopIconPreview(action: Action?, name: String) {
    val c = amColors
    val context = LocalContext.current
    val shape = RoundedCornerShape(30)
    Box(
        Modifier
            .size(48.dp)
            .clip(shape)
            .background(c.surfaceSunken)
            .border(1.dp, c.line, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (action != null) {
            val bitmap = remember(action, name) { DesktopIcon.bitmap(context, action, name).asImageBitmap() }
            Image(bitmap, contentDescription = null, modifier = Modifier.requiredSize(72.dp))
        }
    }
}

/** 冲突弹层（设计规范 5.5）：当前绑定 → 将替换为，主操作朱红。 */
@Composable
private fun ConflictSheet(
    conflict: com.actionmental.core.shortcut.ShortcutConflict,
    vm: ShortcutEditorViewModel,
) {
    val c = amColors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = vm::dismissConflict,
        sheetState = sheetState,
        containerColor = c.accentBg,
        shape = RoundedCornerShape(topStart = AmShape.sheet, topEnd = AmShape.sheet),
    ) {
        Column(Modifier.fillMaxWidth().padding(AmSpace.screen)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(c.accent)
                Text("快捷键冲突", style = AmType.cardTitle, color = c.accent)
                Spacer(Modifier.width(6.dp))
                AmLabel("CONFLICT", color = c.accent)
            }
            Spacer(Modifier.height(AmSpace.s2))
            KeyComboRow(conflict.existing.combo, large = true)
            Spacer(Modifier.height(AmSpace.s3))

            AmLabel("已绑定 CURRENT")
            Text(conflict.existing.displayLabel, style = AmType.body, color = c.ink)
            Text(conflict.existing.action.technical, style = AmType.data, color = c.inkFaint)

            Spacer(Modifier.height(AmSpace.s2))
            AmLabel("将替换为 NEW")
            Text(conflict.incoming.displayLabel, style = AmType.body, color = c.accent)
            Text(conflict.incoming.action.technical, style = AmType.data, color = c.inkFaint)

            Spacer(Modifier.height(AmSpace.s2))
            Text(
                "覆盖后同一作用域内仅保留一条记录，原绑定的创建时间等元数据会保留。",
                style = AmType.secondary,
                color = c.inkMid,
            )

            Spacer(Modifier.height(AmSpace.s3))
            AmPrimaryButton(
                "覆盖原绑定",
                onClick = { vm.save(override = true) },
                destructive = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(AmSpace.s1))
            Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s1)) {
                AmSecondaryButton("编辑原绑定", vm::editConflicting, modifier = Modifier.weight(1f))
                AmSecondaryButton("取消", vm::dismissConflict, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(AmSpace.s4))
        }
    }
}
