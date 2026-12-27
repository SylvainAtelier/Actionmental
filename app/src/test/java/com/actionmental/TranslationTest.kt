package com.actionmental

import com.actionmental.core.translate.*
import com.actionmental.platform.ModelClient
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TranslationTest {
    private val target = TranslationLanguage("en", "English", "Translate into English.")
    private val service = ModelService("custom", "Custom", "https://api.example.com/v1", "model-a")
    private val request = TranslationRequest("你好", target, service)

    @Test fun stableLanguageIdsSurviveRenameAndSettingsSerialization() {
        val changed = target.copy(name = "Renamed", prompt = "Custom prompt")
        assertEquals(target.id, changed.id)
        val settings = TranslationSettings(languages = listOf(changed), lastTargetId = changed.id)
        val json = Json.encodeToString(TranslationSettings.serializer(), settings)
        assertEquals(settings, Json.decodeFromString(TranslationSettings.serializer(), json))
        assertFalse(json.contains("token", ignoreCase = true))
    }

    @Test fun cacheKeyIncludesSourcePromptModelAndStableTargetButNotDisplayName() {
        assertEquals(request.matchKey, request.copy(target = target.copy(name = "Renamed")).matchKey)
        assertNotEquals(request.matchKey, request.copy(source = "不同").matchKey)
        assertNotEquals(request.matchKey, request.copy(service = service.copy(model = "model-b")).matchKey)
        assertNotEquals(request.matchKey, request.copy(target = target.copy(prompt = "Other instruction")).matchKey)
        assertNotEquals(request.matchKey, request.copy(target = target.copy(id = "other")).matchKey)
    }

    @Test fun noSilentSourceTruncation() {
        expectFailure(TranslationFailure.INVALID_REQUEST) { request.copy(source = "x".repeat(8001)).validate() }
        request.copy(source = "x".repeat(8000)).validate()
    }

    @Test fun requestSeparatesInstructionFromUntrustedTextAndIsNotStoredRemotely() {
        val body = Json.parseToJsonElement(ModelClient.requestBody(service, "Rules", listOf(AskTurn(true, "Text")))).jsonObject
        assertEquals("model-a", body["model"]!!.jsonPrimitive.content)
        assertEquals("Rules", body["instructions"]!!.jsonPrimitive.content)
        assertEquals("Text", body["input"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        assertFalse(body["store"]!!.jsonPrimitive.boolean)
        assertNull(body["reasoning"])
        val low = Json.parseToJsonElement(ModelClient.requestBody(service.copy(effort = ReasoningEffort.LOW), "", emptyList())).jsonObject
        assertEquals("low", low["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }

    @Test fun askTrimsOldestExchangesAndKeepsTurnOrder() {
        val long = "x".repeat(AskRequest.MAX_CONTEXT / 2)
        val history = listOf(AskTurn(true, long), AskTurn(false, long), AskTurn(true, "q2"), AskTurn(false, "a2"))
        val ask = AskRequest.of(history, "q3", service)
        assertEquals(listOf("q2", "a2", "q3"), ask.turns.map { it.text })
        ask.validate()
        expectFailure(TranslationFailure.INVALID_REQUEST) { ask.copy(turns = ask.turns.dropLast(1)).validate() }

        val input = Json.parseToJsonElement(ModelClient.requestBody(service, AskRequest.SYSTEM, ask.turns)).jsonObject["input"]!!.jsonArray
            .map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "user"), input.map { it["role"]!!.jsonPrimitive.content })
        assertEquals("completed", input[1]["status"]!!.jsonPrimitive.content)
        assertEquals("output_text", input[1]["content"]!!.jsonArray.single().jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test fun answerExcludesReasoning() {
        val reasoning = """{"type":"reasoning","summary":[],"content":[{"type":"reasoning_text","text":"private thought"}]}"""
        assertEquals("Hello", ModelClient.parseResponse(response(output = "$reasoning,${message()}")).text)
    }

    @Test fun rejectsTruncatedRefusedFailedAndEmptyAnswers() {
        fun rejects(kind: TranslationFailure, raw: String) = expectFailure(kind) { ModelClient.parseResponse(raw) }
        rejects(TranslationFailure.INCOMPLETE, response(status = "incomplete"))
        rejects(TranslationFailure.INCOMPLETE, response(output = message("""{"type":"refusal","refusal":"No"}""")))
        rejects(TranslationFailure.INCOMPLETE, response(output = message("""{"type":"output_text","text":"<think>unfinished"}""")))
        rejects(TranslationFailure.EMPTY_RESPONSE, response(output = ""))
        rejects(TranslationFailure.PROVIDER, response(status = "failed"))
        rejects(TranslationFailure.PROVIDER, """{"error":{"message":"secret"}}""")
        rejects(TranslationFailure.PROVIDER, "{broken")
    }

    @Test fun credentialsAreNotSentInBodyAndRedirectsDisabled() = runBlocking {
        val connection = FakeConnection(response())
        val token = "secret-token".toCharArray()
        val result = client(connection, token).translate(request)
        assertEquals("Hello", result.text)
        assertEquals("https://api.example.com/v1/responses", requested)
        assertEquals("Bearer secret-token", connection.getRequestProperty("Authorization"))
        assertFalse(connection.output.toString("UTF-8").contains("secret-token"))
        assertFalse(connection.instanceFollowRedirects)
        assertTrue(token.all { it == '\u0000' })
        assertTrue(connection.disconnected)
    }

    @Test fun transportErrorDoesNotExposeTokenOrRawCause() = runBlocking {
        val connection = FakeConnection(response(), status = 401)
        try { client(connection).translate(request); fail() } catch (error: TranslationException) {
            assertEquals(TranslationFailure.AUTH, error.kind)
            assertNull(error.cause)
            assertFalse(error.toString().contains("secret-token"))
        }
    }

    @Test fun onlyTheBuiltInServiceRequiresAKeyAndUnreadableKeysStopTheRequest() = runBlocking {
        val connection = FakeConnection(response())
        fun client(saved: Boolean) = ModelClient({ saved }, { null }, { requested = it; connection })
        listOf(client(false) to request.copy(service = ModelService.MINIMAX), client(true) to request).forEach { (client, blocked) ->
            try { client.translate(blocked); fail() } catch (error: TranslationException) {
                assertEquals(TranslationFailure.MISSING_TOKEN, error.kind)
            }
        }
        assertEquals("", requested)
        assertEquals("Hello", client(false).translate(request).text)
        assertNull(connection.getRequestProperty("Authorization"))
    }

    @Test fun cancellationDisconnectsAnInFlightRequest() = runBlocking {
        val connection = FakeConnection(response(), block = true)
        val job = launch(Dispatchers.Default) { client(connection).translate(request) }
        assertTrue(withContext(Dispatchers.IO) { connection.started.await(3, TimeUnit.SECONDS) })
        job.cancelAndJoin()
        assertTrue(connection.disconnected)
        assertTrue(job.isCancelled)
    }

    @Test fun totalTimeoutDisconnectsAndNeverReturnsPartialSuccess() = runBlocking {
        val connection = FakeConnection(response(), block = true)
        try { client(connection, timeout = 100).translate(request); fail() } catch (error: TranslationException) {
            assertEquals(TranslationFailure.TIMEOUT, error.kind)
            assertTrue(connection.disconnected)
        }
    }

    private fun message(part: String = """{"type":"output_text","text":"Hello","annotations":[]}""") =
        """{"type":"message","role":"assistant","status":"completed","content":[$part]}"""

    private fun response(status: String = "completed", output: String = message()) =
        """{"object":"response","status":"$status","error":null,"output":[$output]}"""

    private var requested = ""

    private fun expectFailure(kind: TranslationFailure, block: () -> Unit) {
        try { block(); fail("Expected $kind") } catch (error: TranslationException) { assertEquals(kind, error.kind) }
    }

    private fun client(connection: FakeConnection, token: CharArray = "secret-token".toCharArray(), timeout: Long = 45000) =
        ModelClient({ true }, { token }, { requested = it; connection }, timeout)

    private class FakeConnection(private val response: String, private val status: Int = 200, private val block: Boolean = false) :
        HttpURLConnection(URL("https://api.example.com/v1/responses")) {
        val output = ByteArrayOutputStream()
        val started = CountDownLatch(1)
        private val released = CountDownLatch(1)
        @Volatile var disconnected = false
        override fun disconnect() { disconnected = true; released.countDown() }
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getOutputStream() = output
        override fun getResponseCode(): Int {
            started.countDown()
            if (block) released.await(3, TimeUnit.SECONDS)
            return status
        }
        override fun getInputStream() = ByteArrayInputStream(response.toByteArray())
    }
}
