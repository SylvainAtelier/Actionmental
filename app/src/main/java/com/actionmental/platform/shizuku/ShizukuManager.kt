package com.actionmental.platform.shizuku

import com.actionmental.core.key.KeyChord
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.actionmental.core.action.ActionResult
import com.actionmental.platform.PrivilegedBackend
import com.actionmental.platform.ShellResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/** Shizuku 对外可见的状态。UI 只消费这个，不直接碰 Shizuku API。 */
data class ShizukuStatus(
    val installed: Boolean = false,
    val running: Boolean = false,
    val granted: Boolean = false,
    val uid: Int = -1,
    val versionCode: Int = -1,
    val serviceBound: Boolean = false,
    /** 已授权，但特权服务连续多次绑定超时：问题多半在 Shizuku 那边，本应用重试解决不了。 */
    val bindStuck: Boolean = false,
) {
    val identity: String
        get() = when {
            uid == 2000 -> "uid 2000 · shell (adb)"
            uid == 0 -> "uid 0 · root"
            uid >= 0 -> "uid " + uid
            else -> "未知身份"
        }

    val conclusion: String
        get() = when {
            !installed -> "未安装"
            !running -> "未运行"
            !granted -> "未授权"
            else -> "已授权"
        }

    val reason: ActionResult.Reason?
        get() = when {
            !installed -> ActionResult.Reason.SHIZUKU_NOT_INSTALLED
            !running -> ActionResult.Reason.SHIZUKU_NOT_RUNNING
            !granted -> ActionResult.Reason.SHIZUKU_DENIED
            else -> null
        }

    val usable: Boolean get() = reason == null
}

/**
 * Shizuku 生命周期与特权服务的唯一持有者（PRD 21 · ShizukuManager）。
 *
 * 它同时实现 [PrivilegedBackend]：不可用时返回带原因的失败，而不是抛异常或静默返回。
 */
