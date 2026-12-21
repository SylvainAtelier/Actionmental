package com.actionmental.ui.screens

import android.os.Environment
import android.text.format.DateUtils
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextOverflow
import com.actionmental.core.action.ActionResult
import com.actionmental.core.sync.SyncProgress
import com.actionmental.core.sync.SyncSummary
import com.actionmental.ui.i18n.AppTranslations
import com.actionmental.ui.i18n.appLanguage
import kotlinx.coroutines.delay
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.actionmental.core.action.Action
import com.actionmental.core.sync.StoragePaths
import com.actionmental.core.sync.SyncConfig
import com.actionmental.core.sync.SyncConflict
import com.actionmental.core.sync.SyncDirection
import com.actionmental.platform.sync.NasBrowser
import com.actionmental.platform.sync.NasHost
import com.actionmental.ui.ShortcutEditorViewModel
import com.actionmental.ui.components.AmChip
import com.actionmental.ui.components.AmLabel
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.components.AmSegmented
import com.actionmental.ui.components.AmSwitch
import com.actionmental.ui.components.IconBox
import com.actionmental.ui.components.amFocusRing
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.i18n.localize
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors
import kotlinx.coroutines.launch
import java.util.UUID

/** NAS 这一步走到了哪：找设备 → 登录 → 浏览选目录；编辑已有配置时先只给一行摘要。 */
private enum class NasStage { FIND, SIGN_IN, BROWSE, SUMMARY }

