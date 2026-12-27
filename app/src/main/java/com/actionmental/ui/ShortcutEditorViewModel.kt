package com.actionmental.ui

import android.app.Application
import android.view.KeyEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.actionmental.AppGraph
import com.actionmental.core.action.Action
import com.actionmental.core.key.KeyCatalog
import com.actionmental.core.key.KeyCombo
import com.actionmental.core.shortcut.AppScope
import com.actionmental.core.shortcut.DeviceScope
import com.actionmental.core.shortcut.SaveOutcome
import com.actionmental.core.shortcut.Shortcut
import com.actionmental.core.shortcut.ShortcutConflict
import com.actionmental.platform.PackageBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 快捷键编辑 / 录制 / 冲突确认。
 *
 * 录制期间由 [com.actionmental.core.key.KeyPipeline] 吞掉事件，
 * 因此不存在「录制时误触发原快捷键」的情况（PRD 4.3 / 37）。
 * 手动改键走的是同一个 [Draft.combo]，录制与手选之后的状态完全一致。
 */
class ShortcutEditorViewModel(application: Application) : AndroidViewModel(application) {

    private val graph = AppGraph.get(application)
    private val repository = graph.shortcutRepository

    data class Draft(
        val id: String,
        val combo: KeyCombo? = null,
        /** 新建时为 null：动作必须由用户明确选一次，不给默认值（PRD 26 的同一条原则）。 */
        val action: Action? = null,
        val label: String = "",
        val enabled: Boolean = true,
        val deviceScope: DeviceScope = DeviceScope.ALL,
        val appScope: AppScope = AppScope.GLOBAL,
        val isNew: Boolean = true,
        val createdAt: Long = 0L,
    )

    private val _draft = MutableStateFlow(Draft(id = repository.newId()))
    val draft: StateFlow<Draft> = _draft.asStateFlow()

    private val _conflict = MutableStateFlow<ShortcutConflict?>(null)
    val conflict: StateFlow<ShortcutConflict?> = _conflict.asStateFlow()

    val recording = graph.pipeline.recording

    /** Termux 动作的前提。都不是流：编辑页回到前台时重查一次（用户可能刚从设置页回来）。 */
    fun termuxInstalled(): Boolean = graph.termux.installed()
    fun termuxPermissionGranted(): Boolean = graph.termux.permissionGranted()
    fun notificationsAllowed(): Boolean = graph.notifier.canNotify()
    fun termuxOverlayGranted(): Boolean? = graph.termux.overlayGranted()
    fun openTermuxOverlaySettings() {
        runCatching { getApplication<Application>().startActivity(graph.termux.overlaySettingsIntent()) }
    }

    /** 文件夹同步的前提与动作。密码只经这里进 Keystore，不进草稿，也就不进 DataStore 与配置导出。 */
    fun syncStorageGranted(): Boolean = graph.syncBackend.storageGranted()
    fun openSyncStorageSettings() {
        runCatching { getApplication<Application>().startActivity(graph.syncBackend.storageSettingsIntent()) }
    }
    fun syncHasPassword(key: String): Boolean = graph.syncBackend.hasPassword(key)
    fun saveSyncPassword(key: String, password: String) = graph.syncBackend.savePassword(key, password)
    val syncRunning get() = graph.syncBackend.state
    val syncLast get() = graph.syncBackend.last

    /** 配置页里的「立即同步」：先存下新输入的密码，再走和快捷键同一条启动路径。 */
    fun syncNow(config: com.actionmental.core.sync.SyncConfig, password: String): com.actionmental.core.action.ActionResult {
        if (password.isNotEmpty()) graph.syncBackend.savePassword(config.key, password)
        return graph.syncBackend.start(config)
    }

    fun cancelSync() = graph.syncBackend.cancel()

    fun discoverNas() = graph.syncBackend.discover()
    suspend fun openNas(host: String, username: String, password: String, key: String) =
        runCatching { graph.syncBackend.openBrowser(host, username, password, key) }

    suspend fun nasShares(browser: com.actionmental.platform.sync.NasBrowser) = nas { browser.shares() }
    suspend fun nasFolders(browser: com.actionmental.platform.sync.NasBrowser, share: String, path: String) =
        nas { browser.folders(share, path) }
    suspend fun nasMkdir(browser: com.actionmental.platform.sync.NasBrowser, share: String, path: String) =
        nas { browser.mkdir(share, path) }

