package com.actionmental.platform.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.actionmental.R
import com.actionmental.core.action.ActionResult
import com.actionmental.core.sync.SyncBaseline
import com.actionmental.core.sync.SyncConfig
import com.actionmental.core.sync.SyncEngine
import com.actionmental.core.sync.SyncProgress
import com.actionmental.core.sync.SyncReport
import com.actionmental.core.sync.SyncSummary
import com.actionmental.service.SyncCancelReceiver
import com.actionmental.service.SyncService
import com.hierynomus.mserref.NtStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 文件夹同步的统筹：校验前提、在后台线程跑引擎、把进度与结果交给通知。
 *
 * 同一时刻只跑一个同步。这是有意的：两个同步抢同一条 Wi-Fi 与同一块闪存，总时间不会更短，
 * 却会让进度、取消、通知都变成要排队说清楚的事；连按两下快捷键也自然落在这一条规则里 ——
 * 第二下得到「已有同步正在进行」，而不是第二个任务。
 *
 * 引擎跑在自己的协程域里，不依赖前台服务是否起得来：Android 12 以后从后台拉起前台服务可能被拒，
 * 被拒时同步照常进行，只是通知退化为普通通知。前台服务只负责「让系统知道这个进程正在干活」。
 */
class SyncBackend(
    private val context: Context,
    private val credentials: com.actionmental.platform.SecretStore,
    private val translate: (String) -> String,
) {
    data class Running(
        val config: SyncConfig,
        val progress: SyncProgress = SyncProgress(),
        val startedAt: Long = System.currentTimeMillis(),
        /** 平滑后的传输速度；没在传时为 0。 */
        val bytesPerSecond: Long = 0,
        private val sampledAt: Long = 0,
        private val sampledBytes: Long = 0,
    ) {
        /** 换上新进度，顺手更新速度：每半秒取一次样，指数平滑，单个大文件卡一下不会让数字乱跳。 */
        fun advance(p: SyncProgress, now: Long = android.os.SystemClock.elapsedRealtime()): Running {
            if (sampledAt == 0L) return copy(progress = p, sampledAt = now, sampledBytes = p.bytes)
            val dt = now - sampledAt
            if (dt < SPEED_SAMPLE_MS) return copy(progress = p)
            val instant = (p.bytes - sampledBytes).coerceAtLeast(0) * 1000 / dt
            val speed = if (bytesPerSecond == 0L) instant else (bytesPerSecond * 0.7 + instant * 0.3).toLong()
            return copy(progress = p, bytesPerSecond = speed, sampledAt = now, sampledBytes = p.bytes)
        }
    }

    /** 一次同步的结果与结束时间，按 [SyncConfig.key] 记在内存里，供配置页显示「上次同步」。 */
    data class Finished(val report: SyncReport, val at: Long)

    private val _last = MutableStateFlow<Map<String, Finished>>(emptyMap())
    val last: StateFlow<Map<String, Finished>> = _last.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notifications = NotificationManagerCompat.from(context)

    private val _state = MutableStateFlow<Running?>(null)
    val state: StateFlow<Running?> = _state.asStateFlow()

    @Volatile private var engine: SyncEngine? = null
    @Volatile private var cancelRequested = false
    private var renderJob: kotlinx.coroutines.Job? = null

    /** 一次同步结束（含失败、取消）后回调。用来更新顶部提示与事件日志。 */
    @Volatile var onFinished: ((SyncConfig, SyncReport) -> Unit)? = null

    // --- 前提 ----------------------------------------------------------------

    /** 读写 `/storage/emulated/0` 下任意目录要这项权限；Android 10 及以下没有等价的免 SAF 办法。 */
    fun storageGranted(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    fun storageSettingsIntent(): Intent {
        val direct = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (direct.resolveActivity(context.packageManager) != null) return direct
        return Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun hasPassword(key: String): Boolean = credentials.has(key)

    fun savePassword(key: String, password: String) = credentials.save(key, password)

    private fun networkProblem(wifiOnly: Boolean): ActionResult.Reason? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork) ?: return ActionResult.Reason.SYNC_NETWORK
        if (!wifiOnly) return null
        val local = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        // 经 VPN 回家的手机，底层是 Wi-Fi 时 VPN 网络也会标成不计费
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return if (local || unmetered) null else ActionResult.Reason.SYNC_WIFI_ONLY
    }

    // --- 启动 / 取消 ----------------------------------------------------------

    /** 快捷键回调所在的线程调用它：这里只做内存里的校验，网络与磁盘都在后台协程里。 */
    fun start(config: SyncConfig): ActionResult {
        if (!config.complete) return ActionResult.Failed(ActionResult.Reason.SYNC_INCOMPLETE)
        if (!storageGranted()) return ActionResult.Failed(ActionResult.Reason.SYNC_STORAGE_DENIED)
        if (config.username.isNotBlank() && !credentials.has(config.key)) {
            return ActionResult.Failed(ActionResult.Reason.SYNC_NO_PASSWORD)
        }
        networkProblem(config.wifiOnly)?.let { return ActionResult.Failed(it) }

        val running = Running(config)
        if (!_state.compareAndSet(null, running)) {
            return ActionResult.Failed(ActionResult.Reason.SYNC_RUNNING, _state.value?.config?.displayName.orEmpty())
        }
        cancelRequested = false
        promote()
        scope.launch { execute(config) }
        renderJob?.cancel()
        renderJob = scope.launch { renderLoop() }
        return ActionResult.Ok(translate("同步已开始"))
    }

    /** [start] 并等到这一次同步结束：编排里的下一步要等它传完。 */
    suspend fun run(config: SyncConfig): ActionResult {
        val since = System.currentTimeMillis()
        val started = start(config)
        if (started !is ActionResult.Ok) return started
        val report = last.first { (it[config.key]?.at ?: 0L) >= since }.getValue(config.key).report
        val line = SyncSummary.line(report) { it }
        return if (report.succeeded) ActionResult.Ok(line)
        else ActionResult.Failed(ActionResult.Reason.EXECUTION_FAILED, line)
    }

    fun cancel() {
        cancelRequested = true
        engine?.cancel()
    }

    fun discover() = NasDiscovery(context).discover()

    /**
     * 配置表单浏览 NAS 用：输入了密码就用输入的，否则用这个动作已保存的密码。
     * 失败时异常信息已翻成能照着改的一句话。
     */
    suspend fun openBrowser(host: String, username: String, typedPassword: String, key: String): NasBrowser =
        withContext(Dispatchers.IO) {
            val password = typedPassword.takeIf { it.isNotEmpty() }?.toCharArray()
                ?: credentials.load(key)
                ?: if (username.isBlank()) CharArray(0) else throw IllegalStateException(translate("请输入密码"))
            try {
                NasBrowser.open(host, SMB_PORT, username, password)
            } catch (e: Throwable) {
                val status = (e as? com.hierynomus.mssmb2.SMBApiException)?.status
                val guestRefused = username.isBlank() &&
                    (status == NtStatus.STATUS_LOGON_FAILURE || status == NtStatus.STATUS_ACCESS_DENIED)
                throw IllegalStateException(
                    if (guestRefused) translate("这台 NAS 不允许访客 · 请填写账户") else SmbConnection.describe(e),
                    e,
                )
            } finally {
                password.fill('\u0000')
            }
        }

    private fun promote() {
        try {
            context.startForegroundService(Intent(context, SyncService::class.java))
        } catch (_: Exception) {
            // 从后台拉前台服务可能被系统拒绝。同步不依赖它，照常进行，通知退化为普通通知
        }
    }

    // --- 执行 ----------------------------------------------------------------

    private suspend fun execute(config: SyncConfig) {
        var report: SyncReport
        try {
            report = runEngine(config)
        } catch (e: CancellationException) {
            _state.value = null
            throw e
        } catch (e: Throwable) {
            report = SyncReport(aborted = SmbConnection.describe(e))
        }
        engine = null
        _state.value = null
        notifications.cancel(PROGRESS_ID)
        notifyResult(config, report)
        _last.update { it + (config.key to Finished(report, System.currentTimeMillis())) }
        onFinished?.invoke(config, report)
    }

    private suspend fun runEngine(config: SyncConfig): SyncReport {
        val password = if (config.username.isBlank()) CharArray(0)
        else credentials.load(config.key) ?: return SyncReport(aborted = "没有保存 NAS 密码 · 请在动作里重新输入")

        val connection = try {
            SmbConnection.open(config, password)
        } finally {
            password.fill('\u0000')
        }
        connection.use {
            if (cancelRequested) return SyncReport(cancelled = true)
            val file = baselineFile(config)
            val signature = SyncBaseline.signature(config)
            val engine = SyncEngine(
                local = LocalSide(File(config.localPath)),
                remote = SmbSide(connection.share, config.remoteRoot),
                config = config,
                baseline = SyncBaseline.load(file, signature),
                onProgress = { p -> _state.update { it?.advance(p) } },
            )
            this.engine = engine
            if (cancelRequested) engine.cancel()
            val outcome = engine.run()
            // 无论是完整跑完、中途取消还是出错，已经做完的部分都要记账，
            // 否则下一次会把它们当成没同步过
            runCatching { SyncBaseline.save(file, signature, outcome.baseline) }
            return outcome.report
        }
    }

    private fun baselineFile(config: SyncConfig) = File(File(context.filesDir, "sync"), config.key + ".tsv")

    // --- 通知 ----------------------------------------------------------------

    /** 进度通知。限频：一个有成千上万个小文件的目录，每秒会产生很多次进度，通知不需要每次都动。 */
    private suspend fun renderLoop() {
        while (true) {
            val running = _state.value ?: return
            postProgress(running)
            delay(PROGRESS_INTERVAL_MS)
        }
    }

    /** 前台服务启动时用它作为第一条通知，之后由 [renderLoop] 原地更新。 */
    fun progressNotification(running: Running? = _state.value): android.app.Notification {
        ensureChannels()
        val name = running?.config?.displayName ?: translate("文件夹同步")
        val p = running?.progress ?: SyncProgress()
        val text = SyncSummary.progress(p, running?.bytesPerSecond ?: 0, translate)
        val fraction = p.fraction
        val detail = listOf(SyncSummary.breakdown(p, translate), p.current).filter { it.isNotEmpty() }.joinToString("\n")
        val cancel = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, SyncCancelReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_logo_mark)
            .setContentTitle(name)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (detail.isEmpty()) text else text + "\n" + detail))
            .setSubText(fraction?.let(SyncSummary::percent))
            .setProgress(100, ((fraction ?: 0f) * 100).toInt(), fraction == null)
            // 系统自己走的计时：不用为了跳秒数每秒重发一次通知
            .setWhen(running?.startedAt ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, translate("取消"), cancel)
            .setContentIntent(openApp())
            .build()
    }

    private fun postProgress(running: Running) {
        if (!notifications.areNotificationsEnabled()) return
        try {
            notifications.notify(PROGRESS_ID, progressNotification(running))
        } catch (_: SecurityException) {
        }
    }

    private fun notifyResult(config: SyncConfig, report: SyncReport) {
        if (!notifications.areNotificationsEnabled()) return
        ensureChannels()
        val t = translate
        val ok = report.succeeded
        val summary = SyncSummary.line(report, t)
        val body = buildString {
            append(summary)
            SyncSummary.meta(report).takeIf { it.isNotEmpty() }?.let { append("\n").append(it) }
            SyncSummary.failures(report, t = t).takeIf { it.isNotEmpty() }?.let { append("\n\n").append(it) }
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_logo_mark)
            .setContentTitle(SyncSummary.title(config.displayName, report, t))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            // 成功安静地躺着；有失败才值得响一下
            .setPriority(if (ok) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(ok)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        try {
            notifications.notify(RESULT_BASE + (config.key.hashCode() and 0xFFF), notification)
        } catch (_: SecurityException) {
        }
    }

    private fun ensureChannels() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, translate("文件夹同步进度"), NotificationManager.IMPORTANCE_LOW).apply {
                description = translate("同步进行时显示进度，可以在这里取消。")
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RESULT, translate("文件夹同步结果"), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = translate("每次文件夹同步结束后报告结果；失败时提醒。")
                setShowBadge(false)
            }
        )
    }

    private fun openApp(): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val PROGRESS_ID = 4301
        private const val SMB_PORT = 445
        private const val RESULT_BASE = 12000
        private const val CHANNEL_PROGRESS = "sync_progress"
        private const val CHANNEL_RESULT = "sync_result"
        private const val PROGRESS_INTERVAL_MS = 1_000L
        private const val SPEED_SAMPLE_MS = 500L
    }
}
