package com.actionmental.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.actionmental.core.action.Action
import com.actionmental.core.action.ActionCatalog
import com.actionmental.platform.HardeningNotifier
import com.actionmental.platform.PackageBackend
import com.actionmental.platform.TermuxBackend
import com.actionmental.ui.ShortcutEditorViewModel
import com.actionmental.ui.components.AmLabel
import com.actionmental.ui.components.AmPickerSheet
import com.actionmental.ui.components.AmPrimaryButton
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.components.AmSwitch
import com.actionmental.ui.components.PickerGroup
import com.actionmental.ui.components.PickerItem
import com.actionmental.ui.components.PickerTone
import com.actionmental.ui.components.StatusDot
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors

// 编辑页的动作表单：主动作与编排里的每一步共用同一套。

// --- 动作选择 ---------------------------------------------------------------

@Composable
internal fun ActionPickerSheet(
    current: Action?,
    openGroupId: String?,
    onOpenGroup: (String?) -> Unit,
    onPickAction: (Action) -> Unit,
    onPickDirect: (String) -> Unit,
    onDismiss: () -> Unit,
    /** 给编排挑步骤时为 true：编排里不再套编排。 */
    forStep: Boolean = false,
) {
    val catalog = if (forStep) ActionCatalog.groups.filter { it.id != ActionCatalog.GROUP_SEQUENCE } else ActionCatalog.groups
    val groups = catalog.map { group ->
        PickerGroup(
            id = group.id,
            title = group.label,
            subtitle = group.hint,
            badge = if (group.direct) null else group.actions.size.toString(),
            direct = group.direct,
            items = if (group.direct) null else group.actions.mapIndexed { index, action ->
                PickerItem(
                    id = index.toString(),
                    title = action.label,
                    subtitle = action.detail,
                    badge = if (action.requiresPrivilege) "SHIZUKU" else null,
                    tone = PickerTone.WARN,
                    selected = action == current,
                )
            },
        )
    }

    AmPickerSheet(
        title = if (forStep) "选择这一步的动作" else "选择动作",
        subtitle = if (forStep) "做完这一步才会执行下一步" else "一级是能力，二级才是具体动作",
        groups = groups,
        openGroupId = openGroupId,
        onOpenGroup = onOpenGroup,
        searchPlaceholder = "搜索动作…",
        emptyHint = "没有匹配的动作",
        onPick = { groupId, itemId ->
            val group = catalog.first { it.id == groupId }
            if (group.direct || itemId == null) onPickDirect(groupId)
            else onPickAction(group.actions[itemId.toInt()])
        },
        onDismiss = onDismiss,
    )
}

// --- 应用 / Activity 选择 ----------------------------------------------------

private const val DEFAULT_ENTRY_ID = "__default__"

@Composable
internal fun AppActivityPickerSheet(
    apps: List<PackageBackend.InstalledApp>,
    loading: Boolean,
    onShown: () -> Unit,
    activities: Map<String, List<PackageBackend.ActivityEntry>>,
    current: Action.LaunchApp?,
    openPackage: String?,
    onOpenPackage: (String?) -> Unit,
    onPick: (PackageBackend.InstalledApp, PackageBackend.ActivityEntry?) -> Unit,
    onRescan: () -> Unit,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { onShown() }
    val groups = remember(apps, activities, current) {
        apps.map { app ->
            val loaded = activities[app.packageName]
            PickerGroup(
                id = app.packageName,
                title = app.label,
                subtitle = app.packageName,
                badge = when {
                    app.frozen -> "已冻结"
                    loaded != null -> loaded.size.toString()
                    else -> null
                },
                loading = loaded == null,
                items = loaded?.let { entries ->
                    listOf(
                        PickerItem(
                            id = DEFAULT_ENTRY_ID,
                            title = "默认启动入口",
                            subtitle = "由系统决定，应用更新后依然有效",
                            selected = current?.packageName == app.packageName && current.isDefaultEntry,
                        )
                    ) + entries.filterNot { it.isDefaultEntry }.map { entry ->
                        PickerItem(
                            id = entry.className,
                            title = entry.label,
                            subtitle = entry.className,
                            badge = if (entry.requiresPrivilege) "SHIZUKU" else null,
                            tone = PickerTone.WARN,
                            selected = current?.packageName == app.packageName &&
                                current.activity == entry.className,
                        )
                    }
                },
            )
        }
    }

    AmPickerSheet(
        title = "选择要启动的应用",
        subtitle = "点开应用再选入口；已冻结的应用会先通过 Shizuku 解冻",
        groups = groups,
        openGroupId = openPackage,
        onOpenGroup = onOpenPackage,
        searchPlaceholder = "搜索应用名或包名…",
        emptyHint = "这个应用没有可启动的入口",
        loading = loading,
        onPick = { packageName, itemId ->
            val app = apps.firstOrNull { it.packageName == packageName } ?: return@AmPickerSheet
            val entry = activities[packageName]?.firstOrNull { it.className == itemId }
            if (itemId == null || itemId == DEFAULT_ENTRY_ID) onPick(app, null) else onPick(app, entry)
        },
        onDismiss = onDismiss,
        header = {
            Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s1)) {
                AmSecondaryButton("重新扫描应用", onRescan)
            }
        },
    )
}