    private suspend fun <T> nas(block: () -> T): Result<T> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        runCatching(block).recoverCatching { throw IllegalStateException(com.actionmental.platform.sync.SmbConnection.describe(it), it) }
    }

    /** 关连接要走网络，不能放在组合退出的主线程上。 */
    fun closeNas(browser: com.actionmental.platform.sync.NasBrowser) {
        viewModelScope.launch(Dispatchers.IO) { browser.close() }
    }

    /** ADB 网络调试的前提。编辑页每次回到前台都重读一遍：用户可能刚去开发者选项里开了无线调试。 */
    fun adbRootAvailable(): Boolean = graph.adbTcpip.rootAvailable()
    fun adbShizukuUsable(): Boolean = graph.adbTcpip.shizukuUsable()
    fun adbWirelessEnabled(): Boolean? = graph.adbTcpip.wirelessEnabled()
    fun adbPaired(): Boolean = graph.adbTcpip.paired()
    suspend fun checkAdb(): Result<String> = graph.adbTcpip.check()
    fun wifiAddress(): String? = graph.connectIpv4()
    fun openDeveloperOptions() {
        runCatching {
            getApplication<Application>().startActivity(
                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /** 应用清单：选择器打开时才去要（[ensureApps]），之前没有人为它付钱。 */
    val apps: StateFlow<List<PackageBackend.InstalledApp>> = graph.appCatalog.apps
    val appsLoading: StateFlow<Boolean> = graph.appCatalog.loading

    fun ensureApps() = graph.appCatalog.warmUp()

    private val _activities = MutableStateFlow<Map<String, List<PackageBackend.ActivityEntry>>>(emptyMap())

    /** 已加载的 Activity 清单，按包名索引。没有的键表示「还没查」。 */
    val activities: StateFlow<Map<String, List<PackageBackend.ActivityEntry>>> = _activities.asStateFlow()

    /**
     * 「编辑结束，请关闭本页」的一次性事件。
     *
     * 这里必须是 replay = 0 的 SharedFlow 而不是 StateFlow：本 ViewModel 挂在 Activity 上，
     * 关闭编辑页并不会销毁它。若用 StateFlow 保存「已保存的快捷键」，下次打开编辑页时
     * 首帧读到的仍是上一轮的非空值，页面会立刻自我关闭——表现为第一次点击列表项或
     * 「录制」按钮时界面一闪即退，第二次才进得去。
     */
    private val _closeRequests = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    val closeRequests: SharedFlow<Unit> = _closeRequests.asSharedFlow()

    /** 装了新应用之后重新扫描；顺带丢掉 Activity 缓存，避免读到旧入口。 */
    fun refreshApps() {
        _activities.value = emptyMap()
        graph.appCatalog.invalidate()
    }

    /** 展开某个应用时才查它的 Activity；结果进缓存，再次展开是瞬时的。 */
    fun loadActivities(packageName: String) {
        if (_activities.value.containsKey(packageName)) return
        viewModelScope.launch {
            val loaded = graph.appCatalog.activitiesOf(packageName)
            _activities.update { it + (packageName to loaded) }
        }
    }

    /** [entry] 为 null 表示默认启动入口。 */
    fun launchAction(app: PackageBackend.InstalledApp, entry: PackageBackend.ActivityEntry?): Action.LaunchApp {
        val specific = entry?.takeUnless { it.isDefaultEntry }
        return Action.LaunchApp(
            packageName = app.packageName,
            activity = specific?.className,
            appLabel = app.label,
            activityLabel = specific?.label.orEmpty(),
        )
    }

    /** API 请求。密钥只经这里进 Keystore，和 NAS 密码一样不进草稿。 */
    fun newHttpId(): String = java.util.UUID.randomUUID().toString()
    fun httpHasKey(request: Action.HttpRequest): Boolean = graph.httpBackend.hasKey(request)
    fun saveHttpKey(request: Action.HttpRequest, key: String) = graph.httpBackend.saveKey(request, key)
    suspend fun testHttp(request: Action.HttpRequest, input: String, typedKey: String) =
        graph.httpBackend.fetch(request, input.ifBlank { null }, typedKey)

    // --- 编排 ---------------------------------------------------------------
    //
    // 步骤表单就是主动作的那几张；[stepSlot] 不为空时，表单确认的结果落到这一步，而不是快捷键本身。

    private val _steps = MutableStateFlow<List<Action>?>(null)

    /** 编排弹层里正在编辑的步骤；弹层没开时为 null。 */
    val steps: StateFlow<List<Action>?> = _steps.asStateFlow()

    private val _stepSlot = MutableStateFlow<Int?>(null)

    /** 正在编辑第几步；等于步骤数表示新加一步。 */
    val stepSlot: StateFlow<Int?> = _stepSlot.asStateFlow()

    fun editSequence() {
        _steps.value = (_draft.value.action as? Action.Sequence)?.steps.orEmpty()
    }

    fun editStep(index: Int) {
        _stepSlot.value = index
    }

    fun leaveStep() {
        _stepSlot.value = null
    }

    fun moveStep(index: Int, by: Int) = _steps.update { steps ->
        val target = index + by
        if (steps == null || target !in steps.indices) steps
        else steps.toMutableList().apply { add(target, removeAt(index)) }
    }

    fun removeStep(index: Int) = _steps.update { steps -> steps?.filterIndexed { i, _ -> i != index } }

    fun confirmSequence() {
        val steps = _steps.value ?: return
        closeSequence()
        setAction(Action.Sequence(steps))
    }

    fun closeSequence() {
        _steps.value = null
        _stepSlot.value = null
    }

    /** @param id 传 null 表示新建。 */
    fun load(id: String?, presetCombo: KeyCombo? = null) {
        val existing = id?.let { repository.find(it) }
        _draft.value = if (existing != null) {
            Draft(
                id = existing.id,
                combo = existing.combo,
                action = existing.action,
                label = existing.label,
                enabled = existing.enabled,
                deviceScope = existing.deviceScope,
                appScope = existing.appScope,
                isNew = false,
                createdAt = existing.createdAt,
            )
        } else {
            Draft(id = repository.newId(), combo = presetCombo)
        }
        _conflict.value = null
        closeSequence()
        pinAfterSave = false
    }

    fun startRecording() {
        _recordingSendKey.value = false
        graph.pipeline.startRecording()
    }

    fun cancelRecording() {
        _recordingSendKey.value = false
        graph.pipeline.cancelRecording()
    }

    /** 录制得到的组合键落到草稿上：快捷键本身，或者「发送组合键」弹层里的目标键。 */
    fun acceptRecorded() {
        val combo = graph.pipeline.recording.value?.combo ?: return
        if (_recordingSendKey.value) _sendKeyCombo.value = combo
        else _draft.value = _draft.value.copy(combo = combo)
        cancelRecording()
    }

    // --- 发送组合键的目标键 -------------------------------------------------
    //
    // 和快捷键共用同一个录制入口（管线同一时刻只录一样东西），只是录到的结果落在这里。

    private val _recordingSendKey = MutableStateFlow(false)

    /** 正在录的是「发送组合键」的目标，不是快捷键本身。 */
    val recordingSendKey: StateFlow<Boolean> = _recordingSendKey.asStateFlow()

    private val _sendKeyCombo = MutableStateFlow<KeyCombo?>(null)
    val sendKeyCombo: StateFlow<KeyCombo?> = _sendKeyCombo.asStateFlow()

    /** 打开弹层时从当前动作带入；没有就从空白开始。 */
    fun editSendKey(initial: KeyCombo?) {
        _sendKeyCombo.value = initial
    }

    fun recordSendKey() {
        _recordingSendKey.value = true
        graph.pipeline.startRecording()
    }

    fun setSendKeyMain(keyCode: Int) {
        val inherited = _sendKeyCombo.value?.modifiers ?: 0
        _sendKeyCombo.value = KeyCombo(keyCode, inherited and KeyCombo.selfModifierMask(keyCode).inv())
    }

    fun setSendKey(combo: KeyCombo) {
        _sendKeyCombo.value = combo
    }

    fun toggleSendKeyModifier(mask: Int) {
        val current = _sendKeyCombo.value ?: KeyCombo(KeyEvent.KEYCODE_UNKNOWN, 0)
        _sendKeyCombo.value = current.copy(modifiers = current.modifiers xor mask)
    }

    /**
     * 手动指定主键：修饰键沿用当前草稿，没录过就是空。
     * 若主键本身是修饰键，要把它自己那一位摘掉 —— 否则得到一个永远按不出来的组合。
     */
    /** 从符号目录里选主键：Shift 跟着符号走，别的修饰键沿用草稿。 */
    fun setSymbol(symbol: KeyCatalog.SymbolKey) {
        _draft.value = _draft.value.copy(combo = KeyCatalog.applySymbol(_draft.value.combo, symbol))
    }

    fun setSendKeySymbol(symbol: KeyCatalog.SymbolKey) {
        _sendKeyCombo.value = KeyCatalog.applySymbol(_sendKeyCombo.value, symbol)
    }

    fun setMainKey(keyCode: Int) {
        val inherited = _draft.value.combo?.modifiers ?: 0
        _draft.value = _draft.value.copy(
            combo = KeyCombo(
                keyCode = keyCode,
                modifiers = inherited and KeyCombo.selfModifierMask(keyCode).inv(),
            )
        )
    }

    /**
     * 勾掉 / 勾上一个修饰键。
     *
     * 还没有主键时允许先勾修饰键：草稿里留一个 keyCode 为 UNKNOWN 的中间态，
     * 保存按钮据此保持禁用，直到主键被录制或从目录里选出来。
     */
    fun toggleModifier(mask: Int) {
        val current = _draft.value.combo ?: KeyCombo(KeyEvent.KEYCODE_UNKNOWN, 0)
        _draft.value = _draft.value.copy(
            combo = current.copy(modifiers = current.modifiers xor mask)
        )
    }

    /** 表单确认的去处：正在编辑编排的某一步时落到那一步，否则就是快捷键的动作。 */
    fun setAction(action: Action) {
        val slot = _stepSlot.value
        if (slot == null) {
            _draft.value = _draft.value.copy(action = action)
            return
        }
        _steps.update { steps ->
            steps?.let { if (slot < it.size) it.toMutableList().apply { set(slot, action) } else it + action }
        }
        _stepSlot.value = null
    }

    fun setLabel(label: String) {
        _draft.value = _draft.value.copy(label = label)
    }

    fun setEnabled(enabled: Boolean) {
        _draft.value = _draft.value.copy(enabled = enabled)
    }

    fun setAppScope(scope: AppScope) {
        _draft.value = _draft.value.copy(appScope = scope)
    }

    fun setDeviceScope(scope: DeviceScope) {
        _draft.value = _draft.value.copy(deviceScope = scope)
    }

    /** 桌面按钮：已钉住的快捷键 id，以及桌面支不支持钉。 */
    val desktopPinned: StateFlow<Set<String>> = graph.desktopShortcuts.pinned
    val desktopSupported: Boolean get() = graph.desktopShortcuts.supported

    fun refreshDesktop() = viewModelScope.launch(Dispatchers.IO) { graph.desktopShortcuts.refresh() }

    /**
     * 「添加到桌面」= 先保存再钉住，一次点击。
     *
     * 钉住的是保存后的那一条，所以草稿上没保存的修改不会只留在桌面上；
     * 撞上冲突时这个意图跟着冲突弹层走，用户确认覆盖之后照样钉。
     */
    private var pinAfterSave = false

    fun saveAndPin() {
        pinAfterSave = true
        save()
    }

    fun save(override: Boolean = false) = viewModelScope.launch {
        val d = _draft.value
        val combo = d.combo?.takeIf { it.keyCode != KeyEvent.KEYCODE_UNKNOWN } ?: return@launch
        val action = d.action ?: return@launch
        val shortcut = Shortcut(
            id = d.id,
            combo = combo,
            action = action,
            label = d.label,
            enabled = d.enabled,
            deviceScope = d.deviceScope,
            appScope = d.appScope,
            createdAt = d.createdAt,
        )
        when (val outcome = repository.save(shortcut, overrideExisting = override)) {
            is SaveOutcome.Conflict -> _conflict.value = outcome.conflict
            is SaveOutcome.Saved -> {
                _conflict.value = null
                if (pinAfterSave) graph.desktopShortcuts.requestPin(outcome.shortcut)
                pinAfterSave = false
                _closeRequests.emit(Unit)
            }
        }
    }

    fun dismissConflict() {
        pinAfterSave = false
        _conflict.value = null
    }

    /** 冲突弹层里的「编辑原绑定」：把草稿切换到已存在的那条。 */
    fun editConflicting() {
        val existing = _conflict.value?.existing ?: return
        _conflict.value = null
        load(existing.id)
    }

    fun delete() = viewModelScope.launch {
        repository.delete(_draft.value.id)
        _closeRequests.emit(Unit)
    }

    override fun onCleared() {
        graph.pipeline.cancelRecording()
        super.onCleared()
    }
}