class ShizukuManager(
    private val context: Context,
    private val scope: CoroutineScope,
    /**
     * 生命周期里的每一步：binder 到没到、特权服务绑没绑上、什么时候掉的。
     *
     * 盘上记录里有过进程启动 20 秒后重连仍失败于「特权服务未连接」的情况 ——
     * 这句话既可能是 Shizuku 自己没起来，也可能是 user service 迟迟绑不上，
     * 而原来的日志里一点痕迹都没有，只能猜。
     */
    private val onEvent: (warn: Boolean, message: String, detail: String) -> Unit = { _, _, _ -> },
) : PrivilegedBackend {

    companion object {
        const val PERMISSION_REQUEST_CODE = 1101
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val BIND_NUDGE_INTERVAL_MS = 5_000L

        /** 请求绑定后等这么久还没回音，就认定这次绑定卡死，重置后重来；之后每次翻倍。 */
        private const val BIND_TIMEOUT_MS = 3_000L
        private const val BIND_TIMEOUT_MAX_MS = 30_000L

        /** 连续这么多次绑定超时（3 + 6 + 12s ≈ 21s）就认定是卡死，向用户提示去重启 Shizuku。 */
        private const val BIND_STUCK_ATTEMPTS = 3

        /**
         * 绑定卡死时的提示。
         *
         * 盘上见过的一例：Shizuku 被启动了两次，设备上同时跑着两个 shizuku_server。
         * 服务记录建在其中一个上，特权进程起来后却经 Shizuku App 报到另一个，
         * 回的是 `unable to find token`，于是每次都等满 30 秒超时。授权检查连哪个都能过，
         * 所以界面一直是「已授权」。同机其他依赖 user service 的应用会以同样的方式失败。
         */
        const val BIND_STUCK_HINT = "特权服务反复绑定超时 · 请彻底停止并重新启动 Shizuku（可能同时运行着多个服务端）"

        /** UserHandle.PER_USER_RANGE：uid / 100000 就是用户 id。 */
        private const val PER_USER_RANGE = 100_000
    }

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    /** 按键线程也会读（[injectReady]），所以必须 @Volatile。 */
    @Volatile
    private var service: IPrivilegedService? = null

    /** 最近一次请求绑定特权服务的时刻；0 表示还没请求过。 */
    @Volatile
    private var bindRequestedAtMs = 0L

    /** 特权服务最近一次连上的时刻；0 表示这个进程里还没连上过。 */
    @Volatile
    private var boundAtMs = 0L

    /** 等特权服务超时这件事只记一次，连上后再重新计。按键注入每一颗都会走到这里。 */
    @Volatile
    private var awaitTimeoutLogged = false

    /**
     * 特权服务的版本号，跟着每一次安装走。
     *
     * 原来写死成 4：覆盖安装后 Shizuku 那边还挂着上一个安装留下的同版本记录，
     * 新进程来绑定时它认为「同一个服务、同一个版本」，只把回调挂上去等那条旧记录启动 ——
     * 而那条记录永远起不来。盘上 19:08 那次重装之后，特权服务就再也没连上过，
     * 旋转每两秒失败一次。版本号一变，Shizuku 会丢掉旧记录、按新 apk 重新拉起服务。
     */
    private val serviceVersion: Int = runCatching {
        val updated = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        ((updated / 1000) % Int.MAX_VALUE).toInt().coerceAtLeast(1)
    }.getOrDefault(4)

    /**
     * daemon：主进程被杀时特权进程不跟着退。Athena 查杀本应用时从不碰 uid 2000 的进程，
     * 留下的这个既能把主进程拉回来（[setGuarded]），重启后也不必再花 1–3 秒重建它。
     */
    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, PrivilegedUserService::class.java.name)
    ).daemon(true).processNameSuffix("privileged").debuggable(false).version(serviceVersion)

    /** 交给特权进程的信物：它的讣告就是这个进程的死讯。 */
    private val lifeToken = android.os.Binder()

    /** 要不要让特权进程在本进程死后把它拉起来。每次连上特权服务都按它重新交代一遍。 */
    @Volatile
    private var guarded = false

    /** 守着一次绑定直到连上；超时就重置重绑。同一时刻只有一个。 */
    private val bindLock = Any()

    @Volatile
    private var bindWatchdog: Job? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = binder?.let { IPrivilegedService.Stub.asInterface(it) }
            _status.value = _status.value.copy(serviceBound = service != null)
            if (service != null) {
                boundAtMs = System.currentTimeMillis()
                awaitTimeoutLogged = false
                _status.value = _status.value.copy(bindStuck = false)
                onEvent(false, "特权服务已连接", "距请求绑定 " + sinceMs(bindRequestedAtMs) + "ms")
                scope.launch(Dispatchers.IO) { applyGuard() }
            } else {
                onEvent(true, "特权服务回调了连接，但 binder 为空", describe())
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            _status.value = _status.value.copy(serviceBound = false)
            onEvent(true, "特权服务断开", "已连 " + sinceMs(boundAtMs) + "ms")
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        refresh()
        onEvent(false, "Shizuku binder 已到位", describe())
        bindIfPossible()
    }

    private val binderDead = Shizuku.OnBinderDeadListener {
        service = null
        // Shizuku 都没了，这次绑定不会再有回音；binder 回来时由 binderReceived 重新发起
        synchronized(bindLock) { bindWatchdog?.cancel(); bindWatchdog = null }
        // Shizuku 重启过了，卡死的那批记录也随之没了，先不再提示
        _status.value = _status.value.copy(bindStuck = false)
        refresh()
        onEvent(true, "Shizuku binder 死亡", describe())
    }

    private val permissionResult =
        Shizuku.OnRequestPermissionResultListener { _, _ ->
            refresh()
            bindIfPossible()
        }

    fun start() {
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        refresh()
    }

    /** 重新查询真实状态。任何时刻 UI 想知道状态，都应该先调它。 */
    fun refresh() {
        val installed = isInstalled()
        val running = installed && runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = running && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        _status.value = ShizukuStatus(
            installed = installed,
            running = running,
            granted = granted,
            uid = if (running) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1,
            versionCode = if (running) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1,
            serviceBound = service != null,
            bindStuck = _status.value.bindStuck && service == null,
        )
    }

    fun requestPermission() {
        if (!_status.value.running) return
        runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }
        scope.launch { refresh() }
    }

    fun reconnect() {
        service = null
        synchronized(bindLock) { bindWatchdog?.cancel(); bindWatchdog = null }
        refresh()
        bindIfPossible()
    }

    /**
     * 发起绑定，并派一个看门狗守到连上为止。
     *
     * 只发一次 bindUserService 是不够的：Shizuku 那边的记录可能卡在「启动中」，
     * 之后再怎么重复请求，它都只是把回调挂上去继续等 —— 原来就是这样，
     * 每次调用都再请求一遍、空等 1 秒、失败，几分钟都连不上。
     * 看门狗超时后先把这条记录连同进程一起拆掉，再重新绑定。
     */
    private fun bindIfPossible() {
        if (!_status.value.granted || service != null) return
        synchronized(bindLock) {
            if (bindWatchdog?.isActive == true) return // 已有一次绑定在路上，交给看门狗
            requestBind()
            bindWatchdog = scope.launch(Dispatchers.IO) { watchBind() }
        }
    }

    private fun requestBind() {
        bindRequestedAtMs = System.currentTimeMillis()
        runCatching { Shizuku.bindUserService(userServiceArgs, connection) }
            .onFailure { onEvent(true, "请求绑定特权服务失败", it.javaClass.simpleName + " · " + it.message.orEmpty()) }
    }

    private suspend fun watchBind() {
        var timeout = BIND_TIMEOUT_MS
        var attempt = 1
        while (true) {
            var waited = 0L
            while (service == null && waited < timeout) {
                delay(100)
                waited += 100
            }
            // 连上了，或者 Shizuku 掉了 / 授权没了：后者等 binder 回来时会重新发起
            if (service != null || !_status.value.granted) return
            onEvent(
                true,
                "绑定特权服务 " + timeout / 1000 + "s 无回应，重置后重绑",
                "第 " + attempt + " 次 · " + describe(),
            )
            if (attempt == BIND_STUCK_ATTEMPTS) {
                _status.value = _status.value.copy(bindStuck = true)
                onEvent(true, BIND_STUCK_HINT, describe())
            }
            resetUserService()
            if (service != null) return
            requestBind()
            attempt++
            timeout = (timeout * 2).coerceAtMost(BIND_TIMEOUT_MAX_MS)
        }
    }

    /**
     * 把卡住的绑定彻底拆掉：先摘掉本地缓存的连接对象（否则新的请求还会复用它），
     * 再让 Shizuku 删掉服务记录并结束那个进程。两步各自失败都不影响后面重绑。
     */
    private fun resetUserService() {
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, false) }
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
    }

    /** 一行说清楚此刻的 Shizuku：给「特权服务未连接」这类失败配上下文。 */
    fun describe(): String {
        val s = _status.value
        return s.conclusion + " · " + s.identity +
            " · 特权服务=" + (if (service != null) "已连 " + sinceMs(boundAtMs) + "ms" else "未连") +
            " · 上次请求绑定=" + (if (bindRequestedAtMs == 0L) "从未" else sinceMs(bindRequestedAtMs).toString() + "ms 前")
    }

    private fun sinceMs(at: Long): Long = if (at == 0L) -1L else System.currentTimeMillis() - at

    private fun isInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun setGuarded(on: Boolean) {
        guarded = on
        scope.launch(Dispatchers.IO) { applyGuard() }
    }

    @Synchronized
    private fun applyGuard() {
        val svc = service ?: return
        val on = guarded
        runCatching { if (on) svc.guard(lifeToken, context.packageName) else svc.unguard() }
            .onSuccess { onEvent(false, if (on) "特权进程开始守护主进程" else "特权进程停止守护主进程", "") }
            .onFailure { onEvent(true, "交代守护失败", it.javaClass.simpleName + " · " + it.message.orEmpty()) }
    }

    // --- PrivilegedBackend ---------------------------------------------------

    override fun availability(): ActionResult {
        val reason = _status.value.reason
        return if (reason == null) ActionResult.OK else ActionResult.Failed(reason)
    }

    /**
     * 按键注入此刻能不能**立刻**用上。按键线程专用。
     *
     * 与 [availability] 不同：那一条只看 Shizuku 授没授权，特权服务没连上时照样说「可用」，
     * 于是映射拦下源键、注入再在 [awaitService] 里空等 1 秒后失败 —— 原键发不出去，
     * 目标键也没有，这颗键就哑了。按键路径不能等，也不能赌：没连上就是不可用，
     * 同时在后台催一次绑定，下一颗键多半就用得上了。
     */
    fun injectReady(): Boolean {
        if (_status.value.reason != null) return false
        if (service != null) return true
        requestBindAsync()
        return false
    }

    /** [injectReady] 为假时的原因，一句话。 */
    fun injectUnavailableReason(): String =
        _status.value.reason?.message ?: if (service == null) unboundMessage() else "可用"

    @Volatile
    private var lastBindNudgeMs = 0L

    /** 按键线程上不能做 binder 调用，绑定丢到后台；几秒内只催一次，免得打字时每颗键都催。 */
    private fun requestBindAsync() {
        val now = System.currentTimeMillis()
        if (now - lastBindNudgeMs < BIND_NUDGE_INTERVAL_MS) return
        lastBindNudgeMs = now
        scope.launch(Dispatchers.IO) { bindIfPossible() }
    }

    /**
     * 手里的特权服务 binder 已经死了，但 onServiceDisconnected 还没来（或者永远不来）。
     *
     * 特权进程被杀时这条回调并不可靠：`service` 留着一个死 binder，[awaitService]
     * 看它非空就直接交出去，每一次调用都立刻抛 DeadObjectException，而谁也不会再去绑定 ——
     * 盘上那串每两秒一次的「特权通道不可用」就是这么来的。
     */
    private fun dropDeadService(svc: IPrivilegedService, cause: Throwable?) {
        if (service !== svc) return
        service = null
        _status.value = _status.value.copy(serviceBound = false)
        onEvent(
            true,
            "特权服务 binder 已失效，重新绑定",
            (cause?.let { it.javaClass.simpleName + " · " } ?: "") + describe(),
        )
    }

    /**
     * 在特权服务上执行一次调用；binder 死了就丢掉、重绑、再试一次。
     *
     * 只重试 [android.os.DeadObjectException]：那表示调用根本没送到对面，重发不会重复执行。
     */
    private suspend fun <T> withService(call: (IPrivilegedService) -> T): Result<T> {
        repeat(2) { attempt ->
            val svc = awaitService()
                ?: return Result.failure(IllegalStateException(unavailableMessage()))
            try {
                return Result.success(call(svc))
            } catch (e: android.os.DeadObjectException) {
                dropDeadService(svc, e)
                if (attempt == 1) return Result.failure(IllegalStateException("特权服务已断开 · 重绑后仍失败", e))
            } catch (e: Exception) {
                return Result.failure(e)
            }
        }
        return Result.failure(IllegalStateException(unavailableMessage()))
    }

    /** 拿到特权服务；不可用或绑不上时返回 null。 */
    private suspend fun awaitService(): IPrivilegedService? {
        if (_status.value.reason != null) return null
        service?.let { if (!it.asBinder().isBinderAlive) dropDeadService(it, null) }
        if (service == null) {
            bindIfPossible()
            // 绑定是异步的，最多等 1s，避免第一次调用必然失败
            var waited = 0
            while (service == null && waited < 1000) {
                delay(50)
                waited += 50
            }
            if (service == null && !awaitTimeoutLogged) {
                awaitTimeoutLogged = true
                onEvent(true, "等了 1s 特权服务仍未连上", describe())
            }
        }
        return service
    }

    private fun unavailableMessage(): String =
        _status.value.reason?.message ?: unboundMessage()

    private fun unboundMessage(): String =
        if (_status.value.bindStuck) BIND_STUCK_HINT else "特权服务未连接"

    override suspend fun exec(command: String): Result<ShellResult> = withContext(Dispatchers.IO) {
        withService { it.exec(command) }.map { raw ->
            val newline = raw.indexOf('\n')
            if (newline < 0) ShellResult(raw.trim().toIntOrNull() ?: -1, "")
            else ShellResult(raw.substring(0, newline).trim().toIntOrNull() ?: -1, raw.substring(newline + 1))
        }
    }

    override suspend fun injectKey(keyCode: Int, metaState: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            withService { it.injectKey(keyCode, metaState) }.mapCatching { error ->
                if (error.isNotEmpty()) throw IllegalStateException(error)
            }
        }

    override suspend fun injectKeyState(keyCode: Int, metaState: Int, down: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            withService { it.injectKeyState(keyCode, metaState, down) }.mapCatching { error ->
                if (error.isNotEmpty()) throw IllegalStateException(error)
            }
        }

    override suspend fun injectSequence(steps: List<KeyChord.Step>, deviceId: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            val keyCodes = IntArray(steps.size) { steps[it].keyCode }
            val downs = IntArray(steps.size) { if (steps[it].down) 1 else 0 }
            val metas = IntArray(steps.size) { steps[it].metaState }
            withService { it.injectSequence(deviceId, keyCodes, downs, metas) }.mapCatching { error ->
                if (error.isNotEmpty()) throw IllegalStateException(error)
            }
        }

    // --- 剪贴板 --------------------------------------------------------------
    //
    // 和按键注入一样直接挂在这里、不经 LoggingBackend：内容是用户的私人文本，不进 shell 日志。

    /** 此刻能不能立刻走特权通道读写剪贴板（不等绑定）。 */
    fun clipboardReady(): Boolean = _status.value.reason == null && service != null

    private val userId: Int get() = android.os.Process.myUid() / PER_USER_RANGE

    suspend fun watchClipboard(sink: IClipSink): Result<Unit> = withContext(Dispatchers.IO) {
        withService { it.watchClipboard(sink, userId) }.mapCatching { error ->
            if (error.isNotEmpty()) throw IllegalStateException(error)
        }
    }

    suspend fun unwatchClipboard() = withContext(Dispatchers.IO) {
        service?.let { runCatching { it.unwatchClipboard() } }
        Unit
    }

    suspend fun readClipboard(): Result<String?> = withContext(Dispatchers.IO) {
        withService { it.readClipboard(userId) }
    }

    suspend fun writeClipboard(text: String): Result<Unit> = withContext(Dispatchers.IO) {
        withService { it.writeClipboard(text, userId) }.mapCatching { error ->
            if (error.isNotEmpty()) throw IllegalStateException(error)
        }
    }

    // --- 剪贴板读取闸门 ----------------------------------------------------

    suspend fun setClipboardReads(apps: Map<String, Int>, allow: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        if (apps.isEmpty()) return@withContext Result.success(Unit)
        val packages = apps.keys.toTypedArray()
        withService { it.setClipboardReads(packages, IntArray(packages.size) { i -> apps.getValue(packages[i]) }, allow) }
            .mapCatching { error -> if (error.isNotEmpty()) throw IllegalStateException(error) }
    }

    suspend fun allowClipboardReadFor(packageName: String, uid: Int, windowMs: Long): Result<Unit> =
        withContext(Dispatchers.IO) {
            withService { it.allowClipboardReadFor(packageName, uid, windowMs) }
                .mapCatching { error -> if (error.isNotEmpty()) throw IllegalStateException(error) }
        }

    /** 包名 → AppOpsManager.MODE_*，读不到的不在结果里。 */
    suspend fun clipboardReadModes(apps: Map<String, Int>): Result<Map<String, Int>> = withContext(Dispatchers.IO) {
        if (apps.isEmpty()) return@withContext Result.success(emptyMap())
        val packages = apps.keys.toTypedArray()
        withService { it.clipboardReadModes(packages, IntArray(packages.size) { i -> apps.getValue(packages[i]) }) }
            .map { modes -> packages.indices.filter { modes[it] >= 0 }.associate { packages[it] to modes[it] } }
    }

    suspend fun watchClipboardReads(sink: IClipReadSink): Result<Unit> = withContext(Dispatchers.IO) {
        withService { it.watchClipboardReads(sink) }
            .mapCatching { error -> if (error.isNotEmpty()) throw IllegalStateException(error) }
    }

    suspend fun unwatchClipboardReads() = withContext(Dispatchers.IO) {
        service?.let { runCatching { it.unwatchClipboardReads() } }
        Unit
    }

    // --- 无线调试配对 ------------------------------------------------------
    //
    // 也不经 LoggingBackend：配对码就是这台设备 adbd 的一把钥匙，不能落进 shell 日志。

    /** 特权服务此刻是不是以 root 运行：是的话 adbd 的端口直接 setprop 就改得了，用不着配对。 */
    val isRoot: Boolean get() = _status.value.usable && _status.value.uid == 0

    suspend fun startAdbPairing(serviceName: String, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        withService { it.startAdbPairing(serviceName, password) }.mapCatching { error ->
            if (error.isNotEmpty()) throw IllegalStateException(error)
        }
    }

    suspend fun stopAdbPairing() = withContext(Dispatchers.IO) {
        service?.let { runCatching { it.stopAdbPairing() } }
        Unit
    }

    override suspend fun getSetting(namespace: String, key: String): Result<String?> =
        exec("settings get " + namespace + " " + key).mapCatching { result ->
            if (!result.ok) throw IllegalStateException("exit " + result.exitCode + " · " + result.output.trim())
            val value = result.output.trim()
            if (value.isEmpty() || value == "null") null else value
        }

    override suspend fun putSetting(namespace: String, key: String, value: String): Result<Unit> =
        exec(settingsWriteCommand(namespace, key, value)).mapCatching {
            if (!it.ok) throw IllegalStateException(it.output.trim()) else Unit
        }
}

/**
 * 写一个 settings 值该发什么命令。
 *
 * 空值不能直接拼进去：`settings put secure key ` 少一个参数，系统回的是
 * `Bad arguments`，这次写入失败。重绑监听服务时「先把组件摘掉」那一步正好写空值 ——
 * 设备上只装了这一个无障碍服务时，摘掉之后那一串就是空的 —— 于是自动重连
 * 每一次都倒在第一步，用户只能自己去系统设置里关掉再打开。
 *
 * 空值改走 `settings delete`：对读取方来说「删掉」和「空字符串」是同一件事
 * （[ShizukuManager.getSetting] 两种都读成 null，系统读这一串时也一样）。
 *
 * 非空值一律引起来：命令最终交给 `sh -c`，值里只要有一个空格就会被拆成两个参数。
 */
fun settingsWriteCommand(namespace: String, key: String, value: String): String =
    if (value.isEmpty()) {
        "settings delete " + namespace + " " + key
    } else {
        "settings put " + namespace + " " + key + " " + shellQuote(value)
    }

private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