/**
 * 文件夹同步的配置表单，按三步排：NAS 目录 → 手机文件夹 → 同步方式。
 *
 * NAS 不让人手填：打开即在局域网里找设备，选中后只需填账户，共享与目录都是点出来的。
 * 找不到、列不出共享时才退回手动输入。不常改的选项收进「更多选项」，摘要一行看得到当前值。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FolderSyncSheet(
    current: Action.FolderSync?,
    vm: ShortcutEditorViewModel,
    onConfirm: (Action.FolderSync) -> Unit,
    onDismiss: () -> Unit,
) {
    val initial = current?.config
    val key = remember { initial?.key ?: UUID.randomUUID().toString() }

    var local by remember { mutableStateOf(initial?.localPath.orEmpty()) }
    var host by remember { mutableStateOf(initial?.host.orEmpty()) }
    var hostName by remember { mutableStateOf<String?>(null) }
    var share by remember { mutableStateOf(initial?.share.orEmpty()) }
    var remote by remember { mutableStateOf(initial?.remoteRoot.orEmpty()) }
    var user by remember { mutableStateOf(initial?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var direction by remember { mutableStateOf(initial?.direction ?: SyncDirection.UPLOAD) }
    var conflict by remember { mutableStateOf(initial?.conflict ?: SyncConflict.NEWER) }
    var deletes by remember { mutableStateOf(initial?.deletes ?: false) }
    var wifiOnly by remember { mutableStateOf(initial?.wifiOnly ?: true) }
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }

    var stage by remember { mutableStateOf(if (initial?.complete == true) NasStage.SUMMARY else NasStage.FIND) }
    var browser by remember { mutableStateOf<NasBrowser?>(null) }
    var connecting by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { browser?.let(vm::closeNas) } }

    var storageOk by remember { mutableStateOf(vm.syncStorageGranted()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { storageOk = vm.syncStorageGranted() }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            StoragePaths.fromDocumentId(
                DocumentsContract.getTreeDocumentId(uri),
                Environment.getExternalStorageDirectory().path,
            )?.let { local = it }
        }
    }

    val scope = rememberCoroutineScope()
    val hasSavedPassword = remember(key) { vm.syncHasPassword(key) }
    val needsPassword = user.isNotBlank() && password.isEmpty() && !hasSavedPassword

    fun dropBrowser() {
        browser?.let(vm::closeNas)
        browser = null
    }

    fun connect() {
        connecting = true
        connectError = null
        scope.launch {
            vm.openNas(host.trim(), user.trim(), password, key).fold(
                onSuccess = { dropBrowser(); browser = it; stage = NasStage.BROWSE },
                onFailure = { connectError = it.message; stage = NasStage.SIGN_IN },
            )
            connecting = false
        }
    }

    fun build() = SyncConfig(
        key = key,
        localPath = local.trim().trimEnd('/'),
        host = host.trim(),
        share = share.trim().trim('/', '\\'),
        remotePath = remote,
        username = user.trim(),
        port = initial?.port ?: 445,
        direction = direction,
        deletes = deletes,
        conflict = conflict,
        wifiOnly = wifiOnly,
        title = title.trim(),
    )

    InputSheet(
        title = "文件夹同步",
        subtitle = "手机上的文件夹与 NAS 共享目录（SMB）同步，按下快捷键即开始。",
        confirmText = "设为同步动作",
        confirmEnabled = build().complete && !needsPassword,
        footnote = "只比对大小与修改时间，不读文件内容；传输先写临时文件再换名，中断不会留下残缺文件。" +
            "同一时刻只跑一个同步。",
        onConfirm = {
            if (password.isNotEmpty()) vm.saveSyncPassword(key, password)
            onConfirm(Action.FolderSync(build()))
        },
        onDismiss = onDismiss,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 520.dp
            val runnable = build().complete && !needsPassword && storageOk
            // 已有的同步把状态放最上面：打开它多半是想看上次结果或再跑一次；新建的等填完再出现在末尾
            val statusOnTop = initial?.complete == true
            val status = @Composable {
                SyncStatusCard(vm, key, wide, enabled = runnable) { vm.syncNow(build(), password) }
            }
            Column {
                if (statusOnTop) {
                    status()
                    Spacer(Modifier.height(AmSpace.s4))
                }
                // --- ① NAS ---------------------------------------------------------
                StepHeader(1, "NAS 目录", done = stage == NasStage.SUMMARY || (stage == NasStage.BROWSE && share.isNotBlank()))
                when (stage) {
                    NasStage.FIND -> NasFinder(vm) { picked ->
                        if (picked.address != host) { share = ""; remote = "" }
                        host = picked.address
                        hostName = picked.name
                        connectError = null
                        stage = NasStage.SIGN_IN
                    }
                    NasStage.SIGN_IN -> NasSignIn(
                        host = host,
                        hostName = hostName,
                        user = user,
                        password = password,
                        hasSavedPassword = hasSavedPassword,
                        wide = wide,
                        connecting = connecting,
                        error = connectError,
                        onUser = { user = it; connectError = null },
                        onPassword = { password = it; connectError = null },
                        onConnect = ::connect,
                        onChangeHost = { dropBrowser(); stage = NasStage.FIND },
                    )
                    NasStage.BROWSE -> browser?.let { nas ->
                        NasFolderPicker(
                            vm = vm,
                            browser = nas,
                            host = hostName ?: host,
                            user = user,
                            share = share,
                            path = remote,
                            wide = wide,
                            onShare = { share = it; remote = "" },
                            onPath = { remote = it },
                            onSignOut = { dropBrowser(); password = ""; stage = NasStage.SIGN_IN },
                        )
                    }
                    NasStage.SUMMARY -> SummaryRow(
                        icon = Icons.Outlined.Dns,
                        title = build().remoteLabel,
                        subtitle = if (user.isBlank()) "访客" else user,
                        action = if (connecting) "连接中…" else "更改",
                        enabled = !connecting,
                    ) {
                        stage = NasStage.SIGN_IN
                        if (!needsPassword) connect()
                    }
                }
                Spacer(Modifier.height(AmSpace.s4))

                // --- ② 手机文件夹 --------------------------------------------------
                StepHeader(2, "手机文件夹", done = local.isNotBlank() && storageOk)
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        LabeledField("本地文件夹", local, "/storage/emulated/0/Documents/notes") { local = it }
                    }
                    Spacer(Modifier.width(AmSpace.s1))
                    AmSecondaryButton("选择", { picker.launch(null) }, icon = Icons.Outlined.Folder)
                }
                if (!storageOk) {
                    Spacer(Modifier.height(AmSpace.s1))
                    TermuxRequirement(
                        ok = false,
                        text = "需要「所有文件访问」才能读写这个文件夹",
                        action = "去授权",
                        onAction = vm::openSyncStorageSettings,
                    )
                }
                Spacer(Modifier.height(AmSpace.s4))

                // --- ③ 同步方式 ----------------------------------------------------
                StepHeader(3, "同步方式", done = false, showState = false)
                AmSegmented(
                    options = SyncDirection.entries.map { it.label },
                    selectedIndex = direction.ordinal,
                ) { index ->
                    direction = SyncDirection.entries[index]
                    if (direction == SyncDirection.BOTH && conflict == SyncConflict.OVERWRITE) conflict = SyncConflict.NEWER
                }
                Spacer(Modifier.height(4.dp))
                Hint(
                    when (direction) {
                        SyncDirection.UPLOAD -> "手机 → NAS · 以手机为准，NAS 跟上来"
                        SyncDirection.DOWNLOAD -> "NAS → 手机 · 以 NAS 为准，手机跟上来"
                        SyncDirection.BOTH -> "两边的改动互相合并 · 靠上次同步的记录判断谁改了、谁删了"
                    }
                )
                Spacer(Modifier.height(AmSpace.s2))
                MoreOptions(
                    summary = listOf(
                        conflict.label,
                        if (deletes) "同步删除" else "不删除",
                        if (wifiOnly) "仅 Wi-Fi" else "任何网络",
                    ).joinToString(" · "),
                ) {
                    AmLabel("两边同名但内容不同 · ON CONFLICT")
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SyncConflict.entries
                            .filter { it != SyncConflict.OVERWRITE || direction != SyncDirection.BOTH }
                            .forEach { option -> AmChip(option.label, conflict == option) { conflict = option } }
                    }
                    Hint(
                        when (conflict) {
                            SyncConflict.NEWER -> "修改时间较新的那份留下，覆盖较旧的"
                            SyncConflict.OVERWRITE -> "无条件用源端覆盖目的端"
                            SyncConflict.KEEP_BOTH -> "覆盖前先把旧的改名为「名称 (冲突 时间)」留着，谁的都不丢"
                            SyncConflict.SKIP -> "这个文件不动，只在结果里计一次冲突"
                        }
                    )
                    Spacer(Modifier.height(AmSpace.s2))
                    val deleteRow = @Composable { m: Modifier ->
                        SwitchRow(
                            "同步删除",
                            when {
                                !deletes -> "关闭 · 只新增与更新，从不删除任何文件"
                                direction == SyncDirection.UPLOAD -> "开启 · 手机上没有的文件，会从 NAS 上删除"
                                direction == SyncDirection.DOWNLOAD -> "开启 · NAS 上没有的文件，会从手机上删除"
                                else -> "开启 · 一边删除的文件，下次同步会在另一边一并删除"
                            },
                            deletes,
                            warn = deletes,
                            modifier = m,
                        ) { deletes = it }
                    }
                    val wifiRow = @Composable { m: Modifier ->
                        SwitchRow(
                            "仅 Wi-Fi",
                            if (wifiOnly) "移动数据下不同步，省流量" else "任何网络下都会同步",
                            wifiOnly,
                            modifier = m,
                        ) { wifiOnly = it }
                    }
                    if (wide) {
                        Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s3)) {
                            deleteRow(Modifier.weight(1f))
                            wifiRow(Modifier.weight(1f))
                        }
                    } else {
                        deleteRow(Modifier)
                        wifiRow(Modifier)
                    }
                    Spacer(Modifier.height(AmSpace.s2))
                    LabeledField("名称 · 可选", title, "列表与通知里显示的名字") { title = it }
                }
                if (!statusOnTop && runnable) {
                    Spacer(Modifier.height(AmSpace.s4))
                    status()
                }
            }
        }
    }
}

// --- 运行状态 ------------------------------------------------------------------

/**
 * 这条同步此刻在做什么：进行中给进度条、百分比、明细、正在传的文件和取消；
 * 闲着时给上次的结论和「立即同步」。数据与顶部提示、通知同源，三处看到的一样。
 */
