package com.actionmental.platform

import com.actionmental.core.translate.*
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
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

/** Talks to any [ModelService] over the OpenAI Responses API; answers are never streamed or stored remotely. */
class ModelClient internal constructor(
    private val hasKey: (ModelService) -> Boolean,
    private val loadKey: (ModelService) -> CharArray?,
    private val connect: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
    private val timeoutMs: Long = 45_000,
) {
    constructor(secrets: SecretStore) : this({ secrets.has(it.secretKey) }, { secrets.load(it.secretKey) })

    /** Services the user added may need no key, such as one on the local network. */
    fun isReady(service: ModelService): Boolean = !service.builtIn || hasKey(service)

    suspend fun translate(request: TranslationRequest, keyDraft: String? = null): TranslationResult {
        request.validate()
        return respond(request.service, keyDraft, request.prompt, listOf(AskTurn(true, request.source)))
    }

    suspend fun ask(request: AskRequest): TranslationResult {
        request.validate()
        return respond(request.service, null, AskRequest.SYSTEM, request.turns)
    }

    /** [keyDraft] is used only for this request and is never stored. */
    suspend fun testConnection(service: ModelService, keyDraft: String? = null) {
        translate(TranslationRequest("Hello", TranslationSettings.DEFAULT_LANGUAGES[0], service), keyDraft)
    }

    suspend fun listModels(service: ModelService, keyDraft: String? = null): List<String> {
        if (!service.validAddress) throw TranslationException(TranslationFailure.INVALID_REQUEST)
        return executeRequest(service, keyDraft, "/models", null, ::parseModels)
    }

    private suspend fun respond(service: ModelService, keyDraft: String?, instructions: String, turns: List<AskTurn>) =
        executeRequest(service, keyDraft, "/responses", requestBody(service, instructions, turns), ::parseResponse)

    /** null when the service was saved without a key; a key that exists but cannot be read is an error. */
    private fun storedKey(service: ModelService): CharArray? = loadKey(service)
        ?: if (service.builtIn || hasKey(service)) throw TranslationException(TranslationFailure.MISSING_TOKEN) else null

    private suspend fun <T> executeRequest(
        service: ModelService,
        keyDraft: String?,
        path: String,
        body: String?,
        parse: (String) -> T,
    ): T {
        if (keyDraft != null && !ModelService.validKey(keyDraft)) throw TranslationException(TranslationFailure.AUTH)
        val answer = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<T> { continuation ->
                val activeConnection = AtomicReference<HttpURLConnection?>()
                continuation.invokeOnCancellation { runCatching { activeConnection.getAndSet(null)?.disconnect() } }
                try {
                    executor.execute {
                        var token: CharArray? = null
                        var connection: HttpURLConnection? = null
                        try {
                            if (!continuation.isActive) return@execute
                            token = keyDraft?.toCharArray() ?: storedKey(service)
                            connection = connect(service.baseUrl + path)
                            activeConnection.set(connection)
                            if (!continuation.isActive) return@execute
                            connection.requestMethod = if (body == null) "GET" else "POST"
                            connection.instanceFollowRedirects = false
                            connection.connectTimeout = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            connection.readTimeout = connection.connectTimeout
                            connection.doOutput = body != null
                            if (body != null) connection.setRequestProperty("Content-Type", "application/json")
                            token?.let { connection.setRequestProperty("Authorization", "Bearer " + String(it)) }
                            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                            val status = connection.responseCode
                            if (status !in 200..299) throw TranslationException(when (status) {
                                400, 422 -> TranslationFailure.INVALID_REQUEST
                                401, 403 -> TranslationFailure.AUTH
                                429 -> TranslationFailure.RATE_LIMIT
                                404, 405, 501 -> if (body == null) TranslationFailure.MODELS_UNSUPPORTED else TranslationFailure.RESPONSES_UNSUPPORTED
                                else -> TranslationFailure.HTTP
                            })
                            val bytes = connection.inputStream.use { input ->
                                val output = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    if (!continuation.isActive) return@execute
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (output.size() + count > MAX_RESPONSE) throw TranslationException(TranslationFailure.INCOMPLETE)
                                    output.write(buffer, 0, count)
                                }
                                output.toByteArray()
                            }
                            val result = parse(String(bytes, Charsets.UTF_8))
                            token?.fill('\u0000')
                            token = null
                            activeConnection.set(null)
                            connection.disconnect()
                            connection = null
                            if (continuation.isActive) continuation.resume(result)
                        } catch (error: Exception) {
                            val safe = when (error) {
                                is TranslationException -> error
                                is SocketTimeoutException -> TranslationException(TranslationFailure.TIMEOUT)
                                else -> TranslationException(TranslationFailure.NETWORK)
                            }
                            token?.fill('\u0000')
                            token = null
                            activeConnection.set(null)
                            runCatching { connection?.disconnect() }
                            connection = null
                            if (continuation.isActive) continuation.resumeWithException(safe)
                        } finally {
                            token?.fill('\u0000')
                            activeConnection.set(null)
                            runCatching { connection?.disconnect() }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    if (continuation.isActive) continuation.resumeWithException(TranslationException(TranslationFailure.NETWORK))
                }
            }
        }
        coroutineContext.ensureActive()
        return answer ?: throw TranslationException(TranslationFailure.TIMEOUT)
    }

    companion object {
        private const val MAX_RESPONSE = 4 * 1024 * 1024
        // Bound abandoned platform sockets even if a ROM does not promptly honor disconnect().
        private val executor = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue(), { runnable ->
            Thread(runnable, "model-client").apply { isDaemon = true }
        })
        private val json = Json { ignoreUnknownKeys = true }

        internal fun requestBody(service: ModelService, instructions: String, turns: List<AskTurn>): String = buildJsonObject {
            put("model", service.model)
            put("instructions", instructions)
            put("stream", false)
            // OpenAI keeps responses for 30 days unless told otherwise.
            put("store", false)
            service.effort?.let { putJsonObject("reasoning") { put("effort", it.wire) } }
            putJsonArray("input") {
                turns.forEachIndexed { index, turn ->
                    addJsonObject {
                        put("type", "message")
                        put("role", if (turn.fromUser) "user" else "assistant")
                        // Replayed answers use the output shape: OpenRouter requires id and status on them.
                        if (!turn.fromUser) { put("id", "msg_$index"); put("status", "completed") }
                        putJsonArray("content") {
                            addJsonObject {
                                put("type", if (turn.fromUser) "input_text" else "output_text")
                                put("text", turn.text)
                                if (!turn.fromUser) putJsonArray("annotations") {}
                            }
                        }
                    }
                }
            }
        }.toString()

        internal fun parseResponse(raw: String): TranslationResult = parsing(raw) { response ->
            when (response.string("status")) {
                "completed" -> Unit
                "incomplete" -> throw TranslationException(TranslationFailure.INCOMPLETE)
                else -> throw TranslationException(TranslationFailure.PROVIDER)
            }
            val text = StringBuilder()
            response["output"]!!.jsonArray.map { it.jsonObject }.filter { it.string("type") == "message" }.forEach { message ->
                message["content"]!!.jsonArray.map { it.jsonObject }.forEach { part ->
                    if (part.string("type") != "output_text") throw TranslationException(TranslationFailure.INCOMPLETE)
                    text.append(part.string("text")!!)
                }
            }
            if (text.isBlank()) throw TranslationException(TranslationFailure.EMPTY_RESPONSE)
            // Never silently salvage a partial or unclosed reasoning envelope as translated text.
            if (text.contains("<think>", ignoreCase = true) || text.contains("</think>", ignoreCase = true)) {
                throw TranslationException(TranslationFailure.INCOMPLETE)
            }
            TranslationResult(text.toString().trim())
        }

        /** Ids the settings could not save are left out rather than failing the whole list. */
        internal fun parseModels(raw: String): List<String> = parsing(raw) { response ->
            response["data"]!!.jsonArray.mapNotNull { it.jsonObject.string("id")?.takeIf(ModelService::validModel) }.distinct()
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun <T> parsing(raw: String, read: (JsonObject) -> T): T = try {
            val response = json.parseToJsonElement(raw).jsonObject
            if (response["error"].let { it != null && it != JsonNull }) throw TranslationException(TranslationFailure.PROVIDER)
            read(response)
        } catch (error: TranslationException) {
            throw error
        } catch (_: Exception) {
            throw TranslationException(TranslationFailure.PROVIDER)
        }
    }
}
