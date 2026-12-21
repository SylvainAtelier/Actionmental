package com.actionmental.platform

import android.os.SystemClock
import com.actionmental.core.action.Action
import com.actionmental.core.action.ActionResult
import com.actionmental.core.action.TriggerFeedback
import com.actionmental.core.http.HttpCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * API 请求动作的执行与密钥保管。用系统自带的 HttpURLConnection，不另引网络库。
 *
 * 响应体只留开头 [MAX_BODY_CHARS] 个字符：结果卡和日志都只看得了这么多。
 */
class HttpBackend(private val secrets: SecretStore) {

    fun hasKey(request: Action.HttpRequest): Boolean = secrets.has(request.secretKey)

    fun saveKey(request: Action.HttpRequest, key: String) = secrets.save(request.secretKey, key)

    /** [typedKey] 非空时用它（表单里「测试请求」还没保存的那份），否则用已保存的。 */
    suspend fun call(request: Action.HttpRequest, typedKey: String? = null): ActionResult = withContext(Dispatchers.IO) {
        HttpCall.problem(request)?.let { return@withContext ActionResult.Failed(ActionResult.Reason.HTTP_INVALID, it) }
        val key = if (request.auth == Action.HttpRequest.Auth.NONE) null
        else typedKey?.takeIf { it.isNotEmpty() }
            ?: secrets.load(request.secretKey)?.let { chars -> String(chars).also { chars.fill('\u0000') } }
            ?: return@withContext ActionResult.Failed(ActionResult.Reason.HTTP_NO_KEY)
        val call = HttpCall.of(request, key)
        val started = SystemClock.elapsedRealtime()
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(call.url).openConnection() as HttpURLConnection).apply {
                requestMethod = call.method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                call.headers.forEach { (name, value) -> setRequestProperty(name, value) }
            }
            call.body?.let { body ->
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else runCatching { connection.inputStream }.getOrNull()
            val text = stream?.let(::readHead).orEmpty().trim()
            val meta = "HTTP " + status + " · " + TriggerFeedback.seconds(SystemClock.elapsedRealtime() - started)
            val output = HttpCall.redact(text, key).ifEmpty { null }
            if (status in 200..299) ActionResult.Ok(meta, output = output)
            else ActionResult.Failed(ActionResult.Reason.HTTP_STATUS, meta, output = output)
        } catch (e: IOException) {
            ActionResult.Failed(ActionResult.Reason.HTTP_NETWORK, HttpCall.redact(describe(e), key))
        } catch (e: IllegalArgumentException) {
            ActionResult.Failed(ActionResult.Reason.HTTP_INVALID, HttpCall.redact(e.message.orEmpty(), key))
        } finally {
            connection?.disconnect()
        }
    }

    private fun readHead(stream: InputStream): String = stream.bufferedReader().use { reader ->
        val buffer = CharArray(MAX_BODY_CHARS)
        var read = 0
        while (read < buffer.size) {
            val n = reader.read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        String(buffer, 0, read)
    }

    private fun describe(e: IOException): String = when (e) {
        is java.net.SocketTimeoutException -> "超时 · 15 秒内没有响应"
        is java.net.UnknownHostException -> "找不到主机 " + e.message.orEmpty()
        is java.net.ConnectException -> "连接被拒绝"
        is javax.net.ssl.SSLException -> "TLS 握手失败 · " + e.message.orEmpty()
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    private companion object {
        const val TIMEOUT_MS = 15_000
        const val MAX_BODY_CHARS = 4_000
    }
}