@Composable
private fun SyncStatusCard(
    vm: ShortcutEditorViewModel,
    key: String,
    wide: Boolean,
    enabled: Boolean,
    onRun: () -> ActionResult,
) {
    val c = amColors
    val lang = appLanguage
    val t: (String) -> String = { AppTranslations.translate(it, lang) }
    val running by vm.syncRunning.collectAsState()
    val last by vm.syncLast.collectAsState()
    var startError by remember { mutableStateOf<String?>(null) }
    val mine = running?.takeIf { it.config.key == key }
    val shape = RoundedCornerShape(AmShape.card)

    Column(
        Modifier
            .fillMaxWidth()
            .background(c.surfaceSunken, shape)
            .border(1.dp, c.line, shape)
            .padding(AmSpace.s3),
    ) {
        if (mine != null) {
            val p = mine.progress
            val fraction = p.fraction
            var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(mine.startedAt) {
                while (true) {
                    now = System.currentTimeMillis()
                    delay(1_000)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = c.ink)
                Spacer(Modifier.width(AmSpace.s2))
                Column(Modifier.weight(1f)) {
                    // 读屏只在阶段变化时播报，不每秒念一遍数字
                    Text(
                        when {
                            p.phase == SyncProgress.Phase.CONNECTING -> "正在连接 NAS…"
                            p.scanning -> "正在比对并同步"
                            else -> "正在同步"
                        },
                        style = AmType.body,
                        color = c.ink,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Text(SyncSummary.seconds(now - mine.startedAt), style = AmType.data, color = c.inkMuted)
                }
                if (fraction != null) {
                    Text(SyncSummary.percent(fraction), style = AmType.cardTitle, color = c.ink)
                }
            }
            Spacer(Modifier.height(AmSpace.s2))
            val barModifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
            if (fraction != null) {
                val shown by animateFloatAsState(fraction, label = "sync-progress")
                LinearProgressIndicator(
                    progress = { shown },
                    modifier = barModifier,
                    color = c.ink,
                    trackColor = c.line,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            } else {
                LinearProgressIndicator(modifier = barModifier, color = c.ink, trackColor = c.line, gapSize = 0.dp)
            }
            Spacer(Modifier.height(AmSpace.s1))
            Text(SyncSummary.progress(p, mine.bytesPerSecond, t), style = AmType.data, color = c.ink)
            SyncSummary.breakdown(p, t).takeIf { it.isNotEmpty() }?.let {
                Text(it, style = AmType.data, color = c.inkMid)
            }
            if (p.current.isNotEmpty()) {
                // 路径原样显示，不过翻译；长路径从中间省略，留住文件名
                androidx.compose.material3.Text(
                    p.current,
                    style = AmType.data,
                    color = c.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
            Spacer(Modifier.height(AmSpace.s2))
            AmSecondaryButton("取消同步", vm::cancelSync, modifier = if (wide) Modifier else Modifier.fillMaxWidth())
            return@Column
        }

        val done = last[key]
        val other = running
        val summary = @Composable { m: Modifier ->
            Row(m, verticalAlignment = Alignment.CenterVertically) {
                val ok = done?.report?.succeeded
                Icon(
                    when (ok) {
                        true -> Icons.Outlined.CheckCircle
                        false -> Icons.Outlined.ErrorOutline
                        null -> Icons.Outlined.Sync
                    },
                    contentDescription = null,
                    tint = when (ok) {
                        true -> c.ok
                        false -> c.accent
                        null -> c.inkMid
                    },
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(AmSpace.s2))
                Column(Modifier.weight(1f)) {
                    if (done == null) {
                        Text("本次还没有运行过", style = AmType.body, color = c.ink)
                        Text("进度会显示在这里、屏幕顶部和通知栏", style = AmType.data, color = c.inkMuted)
                    } else {
                        val time = DateUtils.formatDateTime(LocalContext.current, done.at, DateUtils.FORMAT_SHOW_TIME)
                        Text(t("上次同步") + " · " + time, style = AmType.body, color = c.ink)
                        Text(
                            listOf(SyncSummary.line(done.report, t), SyncSummary.meta(done.report))
                                .filter { it.isNotEmpty() }
                                .joinToString(" · "),
                            style = AmType.data,
                            color = if (done.report.succeeded) c.inkMid else c.accent,
                        )
                        SyncSummary.failures(done.report, limit = 3, t = t).takeIf { it.isNotEmpty() }?.let {
                            androidx.compose.material3.Text(it, style = AmType.data, color = c.inkMuted)
                        }
                    }
                }
            }
        }
        val button = @Composable { m: Modifier ->
            AmSecondaryButton(
                "立即同步",
                onClick = {
                    startError = (onRun() as? ActionResult.Failed)?.let { t(it.message) }
                },
                enabled = enabled && other == null,
                accent = true,
                icon = Icons.Outlined.Sync,
                modifier = m,
            )
        }
        if (wide) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                summary(Modifier.weight(1f))
                Spacer(Modifier.width(AmSpace.s2))
                button(Modifier)
            }
        } else {
            summary(Modifier)
            Spacer(Modifier.height(AmSpace.s2))
            button(Modifier.fillMaxWidth())
        }
        when {
            other != null -> Hint("另一个同步正在进行 · " + other.config.displayName, Modifier.padding(top = 4.dp))
            !enabled -> Hint("填完 NAS 目录与手机文件夹、允许文件访问后才能运行", Modifier.padding(top = 4.dp))
        }
        startError?.let { Hint("✗ $it", Modifier.padding(top = 4.dp), color = c.accent) }
    }
}

// --- ① 找设备 ----------------------------------------------------------------

@Composable
private fun NasFinder(vm: ShortcutEditorViewModel, onPick: (NasHost) -> Unit) {
    val c = amColors
    val found = remember { mutableStateListOf<NasHost>() }
    var scanning by remember { mutableStateOf(true) }
    var round by remember { mutableIntStateOf(0) }
    var manual by remember { mutableStateOf("") }

    LaunchedEffect(round) {
        scanning = true
        try {
            vm.discoverNas().collect { host ->
                val at = found.indexOfFirst { it.address == host.address }
                when {
                    at < 0 -> found.add(host)
                    found[at].name == null && host.name != null -> found[at] = host
                }
            }
        } finally {
            scanning = false
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.defaultMinSize(minHeight = AmSpace.rowMin)) {
        if (scanning) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.inkMid)
            Spacer(Modifier.width(AmSpace.s1))
        }
        Text(
            when {
                scanning -> "正在局域网里查找 NAS…"
                found.isEmpty() -> "没找到 · 确认手机与 NAS 在同一 Wi-Fi，或在下面直接输入地址"
                else -> "找到 " + found.size + " 台 NAS · 点选继续"
            },
            style = AmType.secondary,
            color = c.inkMid,
            modifier = Modifier.weight(1f),
        )
        if (!scanning) {
            IconButton(onClick = { found.clear(); round++ }) {
                Icon(Icons.Outlined.Refresh, contentDescription = localize("重新查找"), tint = c.inkMid)
            }
        }
    }
    found.forEach { nas ->
        SelectRow(
            icon = Icons.Outlined.Dns,
            title = nas.name ?: nas.address,
            subtitle = if (nas.name != null) nas.address else "SMB",
        ) { onPick(nas) }
    }
    Spacer(Modifier.height(AmSpace.s1))
    Row(verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            LabeledField(
                "或直接输入地址",
                manual,
                "192.168.1.10、nas.local 或 VPN 地址",
                keyboard = KeyboardType.Uri,
            ) { manual = it }
        }
        Spacer(Modifier.width(AmSpace.s1))
        AmSecondaryButton("下一步", { onPick(NasHost(manual.trim(), null)) }, enabled = manual.isNotBlank())
    }
}

