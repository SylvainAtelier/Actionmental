package com.actionmental.core.clip

import android.view.KeyEvent
import com.actionmental.core.key.KeyCombo

/**
 * 剪贴板读取屏障的规则：哪些应用该拦、哪些该放，哪些按键算用户主动粘贴，被拒的读取怎么归并。
 *
 * 纯函数，平台层照它去改 appops。只动「屏障自己改过的」应用：
 * 用户或 ROM 原本就拒掉的保持原样，关掉屏障时也不会被一并放开。
 */
object ClipGuardPolicy {

    /** AppOpsManager.MODE_*。 */
    const val MODE_ALLOWED = 0
    const val MODE_IGNORED = 1

    /**
     * 这个 op 上等于拒读：ClipboardService 只认 [MODE_ALLOWED]。出厂默认是 allow，系统自己不写它，
     * 只有旧版屏障「恢复」时写过，所以见到就改回 allow。
     */
    const val MODE_DEFAULT = 3

    /** 按下粘贴键后放行多久：应用在处理这颗键时就读完了，留足慢机器的余量。 */
    const val PASTE_WINDOW_MS = 1_500L

    /** 同一个应用在这段时间里反复读，只算同一次提示，计数照加。 */
    const val NOTICE_MERGE_MS = 60_000L

    data class Plan(
        /** 要改成 ignore 的。 */
        val deny: Set<String>,
        /** 要改回 allow 的。 */
        val release: Set<String>,
        /** 执行完之后由屏障管着的。 */
        val managed: Set<String>,
    )

    /**
     * @param installed 此刻装着的第三方应用（不含本应用）
     * @param allowed 用户放行的
     * @param managed 上一次由屏障改成 ignore 的
     * @param modes 回读到的当前模式；读不到的应用这一轮不动
     */
    fun reconcile(
        enabled: Boolean,
        installed: Set<String>,
        allowed: Set<String>,
        managed: Set<String>,
        modes: Map<String, Int>,
    ): Plan {
        val stuck = installed.filterTo(mutableSetOf()) { modes[it] == MODE_DEFAULT }
        if (!enabled) return Plan(emptySet(), (managed intersect installed) + stuck, emptySet())
        val targets = installed - allowed
        val deny = targets.filterTo(mutableSetOf()) { pkg ->
            val mode = modes[pkg] ?: return@filterTo false
            // 没管过却已是 ignore / errored：用户或 ROM 自己拒的，不接手
            if (pkg in managed) mode != MODE_IGNORED else mode == MODE_ALLOWED || mode == MODE_DEFAULT
        }
        val release = (managed intersect allowed intersect installed) + (stuck intersect allowed)
        return Plan(deny, release, (managed intersect targets) + deny)
    }

    /** 用户主动粘贴：Ctrl + V、Ctrl + Shift + V、Shift + Insert、粘贴键。 */
    fun isPaste(combo: KeyCombo): Boolean = when (combo.keyCode) {
        KeyEvent.KEYCODE_PASTE -> combo.modifiers == 0
        KeyEvent.KEYCODE_V -> combo.modifiers == KeyCombo.MOD_CTRL || combo.modifiers == (KeyCombo.MOD_CTRL or KeyCombo.MOD_SHIFT)
        KeyEvent.KEYCODE_INSERT -> combo.modifiers == KeyCombo.MOD_SHIFT
        else -> false
    }
}

/** 被拦下的读取，按应用归并。只在内存里：谁读过剪贴板本身也是隐私。 */
data class BlockedRead(val packageName: String, val count: Int, val lastAtMs: Long)

class ClipReadLog(private val clock: () -> Long = System::currentTimeMillis) {
    private val reads = LinkedHashMap<String, BlockedRead>()

    /** 记一次被拒；返回 true 表示该提示用户（距这个应用上一次超过 [ClipGuardPolicy.NOTICE_MERGE_MS]）。 */
    @Synchronized
    fun record(pkg: String): Boolean {
        val now = clock()
        val previous = reads.remove(pkg)
        reads[pkg] = BlockedRead(pkg, (previous?.count ?: 0) + 1, now)
        return previous == null || now - previous.lastAtMs >= ClipGuardPolicy.NOTICE_MERGE_MS
    }

    /** 最近的在前。 */
    @Synchronized
    fun snapshot(): List<BlockedRead> = reads.values.reversed()

    @Synchronized
    fun forget(pkg: String) {
        reads.remove(pkg)
    }

    @Synchronized
    fun clear() = reads.clear()
}
