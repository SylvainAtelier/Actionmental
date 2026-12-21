package com.actionmental.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.actionmental.AppGraph
import com.actionmental.core.action.Action
import com.actionmental.core.action.ActionResult
import com.actionmental.core.diag.DiagnosisReport
import com.actionmental.core.hardening.HardeningRecord
import com.actionmental.core.hardening.HardeningState
import com.actionmental.core.hardening.HealOutcome
import com.actionmental.core.hardening.HealTrigger
import com.actionmental.core.rotation.AppRotationRule
import com.actionmental.core.rotation.OrientationCompatTarget
import com.actionmental.core.rotation.Panel
import com.actionmental.core.rotation.RotationMode
import com.actionmental.core.rotation.edit
import com.actionmental.core.shortcut.Shortcut
import com.actionmental.data.UserSettings
import com.actionmental.platform.PackageBackend
import com.actionmental.core.clip.ClipEntry
import com.actionmental.core.translate.TranslationLanguage
import com.actionmental.ui.screens.TranslationSettingsUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import com.actionmental.core.translate.TranslationException
import com.actionmental.core.translate.TranslationFailure
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * UI 与领域层之间的薄适配层。
 *
 * 这里刻意不放任何业务规则：冲突判定在仓库、旋转在控制器、动作在执行器。
 * ViewModel 只做「转发 + 暴露流 + 一次性提示」。
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val graph = AppGraph.get(application)

    val status = graph.status
    val settings = graph.settingsRepository.settings

    private val translationOperations = MutableStateFlow(TranslationSettingsUiState())
    val translationSettings = combine(settings, translationOperations) { saved, operation ->
        operation.copy(settings = saved.translation)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TranslationSettingsUiState())

    private var translationModelsJob: Job? = null
    private var translationModelsGeneration = 0L

    /** An empty draft cancels and clears; null uses the encrypted token already saved on this device. */
    fun loadTranslationModels(tokenDraft: String?) {
        val generation = ++translationModelsGeneration
        translationModelsJob?.cancel()
        translationModelsJob = null
        translationOperations.update { it.copy(models = emptyList(), modelsLoading = false,
            modelsMessage = null, modelsFailed = false, modelsUnsupported = false) }
        if (tokenDraft != null && tokenDraft.isBlank()) return
        translationOperations.update { it.copy(modelsLoading = true) }
        translationModelsJob = viewModelScope.launch {
            try {
                val models = graph.miniMaxTranslator.listModels(tokenDraft)
                if (generation != translationModelsGeneration) return@launch
                // 取到列表就直接弹出下拉，不再额外提示；只有空列表才需要说明
                translationOperations.update { it.copy(models = models, modelsLoading = false, modelsFailed = false,
                    modelsMessage = if (models.isEmpty()) "服务器未返回可用模型" else null,
                    modelsFetchCount = it.modelsFetchCount + 1) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != translationModelsGeneration) return@launch
                val unsupported = (error as? TranslationException)?.kind == TranslationFailure.MODELS_UNSUPPORTED
                translationOperations.update { it.copy(modelsLoading = false, modelsFailed = !unsupported,
                    modelsUnsupported = unsupported, modelsMessage = if (unsupported)
                        "当前接口不支持获取模型列表" else translationFailureMessage(error),
                    modelsFetchCount = it.modelsFetchCount + 1) }
            }
        }
    }

    fun saveSpeechToken(token: String) = changeSpeechToken(token)
    fun clearSpeechToken() = changeSpeechToken(null)

    private fun changeSpeechToken(token: String?) {
        if (translationOperations.value.speechTokenSaving) return
        translationOperations.update { it.copy(speechTokenSaving = true, speechTokenMessage = null) }
        viewModelScope.launch {
            try {
                val present = withContext(Dispatchers.IO) {
                    if (token == null) graph.miniMaxSpeech.clearToken() else graph.miniMaxSpeech.saveToken(token)
                    graph.miniMaxSpeech.hasDedicatedToken()
                }
                translationOperations.update { it.copy(speechTokenConfigured = present, speechTokenSaving = false,
                    speechTokenFailed = false, speechTokenMessage = if (token == null) "Token 已移除" else "Token 已保存") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                translationOperations.update { it.copy(speechTokenSaving = false, speechTokenFailed = true,
                    speechTokenMessage = "Token 保存失败，请检查格式后重试") }
            }
        }
    }

    fun saveTranslationToken(token: String) = changeTranslationToken(token)
    fun clearTranslationToken() = changeTranslationToken(null)

    private fun changeTranslationToken(token: String?) {
        if (translationOperations.value.tokenSaving || translationOperations.value.connectionTesting) return
        loadTranslationModels("")
        translationOperations.update { it.copy(tokenSaving = true, tokenMessage = null, connectionMessage = null) }
        viewModelScope.launch {
            try {
                val present = withContext(Dispatchers.IO) {
                    if (token == null) graph.miniMaxTranslator.clearToken() else graph.miniMaxTranslator.saveToken(token)
                    graph.miniMaxTranslator.hasToken()
                }
                translationOperations.update { it.copy(tokenConfigured = present, tokenSaving = false,
                    tokenFailed = false, tokenMessage = if (token == null) "Token 已移除" else "Token 已保存") }
                if (token != null && present) loadTranslationModels(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                translationOperations.update { it.copy(tokenSaving = false, tokenFailed = true, tokenMessage = "Token 保存失败，请重试") }
            }
        }
    }

    fun updateTranslationModel(model: String) {
        val clean = model.trim()
        if (clean.isBlank() || clean.length > 128 || clean.any { it.isWhitespace() || it.isISOControl() }) return
        saveTranslationSettings { it.copy(model = clean) }
    }

    fun updateTranslationLanguages(languages: List<TranslationLanguage>) {
        if (languages.isEmpty() || languages.size > 30 || languages.map { it.id }.distinct().size != languages.size ||
            languages.any { it.id.isBlank() || it.id.length > 128 || it.name.isBlank() || it.name.length > 80 ||
                it.prompt.isBlank() || it.prompt.length > 2000 }) return
        saveTranslationSettings { previous -> previous.copy(languages = languages,
            lastTargetId = previous.lastTargetId.takeIf { id -> languages.any { it.id == id } } ?: languages.first().id) }
    }

    private fun saveTranslationSettings(transform: (com.actionmental.core.translate.TranslationSettings) -> com.actionmental.core.translate.TranslationSettings) {
        translationOperations.update { it.copy(connectionMessage = null) }
        viewModelScope.launch {
            try {
                graph.settingsRepository.update { it.copy(translation = transform(it.translation)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                translationOperations.update { it.copy(tokenFailed = true, tokenMessage = "设置保存失败，请重试") }
            }
        }
    }

    fun testTranslationConnection() {
        if (translationOperations.value.tokenSaving || translationOperations.value.connectionTesting) return
        val model = settings.value.translation.model
        translationOperations.update { it.copy(connectionTesting = true, connectionMessage = null) }
        viewModelScope.launch {
            try {
                graph.miniMaxTranslator.testConnection(model)
                translationOperations.update { it.copy(connectionTesting = false, connectionFailed = false, connectionMessage = "连接成功") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                translationOperations.update { it.copy(connectionTesting = false, connectionFailed = true,
                    connectionMessage = translationFailureMessage(error)) }
            }
        }
    }

    /**
     * 真的停下来了没有，以及是谁让它停的。
     *
     * 不能只看 settings.paused：自动暂停（没有键盘）不写设置，而且要过一段宽限期
     * 才落地 —— 界面上说「已暂停」的那一刻，必须是它真的已经停了。
     */
    val paused: StateFlow<Boolean> = graph.paused
    val pauseReason: StateFlow<AppGraph.PauseReason> = graph.pauseReason

    /** 盘上的设置读出来了没有。界面据此决定「现在能不能判断该不该显示引导」。 */
    val settingsLoaded = graph.settingsRepository.loaded
    val shortcuts: StateFlow<List<Shortcut>> = graph.shortcutRepository.shortcuts
    val rules: StateFlow<List<AppRotationRule>> = graph.rotationRuleRepository.rules
    val compatTargets: StateFlow<List<OrientationCompatTarget>> = graph.orientationCompatRepository.targets

    /** 最近一次在强制期间把方向拉走的应用。规则页据此提示加入名单。 */
    val pulledAwayPackage: StateFlow<String?> = graph.pulledAwayPackage
    val rotationState = graph.rotation.state
    val screenAwake = graph.screenAwake.state

    /** 预热过的应用清单，选择器直接读它，不再现查 PackageManager。 */
    val apps: StateFlow<List<PackageBackend.InstalledApp>> = graph.appCatalog.apps
    /**
     * 逐键事件流的开关。
     *
     * 默认关着：每一颗键都会经过管线，常开会让 onKeyEvent 变慢，
     * 慢到系统判定服务无响应就会把它解绑。只有真在看监视页时才值得记。
     */
    fun setKeyTracing(on: Boolean) = graph.pipeline.setTracing(on)

    val keyTracing = graph.pipeline.tracing

    val keySnapshot = graph.pipeline.snapshot
    val keyTraces = graph.pipeline.traces
    val lastDevice = graph.pipeline.lastDevice

    /**
     * 应用自己写系统设置的两项授权。
     *
     * 授予都发生在别处（系统设置页、电脑上的 adb），没有回调可听，
     * 所以跟着 [refreshEverything] 在界面回到前台时重读一次。
     */
    data class SettingsAccessState(val system: Boolean = false, val secure: Boolean = false)

    private val _settingsAccess = MutableStateFlow(SettingsAccessState())
    val settingsAccess: StateFlow<SettingsAccessState> = _settingsAccess.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    init {
        viewModelScope.launch {
            val (present, speech) = withContext(Dispatchers.IO) {
                runCatching { graph.miniMaxTranslator.hasToken() }.getOrDefault(false) to
                    runCatching { graph.miniMaxSpeech.hasDedicatedToken() }.getOrDefault(false)
            }
            translationOperations.update { it.copy(tokenConfigured = present, speechTokenConfigured = speech) }
        }
        // 自愈发生在图里、可能在用户没看屏幕时；界面一回来就把它接过来当作提示
        viewModelScope.launch {
            graph.hardeningNotice.collect { notice ->
                if (notice != null) {
                    _toast.value = notice
                    graph.hardeningNotice.value = null
                }
            }
        }
    }

    fun consumeToast() {
        _toast.value = null
    }

    /**
     * 暂停期间挡住那些会改动系统状态的入口。
     *
     * 不是悄悄不做 —— 写下去也没用（旋转控制器此刻一律按「系统默认」算），
     * 而界面上会显示成功。宁可当场说清楚为什么不动（PRD 25：不静默失败）。
     */
    private fun blockedWhilePaused(): Boolean {
        if (!paused.value) return false
        _toast.value = "已暂停 · 先在设置里恢复运行"
        return true
    }

    // --- 状态刷新 -------------------------------------------------------------

    /**
     * 应用选择器打开了，确保应用清单在。
     *
     * 清单会在界面离开一阵之后被放掉（见 AppGraph.onUiStopped），装卸应用后会被标记过期。
     * [com.actionmental.platform.AppCatalog.warmUp] 自带「还新鲜就不查」。
     */
    fun ensureAppCatalog() = graph.appCatalog.warmUp()

    val appsLoading: StateFlow<Boolean> = graph.appCatalog.loading

    /**
     * 轻量状态刷新：读设置、查设备、看本地标志，都不出进程边界之外太远。
     *
     * 刻意不含旋转 —— 那一项要跑两条 shell，见 [refreshRotationState]。
     */
    fun refreshEverything() {
        refreshSettingsAccess()
        graph.shizuku.refresh()
        graph.refreshAccessibility()
        graph.refreshKeyboards()
        graph.screenAwake.refresh()
    }

    /**
     * 旋转状态。单独拿出来是因为它贵：读一次要 fork 两个 shell 进程。
     *
     * 原来它跟着 1.5 秒的轮询一起跑，等于每分钟凭空 fork 八十个进程 ——
     * 持续的 CPU 占用和发热，而 ROM 的热控策略正是据此杀掉后台进程的。
     */
    fun refreshRotationState() = graph.rotation.refreshAsync()

    /** 用户按下「重新检测」时的全量刷新：这一下是他要的，贵一点无妨。 */
    fun refreshAll() {
        refreshEverything()
        refreshRotationState()
    }

    fun accessibilityEnabled(): Boolean = graph.accessibilityEnabledInSettings()

    // --- 权限 ----------------------------------------------------------------

    fun requestShizukuPermission() = graph.shizuku.requestPermission()

    fun reconnectShizuku() = graph.shizuku.reconnect()

    fun refreshSettingsAccess() {
        val access = graph.settingsAccess
        val next = SettingsAccessState(system = access.systemWritable(), secure = access.secureWritable())
        if (next != _settingsAccess.value) {
            _settingsAccess.value = next
            // 写入级别可能因此变了（多了系统设置这一级），旋转按当前意图重新落一次
            graph.rotation.reapplyAsync()
        }
    }

    /** 打开系统的「修改系统设置」授权页。回来时 [refreshEverything] 会重读结果。 */
    fun openWriteSettings() {
        runCatching { getApplication<android.app.Application>().startActivity(graph.settingsAccess.manageWriteSettingsIntent()) }
            .onFailure { _toast.value = "打不开系统的「修改系统设置」页 · " + it.message.orEmpty() }
    }

    /** 授予 WRITE_SECURE_SETTINGS 的那一行 adb 命令。 */
    fun secureSettingsCommand(): String = graph.settingsAccess.grantSecureCommand()

    // --- 快捷键 ---------------------------------------------------------------

    fun setShortcutEnabled(id: String, enabled: Boolean) =
        viewModelScope.launch { graph.shortcutRepository.setEnabled(id, enabled) }

    fun deleteShortcut(id: String) =
        viewModelScope.launch { graph.shortcutRepository.delete(id) }

    fun duplicateShortcut(id: String) =
        viewModelScope.launch { graph.shortcutRepository.duplicate(id) }

    // --- 桌面按钮 -------------------------------------------------------------

    /** 已钉在桌面上的快捷键 id，列表据此标出「桌面」。 */
    val desktopPinned: StateFlow<Set<String>> = graph.desktopShortcuts.pinned
    val desktopSupported: Boolean get() = graph.desktopShortcuts.supported

    /** 桌面上的移除系统不通知，界面回到前台时重查。 */
    fun refreshDesktop() = viewModelScope.launch(Dispatchers.IO) { graph.desktopShortcuts.refresh() }

    fun pinToDesktop(id: String) {
        val shortcut = graph.shortcutRepository.find(id) ?: return
        if (!graph.desktopShortcuts.requestPin(shortcut)) {
            _toast.value = "当前桌面不支持添加快捷方式"
        }
    }

    /** 导出的是整份配置：快捷键 + 键位映射，一次剪贴板搞定换机。 */
    fun exportConfig(): String = graph.configTransfer.export()

    fun importConfig(raw: String) = viewModelScope.launch { applyImport(raw, "剪贴板") }

    /** 文件选择器里预填的文件名。 */
    fun suggestedBackupName(): String = graph.configBackupFile.suggestedName()

    /**
     * 备份到用户选定的文件。
     *
     * 和剪贴板导出是同一份 JSON，区别只在落到哪儿 —— 而那个区别恰恰是备份的全部意义：
     * 剪贴板会被下一次复制冲掉，也过不了重启，唯一会丢配置的时刻（卸载重装）
     * 它一次都帮不上。
     */
    fun backupConfigToFile(uri: android.net.Uri) = viewModelScope.launch {
        val payload = graph.configTransfer.export()
        val shortcutCount = graph.shortcutRepository.shortcuts.value.size
        val remapCount = graph.keyRemapRepository.remaps.value.size
        graph.configBackupFile.write(uri, payload).fold(
            onSuccess = { bytes ->
                val summary = shortcutCount.toString() + " 条快捷键 · " + remapCount + " 条键位映射"
                _toast.value = "已备份到文件 · " + summary
                // 备份留一条日志。事后「我到底备过没有、备的是哪一版」只有这里答得出来
                graph.eventLog.info("config", "已备份配置到文件", summary + " · " + bytes + " 字节")
            },
            onFailure = {
                _toast.value = "备份失败 · " + it.message.orEmpty()
                graph.eventLog.error("config", "备份配置到文件失败", it)
            },
        )
    }

    /** 从备份文件恢复。走的是和粘贴导入完全同一条写入路径，唯一性约束照旧生效。 */
    fun restoreConfigFromFile(uri: android.net.Uri) = viewModelScope.launch {
        graph.configBackupFile.read(uri).fold(
            onSuccess = { applyImport(it, "文件") },
            onFailure = {
                _toast.value = "读取备份失败 · " + it.message.orEmpty()
                graph.eventLog.error("config", "读取备份文件失败", it)
            },
        )
    }

    /**
     * 导入的唯一落点。
     *
     * 剪贴板和文件两条入口共用它：两边的合并规则、唯一性检查、提示语必须一模一样，
     * 否则「从文件恢复」会悄悄变成一个行为略有不同的第二套导入。
     */
    private suspend fun applyImport(raw: String, source: String) {
        graph.configTransfer.import(raw).fold(
            onSuccess = {
                val summary = "已导入 " + it.shortcuts + " 条快捷键 · " + it.remaps + " 条键位映射"
                _toast.value = summary
                graph.eventLog.info("config", summary, "来源 · " + source)
            },
            onFailure = {
                _toast.value = "导入失败 · " + it.message.orEmpty()
                graph.eventLog.error("config", "导入失败 · 来源 " + source, it)
            },
        )
    }

    fun clearShortcuts() = viewModelScope.launch { graph.shortcutRepository.replaceAll(emptyList()) }

    /** 引导里的推荐预设批量写入，同样走仓库的唯一性检查。 */
    fun addPresets(presets: List<Pair<com.actionmental.core.key.KeyCombo, Action>>) = viewModelScope.launch {
        presets.forEach { (combo, action) ->
            graph.shortcutRepository.save(
                Shortcut(
                    id = graph.shortcutRepository.newId(),
                    combo = combo,
                    action = action,
                ),
                overrideExisting = true,
            )
        }
    }

    // --- 旋转 -----------------------------------------------------------------

    fun setRotation(mode: RotationMode) = viewModelScope.launch {
        if (blockedWhilePaused()) return@launch
        report(graph.rotation.setGlobal(mode))
    }

    /** 折叠屏此刻用的是哪块屏；直板机上一直是 null。 */
    val currentPanel = graph.screenWatch.panel
    val foldable: Boolean get() = graph.screenWatch.foldable

    /** 方向页选中的那块屏：正在用的就是改全局方向；另一块只记下，切过去时生效。 */
    fun setScreenMode(panel: Panel, mode: RotationMode) {
        if (graph.screenWatch.panel.value?.sameScreen(panel) == true) setRotation(mode)
        else updateSettings { s -> s.copy(screens = s.screens.edit(panel) { it.copy(mode = mode) }) }
    }

    fun setScreenAppRules(panel: Panel, on: Boolean) =
        updateSettings { s -> s.copy(screens = s.screens.edit(panel) { it.copy(appRules = on) }) }

    fun toggleLandscape() = viewModelScope.launch {
        if (blockedWhilePaused()) return@launch
        report(graph.rotation.toggleLandscape())
    }

    fun refreshRotation() = viewModelScope.launch { graph.rotation.refresh() }

    // --- 屏幕常亮 -------------------------------------------------------------

    // 常亮不受全局暂停影响，所以这两个入口不走 blockedWhilePaused
    fun setScreenAwake(on: Boolean) = viewModelScope.launch {
        report(graph.screenAwake.set(on))
    }

    fun toggleScreenAwake() = viewModelScope.launch {
        report(graph.screenAwake.toggle())
    }

    // --- 诊断 -----------------------------------------------------------------

    /** 每一条特权 shell 的原始记录，诊断页直接展示。 */
    val shellLog = graph.shellLog.entries

    // --- 运行日志 -------------------------------------------------------------

    val logEntries = graph.eventLog.entries

    /** 写盘失败的原因。日志是空的到底是没事，还是没记下来，得分得清。 */
    val logWriteError = graph.eventLog.writeError

    /**
     * 导出给开发者的那一份：盘上的全部，加上本次进程内存里的。
     *
     * 只给内存里那一段没有意义 —— 服务掉线、进程崩溃的现场都在上一次进程里。
     */
    fun exportFullLog(): String = buildString {
        val onDisk = graph.eventLog.readPersisted()
        if (onDisk.isNotBlank()) {
            appendLine("# 盘上记录（含更早的进程）")
            append(onDisk)
            appendLine()
        }
        append(graph.eventLog.export())
    }

    fun readPersistedLog(): String = graph.eventLog.readPersisted()

    fun clearLog() = graph.eventLog.clear()

    private val _diagnosis = MutableStateFlow<DiagnosisReport?>(null)
    val diagnosis: StateFlow<DiagnosisReport?> = _diagnosis.asStateFlow()

    private val _diagnosing = MutableStateFlow(false)
    val diagnosing: StateFlow<Boolean> = _diagnosing.asStateFlow()

    /** 只读检查：全局开关、每块屏幕、前台应用的方向与尺寸声明。 */
    fun runDiagnosis() = viewModelScope.launch {
        _diagnosing.value = true
        // 直接问源头，不经过 status —— 后者只在有人订阅时才组装，值可能是旧的
        // 优先查最近把方向拉走的那个应用：打开诊断页时前台已经是桌面或侧边栏，
        // 拿它们去查尺寸、兼容覆盖，结论全是无关的
        val target = graph.pulledAwayPackage.value ?: graph.accessibility.foregroundPackage.value
        _diagnosis.value = graph.diagnostics.run(target, graph.rotation.forcedRotation)
        _diagnosing.value = false
    }

    /** 折叠屏 / 外接屏：把当前生效模式推到每一块 display 上。 */
    fun spreadToAllDisplays() = viewModelScope.launch {
        if (blockedWhilePaused()) return@launch
        report(graph.rotation.spreadToAllDisplays())
    }

    /** 第二级手段：对某个包施加应用级兼容覆盖。 */
    fun applyAppOverrides(packageName: String) = viewModelScope.launch {
        graph.appOverrides.apply(packageName).fold(
            onSuccess = { _toast.value = it.summary + "，结束该应用后重新打开生效" },
            onFailure = { _toast.value = "覆盖失败 · " + it.message.orEmpty() },
        )
    }

    fun resetAppOverrides(packageName: String) =
        viewModelScope.launch { report(graph.appOverrides.reset(packageName)) }

    fun forceStopApp(packageName: String) =
        viewModelScope.launch { report(graph.appOverrides.forceStop(packageName)) }

    fun clearShellLog() = graph.shellLog.clear()

    // --- 后台加固与自愈 -------------------------------------------------------

    val hardeningState: StateFlow<HardeningState> = graph.hardening.state
    val hardeningBusy: StateFlow<Boolean> = graph.hardening.busy
    val hardeningRecords: StateFlow<List<HardeningRecord>> = graph.hardeningRepository.records
    val hardeningUnread: StateFlow<Int> = graph.hardeningRepository.unreadCount
    val hardeningLatest: StateFlow<HardeningRecord?> = graph.hardeningRepository.latest

    /** 只读复查，不改动任何系统状态。进入权限页时调一次。 */
    fun verifyHardening() = viewModelScope.launch { graph.hardening.verify() }

    fun runHardening() = viewModelScope.launch { report(graph.hardening.harden()) }

    /** 手动自愈：不受冷却与退避限制，并清掉之前的失败计数。 */
    fun healAccessibilityNow() = viewModelScope.launch {
        graph.hardening.resetAutoHealBackoff()
        val outcome = graph.hardening.healAccessibility(HealTrigger.MANUAL)
        _toast.value = outcome.message
        if (outcome is HealOutcome.Attempted && outcome.result.succeeded) graph.refreshAccessibility()
    }

    /**
     * 强制重新绑定监听服务。
     *
     * 「已授权但未连接」时才有意义：设置里一切正常、服务却没起来，
     * 只能靠摘掉再写回逼系统重绑。需要 Shizuku，不可用时会如实报出原因。
     */
    fun rebindAccessibility() = viewModelScope.launch { report(graph.rebindAccessibility()) }

    /** 通知栏是否真的发得出去：权限、渠道开关缺一不可。 */
    fun canNotify(): Boolean = graph.notifier.canNotify()

    fun notificationPermissionGranted(): Boolean = graph.notifier.granted()

    fun markHardeningSeen() = viewModelScope.launch { graph.hardeningRepository.markAllSeen() }

    fun clearHardeningHistory() = viewModelScope.launch { graph.hardeningRepository.clear() }

    fun exportHardeningHistory(): String = graph.hardeningRepository.export()

    fun exportShellLog(): String = graph.shellLog.export()


    // --- 应用规则 -------------------------------------------------------------

    fun upsertRule(packageName: String, label: String, mode: RotationMode) = viewModelScope.launch {
        graph.rotationRuleRepository.upsert(
            AppRotationRule(
                id = UUID.randomUUID().toString(),
                packageName = packageName,
                appLabel = label,
                rotationMode = mode,
            )
        )
    }

    fun setRuleEnabled(id: String, enabled: Boolean) =
        viewModelScope.launch { graph.rotationRuleRepository.setEnabled(id, enabled) }

    fun deleteRule(id: String) = viewModelScope.launch { graph.rotationRuleRepository.delete(id) }

    // --- 压住自带方向 -----------------------------------------------------------

    /** 加入名单。覆盖由图里的名单观察者去施加，这里只落盘。 */
    fun addCompatTarget(packageName: String, label: String) = viewModelScope.launch {
        graph.orientationCompatRepository.add(packageName, label)
        _toast.value = "已加入 · " + label + " · 结束并重开它后生效"
    }

    fun setCompatEnabled(packageName: String, enabled: Boolean) =
        viewModelScope.launch { graph.orientationCompatRepository.setEnabled(packageName, enabled) }

    /** 移出名单时把覆盖一并撤掉；名单观察者只管名单上的包，不会替删掉的包收尾。 */
    fun deleteCompatTarget(packageName: String) = viewModelScope.launch {
        graph.orientationCompatRepository.delete(packageName)
        val result = graph.compatKeeper.release(packageName)
        if (result is ActionResult.Failed) report(result)
    }

    // --- 设置 -----------------------------------------------------------------

    fun updateSettings(transform: (UserSettings) -> UserSettings) =
        viewModelScope.launch { graph.settingsRepository.update(transform) }

    // --- 剪贴板历史 -----------------------------------------------------------

    private val _clipQuery = MutableStateFlow("")
    val clipQuery: StateFlow<String> = _clipQuery.asStateFlow()

    /** 要了多少条。列表滚到底时加一页；换搜索词时回到第一页。 */
    private val _clipLimit = MutableStateFlow(CLIP_PAGE)
    val clipLimit: StateFlow<Int> = _clipLimit.asStateFlow()

    /** 搜索词、页数或库一变就重查；页面不在时停掉（WhileSubscribed）。列表里只有预览。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    val clips: StateFlow<List<ClipEntry>> =
        combine(_clipQuery, _clipLimit, graph.clipHistoryStore.version) { query, limit, _ -> query to limit }
            .mapLatest { (query, limit) -> graph.clipHistoryStore.search(query, limit) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val clipWatching: StateFlow<Boolean> = graph.clipCapture.watchingState

    fun setClipQuery(query: String) {
        _clipQuery.value = query
        _clipLimit.value = CLIP_PAGE
    }

    /** 列表末尾露出来了：还有没取的才加一页（上一页没取满就说明到底了）。 */
    fun loadMoreClips() {
        if (clips.value.size >= _clipLimit.value) _clipLimit.value += CLIP_PAGE
    }

    /** 详情页要全文；列表里的只是预览。 */
    suspend fun clipText(entry: ClipEntry): String = graph.clipHistoryStore.fullText(entry)

    fun setClipHistory(on: Boolean) = updateSettings { it.copy(clipHistory = on) }

    /** 屏幕边缘的剪贴板按钮。显隐由 AppGraph 按开关、服务、暂停、锁屏统一决定。 */
    fun setClipBubble(on: Boolean) = updateSettings { it.copy(clipBubble = on) }

    /** 面板直选键。面板每次打开时读一次，下次唤出即生效。 */
    fun setClipPickKeys(keys: com.actionmental.core.clip.PickKeys) = updateSettings { it.copy(clipPickKeys = keys) }

    /** 未置顶条目的保留数，0 为不限。调小时由 AppGraph 当场删掉超出的部分。 */
    fun setClipCapacity(count: Int) = updateSettings { it.copy(clipHistoryCapacity = count.coerceAtLeast(0)) }

    /** 自动清理天数，0 为不清理。改了之后由 AppGraph 当场按新天数清一次。 */
    fun setClipRetention(days: Int) = updateSettings { it.copy(clipHistoryRetentionDays = days.coerceAtLeast(0)) }

    /**
     * 历史页在前台、拿着焦点：这时普通应用也读得到剪贴板，没有 Shizuku 也能补上当前这一条。
     * 收录规则照常走 [com.actionmental.core.clip.ClipRecorder]（开关、敏感、去重）。
     */
    fun offerForegroundClip(text: String?) = viewModelScope.launch {
        graph.clipRecorder.offer(text, sensitive = false, source = null)
    }

    fun toggleClipPin(entry: ClipEntry) = viewModelScope.launch {
        graph.clipHistoryStore.setPinned(entry.id, !entry.pinned)
    }

    fun deleteClip(entry: ClipEntry) = viewModelScope.launch {
        graph.clipHistoryStore.delete(entry.id)
        graph.clipRecorder.forget()
    }

    fun clearClips() = viewModelScope.launch {
        graph.clipHistoryStore.clear(keepPinned = true)
        graph.clipRecorder.forget()
    }

    fun copyClip(entry: ClipEntry) = viewModelScope.launch {
        val ok = graph.clipboardWriter.write("clip", graph.clipHistoryStore.fullText(entry))
        if (ok) graph.clipHistoryStore.markUsed(entry.id)
        _toast.value = if (ok) "已复制" else "剪贴板写入失败"
    }

    /** 不再记录这个应用，并删掉它以前留下的未置顶条目。 */
    fun excludeClipSource(packageName: String) = viewModelScope.launch {
        graph.settingsRepository.update { it.copy(clipHistoryExcluded = it.clipHistoryExcluded + packageName) }
        graph.clipHistoryStore.deleteFrom(packageName)
        graph.clipRecorder.forget()
    }

    fun includeClipSource(packageName: String) = updateSettings {
        it.copy(clipHistoryExcluded = it.clipHistoryExcluded - packageName)
    }

    // --- 剪贴板读取屏障 ---------------------------------------------------------

    val clipGuard: StateFlow<com.actionmental.platform.ClipGuard.State> = graph.clipGuard.state

    /** 开关、放行名单一变，AppGraph 那边就按新名单对账一次。 */
    fun setClipGuard(on: Boolean) = updateSettings { it.copy(clipGuard = on) }

    fun allowClipRead(packageName: String) {
        graph.clipGuard.forget(packageName)
        updateSettings { it.copy(clipGuardAllowed = it.clipGuardAllowed + packageName) }
    }

    fun denyClipRead(packageName: String) = updateSettings {
        it.copy(clipGuardAllowed = it.clipGuardAllowed - packageName)
    }

    fun markClipGuardSeen() = graph.clipGuard.markSeen()

    // --- 其他 -----------------------------------------------------------------

    fun runAction(action: Action) = viewModelScope.launch {
        if (blockedWhilePaused()) return@launch
        report(graph.executor.execute(action))
    }

    /** 装了新应用之后重新扫描。 */
    fun refreshApps() = graph.appCatalog.invalidate()

    fun appLabel(packageName: String): String = graph.packages.labelOf(packageName)

    fun clearTraces() = graph.pipeline.clearTraces()

    private fun report(result: ActionResult) {
        _toast.value = result.message
    }

    private companion object {
        /** 历史页一页多少条；滚到底再取下一页。 */
        const val CLIP_PAGE = 100
    }
}
