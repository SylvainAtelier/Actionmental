package com.actionmental.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import androidx.core.content.ContextCompat
import com.actionmental.core.clip.BlockedRead
import com.actionmental.core.clip.ClipGuardPolicy
import com.actionmental.core.clip.ClipReadLog
import com.actionmental.core.key.KeyCombo
import com.actionmental.platform.shizuku.IClipReadSink
import com.actionmental.platform.shizuku.ShizukuManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 剪贴板读取屏障：第三方应用的 READ_CLIPBOARD 改成 ignore，用户按粘贴键时只给焦点所在的应用放行一小会儿。
 *
 * 屏障生效时粘贴键一律在按键线程上被拦下，后台先放行再把同一个组合键注入回去 —— 放行一定赶在应用读剪贴板之前，
 * 按键线程上也不做 binder 调用。放行对象是所有可能持有焦点的受管应用：系统读取时自己还要查焦点，多放行不会多泄露。面板的「写进输入框」走无障碍输入通道，应用自己不读剪贴板，不受屏障影响。
 *
 * appops 会落盘：特权服务断开时拒读照旧生效，只是放行不了，这一点如实摆在 [State.degraded] 上。
 */
class ClipGuard(
    private val context: Context,
    private val scope: CoroutineScope,
    private val shizuku: ShizukuManager,
    private val managed: () -> Set<String>,
    private val saveManaged: suspend (Set<String>) -> Unit,
    /** 可能持有焦点的应用：输入框所在的、活动窗口所在的。小窗、分屏下前台应用那个值会过期，不能只靠它。 */
    private val focusedPackages: suspend () -> Collection<String>,
    private val onNotice: (packageName: String) -> Unit,
    private val onEvent: (warn: Boolean, message: String, detail: String) -> Unit,
) {
    data class State(
        val enabled: Boolean = false,
        /** 特权服务连着、监听挂着：拦得住也放得行。 */
        val active: Boolean = false,
        val protectedCount: Int = 0,
        val blocked: List<BlockedRead> = emptyList(),
        /** 上次看过之后又拦下了几次，按钮角标用。 */
        val unseen: Int = 0,
    ) {
        /** 开着却放行不了：拒读仍然生效，粘贴键暂时没用。 */
        val degraded: Boolean get() = enabled && !active && protectedCount > 0
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val log = ClipReadLog()
    private val lock = Mutex()

    /** 包名 → uid，对账时顺手记下；按键路径上不查 PackageManager。 */
    @Volatile
    private var uids: Map<String, Int> = emptyMap()

    private val packagesChanged = MutableStateFlow(0)

    private val sink = object : IClipReadSink.Stub() {
        override fun onBlocked(packageName: String) {
            if (packageName !in managed()) return
            val notify = log.record(packageName)
            _state.update { it.copy(blocked = log.snapshot(), unseen = it.unseen + 1) }
            if (notify) onNotice(packageName)
        }
    }

    fun start(settings: Flow<Pair<Boolean, Set<String>>>, bound: Flow<Boolean>) {
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) = packagesChanged.update { it + 1 }
            },
            IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch {
            combine(settings, bound, packagesChanged) { (enabled, allowed), connected, _ -> Triple(enabled, allowed, connected) }
                .collect { (enabled, allowed, connected) -> sync(enabled, allowed, connected) }
        }
    }

    private suspend fun sync(enabled: Boolean, allowed: Set<String>, connected: Boolean) = lock.withLock {
        _state.update { it.copy(enabled = enabled) }
        if (!connected) {
            _state.update { it.copy(active = false, protectedCount = managed().size) }
            return@withLock
        }
        val installed = installedApps()
        uids = installed
        val modes = shizuku.clipboardReadModes(installed).getOrElse {
            onEvent(true, "剪贴板屏障读不到应用权限", it.message.orEmpty())
            return@withLock
        }
        val plan = ClipGuardPolicy.reconcile(enabled, installed.keys, allowed, managed(), modes)
        val denied = shizuku.setClipboardReads(installed.filterKeys { it in plan.deny }, allow = false)
        val released = shizuku.setClipboardReads(installed.filterKeys { it in plan.release }, allow = true)
        (denied.exceptionOrNull() ?: released.exceptionOrNull())?.let { onEvent(true, "剪贴板屏障改权限失败", it.message.orEmpty()) }
        // 改失败的留在原来的集合里，下一次对账再试
        val kept = if (denied.isSuccess) plan.managed else plan.managed - plan.deny
        val saved = if (released.isSuccess) kept else kept + plan.release
        saveManaged(saved)
        if (plan.deny.isNotEmpty() || plan.release.isNotEmpty()) {
            onEvent(false, "剪贴板屏障已对账", "拒读 +" + plan.deny.size + " · 恢复 " + plan.release.size + " · 共 " + saved.size)
        }
        val watching = if (enabled) {
            shizuku.watchClipboardReads(sink)
                .onFailure { onEvent(true, "剪贴板读取监听挂不上", it.message.orEmpty()) }
                .isSuccess
        } else {
            shizuku.unwatchClipboardReads()
            log.clear()
            false
        }
        _state.update {
            it.copy(
                active = enabled && watching,
                protectedCount = saved.size,
                blocked = log.snapshot(),
                unseen = if (enabled) it.unseen else 0,
            )
        }
    }

    /**
     * 按键线程：粘贴键要不要由屏障接手。接手就吞掉这颗键，放行之后再注入一遍。
     * 特权服务此刻不在就不接手 —— 原样放行，绝不让这颗键哑掉。
     * 不按前台应用挑着接手：那个值在小窗、分屏下会过期，猜错一次就是一次粘贴不出东西。
     */
    fun interceptPaste(combo: KeyCombo, foreground: String?): Boolean {
        if (!_state.value.active || !ClipGuardPolicy.isPaste(combo) || !shizuku.clipboardReady()) return false
        scope.launch(Dispatchers.IO) {
            val protected = managed()
            val targets = (focusedPackages() + listOfNotNull(foreground)).filterTo(LinkedHashSet()) { it in protected }
            for (target in targets) {
                val uid = uids[target] ?: continue
                shizuku.allowClipboardReadFor(target, uid, ClipGuardPolicy.PASTE_WINDOW_MS)
                    .onFailure { onEvent(true, "粘贴放行失败", target + " · " + it.message.orEmpty()) }
            }
            shizuku.injectKey(combo.keyCode, combo.metaState())
                .onFailure { onEvent(true, "粘贴键补发失败", combo.toString() + " · " + it.message.orEmpty()) }
        }
        return true
    }

    fun markSeen() = _state.update { it.copy(unseen = 0) }

    fun forget(packageName: String) {
        log.forget(packageName)
        _state.update { it.copy(blocked = log.snapshot()) }
    }

    /** 第三方应用（不含本应用）→ uid。系统应用不接手：SystemUI、互传、截图编辑都要读剪贴板。 */
    private suspend fun installedApps(): Map<String, Int> = withContext(Dispatchers.IO) {
        context.packageManager.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != context.packageName }
            .associate { it.packageName to it.uid }
    }
}
