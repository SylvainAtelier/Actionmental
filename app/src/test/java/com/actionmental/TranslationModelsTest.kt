package com.actionmental

import com.actionmental.core.translate.ModelService
import com.actionmental.core.translate.TranslationException
import com.actionmental.core.translate.TranslationFailure
import com.actionmental.platform.ModelClient
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TranslationModelsTest {
    private val service = ModelService("custom", "Custom", "https://api.example.com/v1", "model-a")

    @Test fun draftKeyIsUsedInsteadOfTheStoredOne() = runBlocking {
        val connection = FakeConnection(page("model-b"))
        var requested = ""
        val client = ModelClient({ true }, { error("The stored key must not be read") }, { requested = it; connection })
        assertEquals(listOf("model-b"), client.listModels(service, "draft-token"))
        assertEquals("https://api.example.com/v1/models", requested)
        assertEquals("GET", connection.requestMethod)
        assertEquals("Bearer draft-token", connection.getRequestProperty("Authorization"))
        assertFalse(connection.instanceFollowRedirects)
        assertTrue(connection.disconnected)
    }

    @Test fun unusableIdsAreLeftOutOfTheList() {
        assertEquals(listOf("model-a"), ModelClient.parseModels("""{"object":"list","data":[{"id":"model-a"},{"id":"bad id"},{"id":12},{"id":"model-a"}]}"""))
    }

    @Test fun failuresAreTypedAndNeverExposeRawProviderBodies() = runBlocking {
        listOf(
            401 to TranslationFailure.AUTH, 403 to TranslationFailure.AUTH,
            404 to TranslationFailure.MODELS_UNSUPPORTED, 405 to TranslationFailure.MODELS_UNSUPPORTED,
            501 to TranslationFailure.MODELS_UNSUPPORTED, 429 to TranslationFailure.RATE_LIMIT,
            302 to TranslationFailure.HTTP, 500 to TranslationFailure.HTTP,
        ).forEach { (status, kind) ->
            try { client(FakeConnection("secret-token provider response", status)).listModels(service); fail() }
            catch (error: TranslationException) {
                assertEquals(kind, error.kind)
                assertNull(error.cause)
                assertFalse(error.toString().contains("secret-token"))
            }
        }
    }

    @Test fun cancellationDisconnectsModelRequest() = runBlocking {
        val connection = FakeConnection(page("model-a"), block = true)
        val job = launch(Dispatchers.Default) { client(connection).listModels(service, "draft-token") }
        assertTrue(withContext(Dispatchers.IO) { connection.started.await(3, TimeUnit.SECONDS) })
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(connection.disconnected)
    }

    @Test fun timeoutDisconnectsModelRequest() = runBlocking {
        val connection = FakeConnection(page("model-a"), block = true)
        try { client(connection, timeout = 100).listModels(service); fail() }
        catch (error: TranslationException) { assertEquals(TranslationFailure.TIMEOUT, error.kind) }
        assertTrue(connection.disconnected)
    }

    private fun page(id: String) = """{"object":"list","data":[{"id":"$id","object":"model"}]}"""

    private fun client(connection: FakeConnection, timeout: Long = 45000) =
        ModelClient({ true }, { "secret-token".toCharArray() }, { connection }, timeout)

    private class FakeConnection(private val body: String, private val status: Int = 200, private val block: Boolean = false) :
        HttpURLConnection(URL("https://api.example.com/v1/models")) {
        val started = CountDownLatch(1)
        private val released = CountDownLatch(1)
        @Volatile var disconnected = false
        override fun disconnect() { disconnected = true; released.countDown() }
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode(): Int {
            started.countDown()
            if (block) released.await(3, TimeUnit.SECONDS)
            return status
        }
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
    }
}
