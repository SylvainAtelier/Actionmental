package com.actionmental.platform

import android.content.Context
import com.actionmental.platform.sync.SyncCredentials
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class SpeechRecognitionFailure {
    MISSING_TOKEN, INVALID_TOKEN, INVALID_FILE, FILE_TOO_LARGE, AUTH, INSUFFICIENT_BALANCE,
    RATE_LIMIT, EMPTY_RESPONSE, RESPONSE_TOO_LARGE, PROVIDER, HTTP, NETWORK, TIMEOUT,
}

/** Contains only a stable UI reason, never remote text, credentials, paths, or a raw cause. */
class SpeechRecognitionException(val reason: SpeechRecognitionFailure) : Exception(reason.name)

/** Upload is done when [sent] reaches [total]; [text] is the transcript streamed so far. */
data class SpeechProgress(val sent: Long, val total: Long, val text: String)

class MiniMaxSpeechRecognizer internal constructor(
    private val loadToken: () -> CharArray?,
    private val storeToken: (String) -> Unit,
    private val removeToken: () -> Unit,
    private val tokenPresent: () -> Boolean,
    private val openConnection: () -> HttpURLConnection,
    private val timeoutMs: Long = MAX_TIMEOUT_MS,
    private val dedicatedPresent: () -> Boolean = tokenPresent,
) {
    constructor(context: Context) : this(SyncCredentials(context))
    private constructor(credentials: SyncCredentials) : this(
        { loadStoredToken(credentials::has, credentials::load) },
        { credentials.save(TOKEN_KEY, it) },
        { credentials.remove(TOKEN_KEY) },
        { credentials.has(TOKEN_KEY) || credentials.has(FALLBACK_TOKEN_KEY) },
        { URL(ENDPOINT).openConnection() as HttpURLConnection },
        dedicatedPresent = { credentials.has(TOKEN_KEY) },
    )

    init { require(timeoutMs in 1..MAX_TIMEOUT_MS) }

    fun hasToken(): Boolean = tokenPresent()

    /** Only the speech-specific key, not the translation fallback; settings show which one is in use. */
    fun hasDedicatedToken(): Boolean = dedicatedPresent()

    fun saveToken(token: String) {
        val value = token.trim()
        validateToken(value)
        storeToken(value)
    }

    /** Removes only the speech credential; translation fallback remains available. */
    fun clearToken() = removeToken()

    /**
     * Uploads [audio] and streams the transcript back. [fallback] is sent instead when the server rejects
     * [audio]'s format; a request that never reached the server is retried once. [onProgress] runs on a
     * worker thread.
     */
    suspend fun transcribe(audio: File, fallback: File? = null, onProgress: (SpeechProgress) -> Unit = {}): String {
        coroutineContext.ensureActive()
        validateFile(audio)
        val answer = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<String> { continuation ->
                val activeConnection = AtomicReference<HttpURLConnection?>()
                continuation.invokeOnCancellation {
                    runCatching { activeConnection.getAndSet(null)?.disconnect() }
                }
                try {
                    executor.execute {
                        var token: CharArray? = null
                        try {
                            if (!continuation.isActive) return@execute
                            // Presence must not decrypt credentials on a UI thread.
                            if (!tokenPresent()) fail(SpeechRecognitionFailure.MISSING_TOKEN)
                            val key = loadToken() ?: fail(SpeechRecognitionFailure.MISSING_TOKEN)
                            token = key
                            validateToken(String(key))
                            var file = audio
                            var reconnect = true
                            var result: String? = null
                            while (result == null) {
                                if (!continuation.isActive) return@execute
                                try {
                                    result = post(file, key, activeConnection, { continuation.isActive }, onProgress)
                                } catch (failure: Attempt) {
                                    when {
                                        failure.unsent && reconnect -> reconnect = false
                                        failure.rejected && fallback != null && file != fallback -> file = fallback
                                        else -> throw failure.error
                                    }
                                }
                            }
                            if (continuation.isActive) continuation.resume(result)
                        } catch (error: Exception) {
                            val safe = when (error) {
                                is SpeechRecognitionException -> error
                                is SocketTimeoutException -> SpeechRecognitionException(SpeechRecognitionFailure.TIMEOUT)
                                else -> SpeechRecognitionException(SpeechRecognitionFailure.NETWORK)
                            }
                            if (continuation.isActive) continuation.resumeWithException(safe)
                        } finally {
                            token?.fill('\u0000')
                            runCatching { activeConnection.getAndSet(null)?.disconnect() }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    if (continuation.isActive) continuation.resumeWithException(SpeechRecognitionException(SpeechRecognitionFailure.NETWORK))
                }
            }
        }
        coroutineContext.ensureActive()
        return answer ?: fail(SpeechRecognitionFailure.TIMEOUT)
    }

    /** One request; null only when the caller went away mid-stream. */
    private fun post(
        file: File,
        token: CharArray,
        active: AtomicReference<HttpURLConnection?>,
        isActive: () -> Boolean,
        onProgress: (SpeechProgress) -> Unit,
    ): String? {
        validateFile(file)
        val total = file.length()
        var connected = false
        val connection = openConnection()
        active.set(connection)
        try {
            val boundary = "minimax-" + UUID.randomUUID()
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            // Between bytes, not for the whole request: a stalled link fails fast and can be retried.
            connection.readTimeout = IDLE_TIMEOUT_MS
            connection.doOutput = true
            connection.setChunkedStreamingMode(8192)
            connection.setRequestProperty("Authorization", "Bearer " + String(token))
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setRequestProperty("Accept", "text/event-stream, application/json")
            var reported = -1L
            connection.outputStream.use { output ->
                connected = true
                writeMultipart(output, boundary, file) { sent ->
                    if (!isActive()) throw InterruptedIOException()
                    val step = sent * PROGRESS_STEPS / total
                    if (step != reported) { reported = step; onProgress(SpeechProgress(sent, total, "")) }
                }
            }
            val status = connection.responseCode
            if (status !in 200..299) throw Attempt(SpeechRecognitionException(httpFailure(status)),
                rejected = status == 400 || status == 415 || status == 422)
            return connection.inputStream.use { input ->
                readTranscript(input, isActive) { onProgress(SpeechProgress(total, total, it)) }
            }
        } catch (error: Attempt) {
            throw error
        } catch (error: SpeechRecognitionException) {
            throw error
        } catch (error: Exception) {
            // Nothing reached the server yet, so sending again cannot bill twice.
            if (!connected) throw Attempt(SpeechRecognitionException(
                if (error is SocketTimeoutException) SpeechRecognitionFailure.TIMEOUT else SpeechRecognitionFailure.NETWORK), unsent = true)
            throw error
        } finally {
            active.compareAndSet(connection, null)
            runCatching { connection.disconnect() }
        }
    }

    /** A failed request plus what the retry loop may do about it; never leaves [transcribe]. */
    private class Attempt(val error: SpeechRecognitionException, val unsent: Boolean = false, val rejected: Boolean = false) :
        Exception(null, null, false, false)

    companion object {
        const val ENDPOINT = "https://api.minimax.cn/v1/speech_to_text"
        internal const val TOKEN_KEY = "speech.minimax-cn"
        internal const val FALLBACK_TOKEN_KEY = "translation.minimax-cn"
        internal const val MAX_FILE_BYTES = 50L * 1024 * 1024
        internal const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_TIMEOUT_MS = 180_000L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val IDLE_TIMEOUT_MS = 45_000
        private const val PROGRESS_STEPS = 50
        private val json = Json { ignoreUnknownKeys = true }
        // Bounded workers contain sockets on devices that do not promptly honor disconnect().
        private val executor = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue(), { runnable ->
            Thread(runnable, "minimax-speech").apply { isDaemon = true }
        })

        internal fun loadStoredToken(has: (String) -> Boolean, load: (String) -> CharArray?): CharArray? =
            when {
                has(TOKEN_KEY) -> load(TOKEN_KEY)
                has(FALLBACK_TOKEN_KEY) -> load(FALLBACK_TOKEN_KEY)
                else -> null
            }

        internal fun validateFile(file: File) {
            if (!file.isFile || !file.canRead() || file.length() <= 0) fail(SpeechRecognitionFailure.INVALID_FILE)
            if (file.length() > MAX_FILE_BYTES) fail(SpeechRecognitionFailure.FILE_TOO_LARGE)
        }

        private fun validateToken(value: String) {
            if (value.isEmpty() || value.length > 8192 || value.any { it.code !in 33..126 }) {
                fail(SpeechRecognitionFailure.INVALID_TOKEN)
            }
        }

        internal fun httpFailure(status: Int): SpeechRecognitionFailure = when (status) {
            401, 403 -> SpeechRecognitionFailure.AUTH
            402 -> SpeechRecognitionFailure.INSUFFICIENT_BALANCE
            429 -> SpeechRecognitionFailure.RATE_LIMIT
            413 -> SpeechRecognitionFailure.FILE_TOO_LARGE
            else -> SpeechRecognitionFailure.HTTP
        }

        /** The filename is generated locally, never taken from an untrusted path. */
        internal fun writeMultipart(output: OutputStream, boundary: String, file: File, onSent: (Long) -> Unit = {}) {
            require(boundary.matches(Regex("[A-Za-z0-9-]{1,80}")))
            validateFile(file)
            val extension = file.extension.lowercase().takeIf { it in setOf("wav", "mp3", "m4a", "mp4", "flac", "ogg", "aac", "webm") } ?: "bin"
            val contentType = when (extension) {
                "wav" -> "audio/wav"
                "mp3" -> "audio/mpeg"
                "m4a", "mp4" -> "audio/mp4"
                "flac" -> "audio/flac"
                "ogg" -> "audio/ogg"
                "aac" -> "audio/aac"
                "webm" -> "audio/webm"
                else -> "application/octet-stream"
            }
            fun text(value: String) { output.write(value.toByteArray(Charsets.UTF_8)) }
            fun field(name: String, value: String) = text("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
            field("model", "asr-1.0")
            field("response_format", "json")
            field("stream", "true")
            text("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.$extension\"\r\nContent-Type: $contentType\r\n\r\n")
            var total = 0L
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_FILE_BYTES) fail(SpeechRecognitionFailure.FILE_TOO_LARGE)
                    output.write(buffer, 0, count)
                    onSent(total)
                }
            }
            if (total == 0L) fail(SpeechRecognitionFailure.INVALID_FILE)
            text("\r\n--$boundary--\r\n")
        }

        /**
         * SSE `data:` events carry `delta` text until `finish`; a body without events is plain JSON.
         * Each partial transcript goes to [onText]. Null only when [isActive] turned false.
         */
        internal fun readTranscript(input: InputStream, isActive: () -> Boolean = { true }, onText: (String) -> Unit = {}): String? {
            val reader = input.bufferedReader(Charsets.UTF_8)
            val raw = StringBuilder()
            val text = StringBuilder()
            var events = false
            while (true) {
                if (!isActive()) return null
                val line = reader.readLine() ?: break
                if (raw.length + text.length + line.length > MAX_RESPONSE_BYTES) fail(SpeechRecognitionFailure.RESPONSE_TOO_LARGE)
                if (!line.startsWith("data:")) {
                    if (!events) raw.append(line).append('\n')
                    continue
                }
                events = true
                val event = try { json.parseToJsonElement(line.removePrefix("data:").trim()).jsonObject }
                    catch (_: Exception) { fail(SpeechRecognitionFailure.PROVIDER) }
                if (event["error"].let { it != null && it != JsonNull }) fail(SpeechRecognitionFailure.PROVIDER)
                val status = event["base_resp"]?.let { it.jsonObject["status_code"]?.jsonPrimitive?.intOrNull }
                if (status != null && status != 0) fail(SpeechRecognitionFailure.PROVIDER)
                val delta = event["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (delta.isNotEmpty()) { text.append(delta); onText(text.toString()) }
                if (event["finish"]?.jsonPrimitive?.booleanOrNull == true) {
                    return text.toString().trim().ifEmpty { fail(SpeechRecognitionFailure.EMPTY_RESPONSE) }
                }
            }
            // A stream cut before `finish` is not a whole transcript.
            if (events) fail(SpeechRecognitionFailure.NETWORK)
            return parseResponse(raw.toString())
        }

        internal fun parseResponse(raw: String): String {
            try {
                val response = json.parseToJsonElement(raw).jsonObject
                if (response["error"] != null && response["error"] != JsonNull) fail(SpeechRecognitionFailure.PROVIDER)
                response["base_resp"]?.let { base ->
                    val status = base.jsonObject["status_code"]?.jsonPrimitive?.intOrNull
                        ?: fail(SpeechRecognitionFailure.PROVIDER)
                    if (status != 0) fail(SpeechRecognitionFailure.PROVIDER)
                }
                val text = response["text"]?.jsonPrimitive ?: fail(SpeechRecognitionFailure.PROVIDER)
                if (!text.isString) fail(SpeechRecognitionFailure.PROVIDER)
                return text.content.trim().ifEmpty { fail(SpeechRecognitionFailure.EMPTY_RESPONSE) }
            } catch (error: SpeechRecognitionException) {
                throw error
            } catch (_: Exception) {
                fail(SpeechRecognitionFailure.PROVIDER)
            }
        }

        private fun fail(reason: SpeechRecognitionFailure): Nothing = throw SpeechRecognitionException(reason)
    }
}