// --- ① 登录 ------------------------------------------------------------------

@Composable
private fun NasSignIn(
    host: String,
    hostName: String?,
    user: String,
    password: String,
    hasSavedPassword: Boolean,
    wide: Boolean,
    connecting: Boolean,
    error: String?,
    onUser: (String) -> Unit,
    onPassword: (String) -> Unit,
    onConnect: () -> Unit,
    onChangeHost: () -> Unit,
) {
    val c = amColors
    SummaryRow(Icons.Outlined.Dns, hostName ?: host, if (hostName != null) host else null, "更换", onClick = onChangeHost)
    Spacer(Modifier.height(AmSpace.s1))
    val userField = @Composable { m: Modifier ->
        Column(m) { LabeledField("用户名 · 留空为访客", user, "NAS 上的账户") { onUser(it) } }
    }
    val passwordField = @Composable { m: Modifier ->
        Column(m) {
            PasswordField(
                password,
                if (hasSavedPassword) "已保存 · 留空则沿用" else "只加密保存在本机",
                enabled = user.isNotBlank(),
                onDone = onConnect,
                onValueChange = onPassword,
            )
        }
    }
    if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(AmSpace.s2)) {
            userField(Modifier.weight(1f))
            passwordField(Modifier.weight(1f))
        }
    } else {
        userField(Modifier)
        Spacer(Modifier.height(AmSpace.s1))
        passwordField(Modifier)
    }
    Spacer(Modifier.height(AmSpace.s2))
    val missingPassword = user.isNotBlank() && password.isEmpty() && !hasSavedPassword
    AmSecondaryButton(
        if (connecting) "连接中…" else if (user.isBlank()) "以访客身份连接" else "连接并列出共享",
        onClick = onConnect,
        enabled = !connecting && !missingPassword,
        accent = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (error != null) {
        Spacer(Modifier.height(4.dp))
        // 结论既用颜色也用符号，原因原样给 —— 要照着它去改
        Text("✗ $error", style = AmType.data, color = c.accent)
    }
}