// --- 链接 / Shell 输入 -------------------------------------------------------

@Composable
internal fun UrlSheet(
    current: Action.OpenUrl?,
    onConfirm: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var url by remember { mutableStateOf(current?.url.orEmpty()) }
    var title by remember { mutableStateOf(current?.title.orEmpty()) }
    val normalized = PackageBackend.normalizeUrl(url)

    InputSheet(
        title = "打开链接",
        subtitle = "交给系统默认浏览器。应用自身不联网。",
        confirmText = "使用这个链接",
        confirmEnabled = normalized != null,
        footnote = normalized ?: "补全后的地址会显示在这里",
        onConfirm = { onConfirm(normalized!!, title.trim()) },
        onDismiss = onDismiss,
    ) {
        LabeledField("网址 · URL", url, "example.com/page") { url = it }
        Spacer(Modifier.height(AmSpace.s2))
        LabeledField("名称 · 可选", title, "列表里显示的名字") { title = it }
    }
}

@Composable
internal fun ShellSheet(
    current: Action.Shell?,
    onConfirm: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var command by remember { mutableStateOf(current?.command.orEmpty()) }
    var title by remember { mutableStateOf(current?.title.orEmpty()) }

    InputSheet(
        title = "Shell 命令",
        subtitle = "逐条明确配置，不做通用包装。需要 Shizuku。",
        confirmText = "设为 Shell 动作",
        confirmEnabled = command.isNotBlank(),
        footnote = "命令原样执行，输出会记录在旋转诊断页的 SHELL 日志里",
        onConfirm = { onConfirm(command.trim(), title.trim()) },
        onDismiss = onDismiss,
    ) {
        LabeledField("命令 · COMMAND", command, "例如 wm density reset") { command = it }
        Spacer(Modifier.height(AmSpace.s2))
        LabeledField("名称 · 可选", title, "列表里显示的名字") { title = it }
    }
}

/**
 * Termux 命令。前提写在表单上方，而不是等用户按下快捷键才发现跑不起来：
 * 装没装、给没给执行权限、给没给通知权限，各一行，缺哪一项就在那一行上补。
 * allow-external-apps 从外面查不到，只能把那条命令摆出来让用户复制。
 */
