package com.actionmental.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.actionmental.AppGraph
import com.actionmental.core.action.Action
import com.actionmental.platform.HttpReply
import com.actionmental.ui.screens.ResponseScreen
import com.actionmental.ui.theme.ActionmentalTheme
import java.util.concurrent.atomic.AtomicReference

/**
 * API 请求的结果页。请求在这里发：要输入的先输入，其余一打开就发；
 * 编排跑完的那一份响应由 [open] 直接带进来。
 *
 * 要显示的东西只在内存里交接（[handoff]），不进 Intent：响应可能很大，也不该落到系统的任务记录里。
 */
class ResponseActivity : ComponentActivity() {

    private class Launch(val request: Action.HttpRequest, val reply: HttpReply?)

    private var launch by mutableStateOf<Launch?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        take()
        val graph = AppGraph.get(this)
        setContent {
            val settings by graph.settingsRepository.settings.collectAsStateWithLifecycle()
            ActionmentalTheme(theme = settings.theme, language = settings.language, accent = settings.accent) {
                launch?.let { current ->
                    key(current) {
                        ResponseScreen(
                            request = current.request,
                            preset = current.reply,
                            fetch = { input -> graph.fetchForPage(current.request, input) },
                            onClose = ::finish,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take()
    }

    /** 进程被回收后系统重建的那一次手里没有东西，直接退出。 */
    private fun take() {
        val next = handoff.getAndSet(null)
        if (next != null) launch = next else if (launch == null) finish()
    }

    companion object {
        private val handoff = AtomicReference<Launch?>()

        fun open(context: Context, request: Action.HttpRequest, reply: HttpReply? = null) {
            handoff.set(Launch(request, reply))
            context.startActivity(
                Intent(context, ResponseActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