// --- ① 选共享与目录 -----------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NasFolderPicker(
    vm: ShortcutEditorViewModel,
    browser: NasBrowser,
    host: String,
    user: String,
    share: String,
    path: String,
    wide: Boolean,
    onShare: (String) -> Unit,
    onPath: (String) -> Unit,
    onSignOut: () -> Unit,
) {
    val c = amColors
    val scope = rememberCoroutineScope()
    var shares by remember(browser) { mutableStateOf<Result<List<String>>?>(null) }
    var manualShare by remember { mutableStateOf("") }
    var folders by remember { mutableStateOf<Result<List<String>>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var newFolder by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(browser) {
        val result = vm.nasShares(browser)
        shares = result
        // 只有一个共享时不必让人再点一下
        result.getOrNull()?.singleOrNull()?.let { if (share.isBlank()) onShare(it) }
    }
    LaunchedEffect(browser, share, path, reload) {
        folders = null
        if (share.isNotBlank()) folders = vm.nasFolders(browser, share, path)
    }

    SummaryRow(Icons.Outlined.Dns, host, if (user.isBlank()) "访客" else user, "切换账户", onClick = onSignOut)
    Spacer(Modifier.height(AmSpace.s1))

    AmLabel("共享 · SHARE")
    Spacer(Modifier.height(4.dp))
    when (val list = shares) {
        null -> Loading("正在读取共享列表…")
        else -> list.fold(
            onSuccess = { names ->
                if (names.isEmpty()) Hint("这个账户看不到任何共享 · 检查 NAS 上的共享权限")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    names.forEach { name -> AmChip(name, share == name) { onShare(name) } }
                    if (share.isNotBlank() && share !in names) AmChip(share, true) {}
                }
            },
            onFailure = { e ->
                Hint("列不出共享（" + (e.message ?: "") + "）· 直接输入共享名")
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) { LabeledField("共享名", manualShare, "例如 Public") { manualShare = it } }
                    Spacer(Modifier.width(AmSpace.s1))
                    AmSecondaryButton("打开", { onShare(manualShare.trim().trim('/', '\\')) }, enabled = manualShare.isNotBlank())
                }
            },
        )
    }
    if (share.isBlank()) return

    Spacer(Modifier.height(AmSpace.s2))
    AmLabel("目录 · FOLDER")
    Spacer(Modifier.height(4.dp))
    Breadcrumb(share, path, onPath)
    Spacer(Modifier.height(4.dp))
    val shape = RoundedCornerShape(AmShape.key + 2.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = if (wide) 320.dp else 264.dp)
            .border(1.dp, c.line, shape)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AmSpace.s1),
    ) {
        when (val list = folders) {
            null -> Loading("正在读取…")
            else -> list.fold(
                onSuccess = { names ->
                    if (names.isEmpty()) {
                        Hint("没有子文件夹", Modifier.padding(vertical = AmSpace.s2))
                    }
                    names.forEach { name ->
                        SelectRow(Icons.Outlined.Folder, name, null) {
                            onPath(if (path.isEmpty()) name else "$path/$name")
                        }
                    }
                },
                onFailure = { e -> Hint("✗ " + (e.message ?: ""), Modifier.padding(vertical = AmSpace.s2), color = c.accent) },
            )
        }
    }
    Spacer(Modifier.height(AmSpace.s1))
    val target = newFolder
    if (target == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                AmLabel("同步到")
                Text("/" + listOf(share, path).filter { it.isNotEmpty() }.joinToString("/"), style = AmType.body, color = c.ink)
            }
            AmSecondaryButton("新建", { newFolder = "" }, icon = Icons.Outlined.CreateNewFolder)
        }
    } else {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) { LabeledField("新文件夹名", target, "建在当前目录下") { newFolder = it } }
            Spacer(Modifier.width(AmSpace.s1))
            AmSecondaryButton(
                "创建",
                {
                    val name = target.trim().trim('/', '\\')
                    val full = if (path.isEmpty()) name else "$path/$name"
                    scope.launch {
                        vm.nasMkdir(browser, share, full).onSuccess { newFolder = null; onPath(full) }
                            .onFailure { folders = Result.failure(it); newFolder = null }
                    }
                },
                enabled = target.isNotBlank(),
            )
        }
    }
}

