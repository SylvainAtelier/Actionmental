package com.actionmental.ui.screens

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text as RawText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.actionmental.ui.AppViewModel
import com.actionmental.ui.components.AmCard
import com.actionmental.ui.components.AmLabel
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.components.AmSwitch
import com.actionmental.ui.components.StatusDot
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.i18n.localize
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors

/**
 * 剪贴板读取屏障：开关、此刻拦不拦得住、最近拦下了谁、放行了谁。
 *
 * 被拦下的读取多是应用切到前台时的嗅探；要粘贴时按 Ctrl + V 或用面板写入，都不必放行。
 * 所以「允许读取」放在这一页，而不是放在会被误触的浮层提示上。
 */
@Composable
fun ClipGuardCard(vm: AppViewModel) {
    val c = amColors
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val guard by vm.clipGuard.collectAsStateWithLifecycle()

    // 看到这一页就算看过了，按钮上的角标清零
    LaunchedEffect(guard.unseen) { if (guard.unseen > 0) vm.markClipGuardSeen() }

    AmCard(Modifier.fillMaxWidth(), alert = guard.degraded) {
        AmLabel("读取屏障 · GUARD")
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(
                when {
                    !settings.clipGuard -> c.inkFaint
                    guard.active -> c.ok
                    else -> c.warn
                },
            )
            Column(Modifier.weight(1f)) {
                Text("拦截应用读取剪贴板", style = AmType.body, color = c.ink)
                RawText(
                    when {
                        !settings.clipGuard -> localize("未开启 · 应用照常读取剪贴板")
                        guard.active -> (localize("已保护") + " " + guard.protectedCount + " " + localize("个应用 · 按 Ctrl+V 粘贴时只放行当前应用")).trim()
                        guard.degraded -> localize("Shizuku 未连接 · 拒读仍生效，Ctrl+V 暂时粘贴不了，可用剪贴板面板写入")
                        status.shizuku.usable -> localize("已开启 · 正在连接特权服务")
                        else -> localize("已开启 · 需要 Shizuku") + "（" + localize(status.shizuku.conclusion) + "）"
                    },
                    style = AmType.data,
                    color = c.inkFaint,
                )
            }
            AmSwitch(settings.clipGuard, onCheckedChange = vm::setClipGuard, label = "拦截应用读取剪贴板")
        }
        Spacer(Modifier.height(AmSpace.s2))
        Text(
            "只管第三方应用，系统应用不受影响。面板里点一条写进输入框照常可用；" +
                "应用切到前台时偷读剪贴板会被拦下，并在屏幕边缘按钮旁提示。关闭后恢复所有被拦截的应用。",
            style = AmType.secondary,
            color = c.inkFaint,
        )

        if (settings.clipGuard && guard.blocked.isNotEmpty()) {
            Spacer(Modifier.height(AmSpace.s2))
            AmLabel("最近拦截 · BLOCKED")
            guard.blocked.forEach { read ->
                Spacer(Modifier.height(6.dp))
                AppRow(
                    title = vm.appLabel(read.packageName),
                    detail = "×" + read.count + " · " + DateFormat.getTimeFormat(context).format(java.util.Date(read.lastAtMs)),
                    action = "允许读取",
                    accent = false,
                    onAction = { vm.allowClipRead(read.packageName) },
                )
            }
        }

        if (settings.clipGuardAllowed.isNotEmpty()) {
            Spacer(Modifier.height(AmSpace.s2))
            AmLabel("已放行 · ALLOWED")
            settings.clipGuardAllowed.sortedBy(vm::appLabel).forEach { pkg ->
                Spacer(Modifier.height(6.dp))
                AppRow(
                    title = vm.appLabel(pkg),
                    detail = pkg,
                    action = "恢复拦截",
                    accent = true,
                    onAction = { vm.denyClipRead(pkg) },
                )
            }
        }
    }
}

@Composable
private fun AppRow(title: String, detail: String, action: String, accent: Boolean, onAction: () -> Unit) {
    val c = amColors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            RawText(title, style = AmType.body, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            RawText(detail, style = AmType.data, color = c.inkFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        AmSecondaryButton(action, onClick = onAction, accent = accent)
    }
}
