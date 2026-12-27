package com.actionmental.platform

import android.os.SystemClock
import com.actionmental.core.action.Action
import com.actionmental.core.action.ActionResult
import com.actionmental.core.action.TriggerFeedback
import com.actionmental.core.http.HttpCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset

/** 一次请求的全部结果：[result] 给提示条与日志，响应是图片时原始字节在 [image]。 */
class HttpReply(val result: ActionResult, val image: ByteArray? = null)

/**
 * API 请求动作的执行与密钥保管。用系统自带的 HttpURLConnection，不另引网络库。
 *
 * 响应按 Content-Type 分三种：文本（含 JSON）读到 [MAX_TEXT_BYTES]，图片读到 [MAX_IMAGE_BYTES]，
 * 其余二进制不读，只报类型与大小。[clipboard] 取当前剪贴板，给 `{{clipboard}}` 用。
 */
class HttpBackend(private val secrets: SecretStore, private val clipboard: suspend () -> String?) {

    fun hasKey(request: Action.HttpRequest): Boolean = secrets.has(request.secretKey)

    fun saveKey(request: Action.HttpRequest, key: String) = secrets.save(request.secretKey, key)

    suspend fun call(request: Action.HttpRequest): ActionResult = fetch(request).result

    /** [typedKey] 非空时用它（表单里「测试请求」还没保存的那份），否则用已保存的。 */
    suspend fun fetch(request: Action.HttpRequest, input: String? = null, typedKey: String? = null): HttpReply =
        withContext(Dispatchers.IO) {
            fun failed(reason: ActionResult.Reason, detail: String = "") = HttpReply(ActionResult.Failed(reason, detail))
            HttpCall.problem(request)?.let { return@withContext failed(ActionResult.Reason.HTTP_INVALID, it) }
            if (request.needsInput && input.isNullOrBlank()) return@withContext failed(ActionResult.Reason.HTTP_NEEDS_INPUT)
            val clip = if (request.usesClipboard) {
                clipboard()?.takeIf { it.isNotBlank() } ?: return@withContext failed(ActionResult.Reason.HTTP_NO_CLIPBOARD)
            } else null
            val key = if (request.auth == Action.HttpRequest.Auth.NONE) null
            else typedKey?.takeIf { it.isNotEmpty() }
                ?: secrets.load(request.secretKey)?.let { chars -> String(chars).also { chars.fill('\u0000') } }
                ?: return@withContext failed(ActionResult.Reason.HTTP_NO_KEY)
            val call = HttpCall.of(request, key, input?.trim(), clip?.trim())
            val timeout = request.timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS) * 1000
            val started = SystemClock.elapsedRealtime()
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(call.url).openConnection() as HttpURLConnection).apply {
                    requestMethod = call.method
                    connectTimeout = timeout
                    readTimeout = timeout
                    call.headers.forEach { (name, value) -> setRequestProperty(name, value) }
                }
                call.body?.let { body ->
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                val type = connection.contentType.orEmpty()
                val mime = type.substringBefore(';').trim().lowercase()
                val stream = if (status >= 400) connection.errorStream else runCatching { connection.inputStream }.getOrNull()
                val image = mime.startsWith("image/")
                val bytes = when {
                    stream == null -> ByteArray(0)
                    image -> readHead(stream, MAX_IMAGE_BYTES)
                    textual(mime) -> readHead(stream, MAX_TEXT_BYTES)
                    else -> ByteArray(0).also { stream.close() }
                }
                val meta = listOfNotNull(
                    "HTTP $status",
                    TriggerFeedback.seconds(SystemClock.elapsedRealtime() - started),
                    mime.takeIf { !textual(mime) },
                    connection.contentLengthLong.takeIf { it >= 0 && !textual(mime) }?.let { "${it / 1024} KB" },
                ).joinToString(" · ")
                val output = if (image) null else HttpCall.redact(String(bytes, charset(type)).trim(), key).ifEmpty { null }
                val result = if (status in 200..299) ActionResult.Ok(meta, output = output)
                else ActionResult.Failed(ActionResult.Reason.HTTP_STATUS, meta, output = output)
                // 超出上限的图片是截断的，解不出来，不如不给
                HttpReply(result, bytes.takeIf { image && it.isNotEmpty() && it.size < MAX_IMAGE_BYTES })
            } catch (e: IOException) {
                failed(ActionResult.Reason.HTTP_NETWORK, HttpCall.redact(describe(e, request.timeoutSeconds), key))
            } catch (e: IllegalArgumentException) {
                failed(ActionResult.Reason.HTTP_INVALID, HttpCall.redact(e.message.orEmpty(), key))
            } finally {
                connection?.disconnect()
            }
        }

    /** 没写类型的当文本：多数小接口不带 Content-Type。 */
    private fun textual(mime: String): Boolean =
        mime.isEmpty() || mime.startsWith("text/") || TEXT_MARKS.any { it in mime }

    private fun charset(contentType: String): Charset =
        contentType.substringAfter("charset=", "").substringBefore(';').trim().trim('"')
            .takeIf { it.isNotEmpty() }?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8

    private fun readHead(stream: InputStream, limit: Int): ByteArray = stream.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }

    private fun describe(e: IOException, timeoutSeconds: Int): String = when (e) {
        is java.net.SocketTimeoutException -> "超时 · $timeoutSeconds 秒内没有响应"
        is java.net.UnknownHostException -> "找不到主机 " + e.message.orEmpty()
        is java.net.ConnectException -> "连接被拒绝"
        is javax.net.ssl.SSLException -> "TLS 握手失败 · " + e.message.orEmpty()
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    companion object {
        const val MAX_TIMEOUT_SECONDS = 300
        private const val MAX_TEXT_BYTES = 256 * 1024
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        private val TEXT_MARKS = listOf("json", "xml", "javascript", "x-www-form-urlencoded", "yaml", "csv")
    }
}