@Composable
private fun Breadcrumb(share: String, path: String, onPath: (String) -> Unit) {
    val c = amColors
    val parts = path.split('/').filter { it.isNotEmpty() }
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crumb(share, current = parts.isEmpty()) { onPath("") }
        parts.forEachIndexed { index, part ->
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = c.inkFaint,
                modifier = Modifier.size(16.dp),
            )
            Crumb(part, current = index == parts.lastIndex) { onPath(parts.take(index + 1).joinToString("/")) }
        }
    }
}

@Composable
private fun Crumb(text: String, current: Boolean, onClick: () -> Unit) {
    val c = amColors
    val shape = RoundedCornerShape(AmShape.key)
    Box(
        Modifier
            .defaultMinSize(minHeight = 40.dp)
            .clip(shape)
            .amFocusRing(shape)
            .clickable(enabled = !current, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AmType.secondary, color = if (current) c.ink else c.inkMuted, maxLines = 1)
    }
}

// --- 小部件 --------------------------------------------------------------------

/** 步骤标题：序号圈在完成时换成对勾，读屏读成标题。 */
@Composable
private fun StepHeader(number: Int, title: String, done: Boolean, showState: Boolean = true) {
    val c = amColors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(bottom = AmSpace.s1).semantics(mergeDescendants = true) { heading() },
    ) {
        Box(
            Modifier
                .size(24.dp)
                .background(if (done && showState) c.ok else c.ink, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (done && showState) {
                Icon(Icons.Outlined.Check, contentDescription = localize("已完成"), tint = c.bgScreen, modifier = Modifier.size(16.dp))
            } else {
                androidx.compose.material3.Text(number.toString(), style = AmType.label, color = c.bgScreen)
            }
        }
        Spacer(Modifier.width(AmSpace.s1))
        Text(title, style = AmType.cardTitle, color = c.ink)
    }
}