@Composable
internal fun TermuxSheet(
    current: Action.Termux?,
    vm: ShortcutEditorViewModel,
    onConfirm: (Action.Termux) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = amColors
    val context = LocalContext.current
    var command by remember { mutableStateOf(current?.command.orEmpty()) }
    var title by remember { mutableStateOf(current?.title.orEmpty()) }
    var background by remember { mutableStateOf(current?.background ?: true) }

    var installed by remember { mutableStateOf(vm.termuxInstalled()) }
    var granted by remember { mutableStateOf(vm.termuxPermissionGranted()) }
    var canNotify by remember { mutableStateOf(vm.notificationsAllowed()) }
    var overlay by remember { mutableStateOf(vm.termuxOverlayGranted()) }
    // 系统对拒绝过两次的权限不再弹框，申请过一轮之后再点就直接送去应用详情页
    var asked by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        installed = vm.termuxInstalled()
        granted = vm.termuxPermissionGranted()
        canNotify = vm.notificationsAllowed()
        overlay = vm.termuxOverlayGranted()
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        asked = true
        granted = vm.termuxPermissionGranted()
        canNotify = vm.notificationsAllowed()
    }
    val requestPermissions: () -> Unit = {
        val wanted = buildList {
            if (!granted) add(TermuxBackend.PERMISSION)
            if (!canNotify && HardeningNotifier.requiresRuntimePermission) add(HardeningNotifier.permission)
        }
        if (asked || wanted.isEmpty()) {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } else {
            launcher.launch(wanted.toTypedArray())
        }
    }

    InputSheet(
        title = "Termux 命令",
        subtitle = "交给 Termux 执行，pkg 装的工具与 ~/ 下的脚本都能用。不需要 Shizuku。",
        confirmText = "设为 Termux 动作",
        confirmEnabled = command.isNotBlank(),
        footnote = if (background) {
            "先加载 ~/.bashrc 再执行，其中的函数与别名可用；工作目录为 Termux 主目录。跑完发一条通知：成功静默，失败提醒，正文是输出的最后几行"
        } else {
            "先加载 ~/.bashrc 再执行，其中的函数与别名可用；工作目录为 Termux 主目录。在 Termux 里新开一个会话，输出直接显示在终端里"
        },
        onConfirm = { onConfirm(Action.Termux(command.trim(), title.trim(), background)) },
        onDismiss = onDismiss,
    ) {
        TermuxRequirement(
            ok = installed,
            text = if (installed) "Termux 已安装" else "未安装 Termux · 请从 F-Droid 或 GitHub 安装",
        )
        TermuxRequirement(
            ok = granted,
            text = if (granted) "已授予执行权限" else "未授予 Termux 执行权限",
            action = if (installed && !granted) "去授权" else null,
            onAction = requestPermissions,
        )
        if (!background && installed) {
            // 缺的是 Termux 的权限，不是本应用的：按钮直接送到 Termux 那一页
            TermuxRequirement(
                ok = overlay == true,
                warnOnly = overlay == null,
                text = when (overlay) {
                    true -> "Termux 可显示在其他应用上层"
                    false -> "Termux 未获「显示在其他应用上层」权限 · 前台执行打不开终端"
                    null -> "无法确认 Termux 的「显示在其他应用上层」权限 · 前台执行需要它"
                },
                action = if (overlay != true) "去设置" else null,
                onAction = vm::openTermuxOverlaySettings,
            )
        }
        if (background) {
            TermuxRequirement(
                ok = canNotify,
                warnOnly = true,
                text = if (canNotify) "可以发送结果通知" else "通知被关闭 · 结果只记在日志里",
                action = if (!canNotify) "允许通知" else null,
                onAction = requestPermissions,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text("还需在 Termux 里执行一次：", style = AmType.secondary, color = c.inkMid)
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                TermuxBackend.PROPERTIES_HINT,
                style = AmType.data,
                color = c.ink,
                modifier = Modifier
                    .weight(1f)
                    .background(c.surfaceSunken, RoundedCornerShape(AmShape.key))
                    .padding(8.dp),
            )
            Spacer(Modifier.width(6.dp))
            AmSecondaryButton("复制", {
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("termux", TermuxBackend.PROPERTIES_HINT))
            })
        }
        Spacer(Modifier.height(AmSpace.s3))
        LabeledField("命令 · COMMAND", command, "例如 ~/bin/sync.sh 或 pkg upgrade -y") { command = it }
        Spacer(Modifier.height(AmSpace.s2))
        LabeledField("名称 · 可选", title, "列表与通知里显示的名字") { title = it }
        Spacer(Modifier.height(AmSpace.s2))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("后台执行", style = AmType.body, color = c.ink)
                Text(
                    if (background) "不打开 Termux，完成后通知结果" else "关闭 · 打开 Termux 新会话前台执行",
                    style = AmType.data,
                    color = c.inkFaint,
                )
            }
            AmSwitch(background, onCheckedChange = { background = it }, label = "后台执行")
        }
    }
}

@Composable
internal fun TermuxRequirement(
    ok: Boolean,
    text: String,
    warnOnly: Boolean = false,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    val c = amColors
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
        StatusDot(
            when {
                ok -> c.ok
                warnOnly -> c.warn
                else -> c.accent
            }
        )
        Text(text, style = AmType.data, color = if (ok) c.inkMid else c.ink, modifier = Modifier.weight(1f))
        if (action != null) AmSecondaryButton(action, onAction)
    }
}

@Composable
internal fun InputSheet(
    title: String,
    subtitle: String,
    confirmText: String,
    confirmEnabled: Boolean,
    footnote: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val c = amColors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.surface,
        shape = RoundedCornerShape(topStart = AmShape.sheet, topEnd = AmShape.sheet),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = AmSpace.screen)) {
            // Bound the form to the remaining sheet height; keep actions outside scrolling.
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(title, style = AmType.cardTitle, color = c.ink)
                Text(subtitle, style = AmType.secondary, color = c.inkMid)
                Spacer(Modifier.height(AmSpace.s3))
                content()
                Spacer(Modifier.height(AmSpace.s2))
                Text(footnote, style = AmType.data, color = c.inkFaint)
                Spacer(Modifier.height(AmSpace.s3))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s1)) {
                AmPrimaryButton(
                    confirmText,
                    onClick = onConfirm,
                    enabled = confirmEnabled,
                    modifier = Modifier.weight(1f),
                )
                AmSecondaryButton("取消", onDismiss)
            }
            Spacer(Modifier.height(AmSpace.s4))
        }
    }
}

@Composable
internal fun LabeledField(
    label: String,
    value: String,
    placeholder: String,
    secret: Boolean = false,
    keyboard: androidx.compose.ui.text.input.KeyboardType = androidx.compose.ui.text.input.KeyboardType.Text,
    onValueChange: (String) -> Unit,
) {
    val c = amColors
    Column {
        AmLabel(label)
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            placeholder = { Text(placeholder, style = AmType.secondary, color = c.inkFaint) },
            visualTransformation = if (secret) androidx.compose.ui.text.input.PasswordVisualTransformation()
            else androidx.compose.ui.text.input.VisualTransformation.None,
            keyboardOptions = if (secret) androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
            ) else androidx.compose.foundation.text.KeyboardOptions(keyboardType = keyboard),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AmShape.key + 2.dp),
        )
    }
}