/** 已选定的一项：图标 + 两行字 + 右侧改动入口。 */
@Composable
private fun SummaryRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    action: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val c = amColors
    val shape = RoundedCornerShape(AmShape.key + 2.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .background(c.surfaceSunken, shape)
            .padding(start = AmSpace.s2, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = c.inkMid, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(AmSpace.s2))
        Column(Modifier.weight(1f)) {
            Text(title, style = AmType.body, color = c.ink)
            if (subtitle != null) Text(subtitle, style = AmType.data, color = c.inkMuted)
        }
        AmSecondaryButton(action, onClick, enabled = enabled)
    }
}

/** 列表里可点进去的一行：整行是触控区域，高度不小于 48dp。 */
@Composable
private fun SelectRow(icon: ImageVector, title: String, subtitle: String?, onClick: () -> Unit) {
    val c = amColors
    val shape = RoundedCornerShape(AmShape.key)
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = AmSpace.rowMin)
            .clip(shape)
            .amFocusRing(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBox(icon)
        Spacer(Modifier.width(AmSpace.s2))
        Column(Modifier.weight(1f)) {
            Text(title, style = AmType.body, color = c.ink)
            if (subtitle != null) Text(subtitle, style = AmType.data, color = c.inkMuted)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = c.inkFaint)
    }
}

/** 渐进展开：收起时一行摘要说清当前值。 */
@Composable
private fun MoreOptions(summary: String, content: @Composable () -> Unit) {
    val c = amColors
    var open by remember { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "more-options")
    val shape = RoundedCornerShape(AmShape.key)
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = AmSpace.rowMin)
            .clip(shape)
            .amFocusRing(shape)
            .toggleable(open, role = Role.Switch) { open = it },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("更多选项", style = AmType.body, color = c.ink)
            if (!open) Text(summary, style = AmType.data, color = c.inkMuted)
        }
        Icon(Icons.Outlined.ExpandMore, contentDescription = null, tint = c.inkMid, modifier = Modifier.rotate(turn))
    }
    AnimatedVisibility(open) {
        Column(Modifier.padding(top = AmSpace.s1)) { content() }
    }
}

/** 整行都能点的开关行。 */
@Composable
private fun SwitchRow(
    title: String,
    hint: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    warn: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    val c = amColors
    Row(
        modifier
            .defaultMinSize(minHeight = AmSpace.rowMin)
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = AmType.body, color = c.ink)
            Text(hint, style = AmType.data, color = if (warn) c.warn else c.inkFaint)
        }
        Spacer(Modifier.width(AmSpace.s1))
        AmSwitch(checked, onCheckedChange = null, label = title)
    }
}

@Composable
internal fun PasswordField(
    value: String,
    placeholder: String,
    enabled: Boolean,
    onDone: () -> Unit,
    label: String = "密码",
    onValueChange: (String) -> Unit,
) {
    val c = amColors
    var visible by remember { mutableStateOf(false) }
    AmLabel(label)
    Spacer(Modifier.height(4.dp))
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        placeholder = { Text(if (enabled) placeholder else "访客无需密码", style = AmType.secondary, color = c.inkFaint) },
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = androidx.compose.ui.text.input.ImeAction.Go),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { onDone() }),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, enabled = enabled) {
                Icon(
                    if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    contentDescription = localize(if (visible) "隐藏密码" else "显示密码"),
                    tint = c.inkMid,
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AmShape.key + 2.dp),
    )
}

@Composable
private fun Loading(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.defaultMinSize(minHeight = AmSpace.rowMin)) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = amColors.inkMid)
        Spacer(Modifier.width(AmSpace.s1))
        Text(text, style = AmType.secondary, color = amColors.inkMid)
    }
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier, color: androidx.compose.ui.graphics.Color = amColors.inkFaint) {
    Text(text, style = AmType.data, color = color, modifier = modifier)
}
