package com.actionmental

import com.actionmental.core.action.Action
import com.actionmental.core.action.ActionExecutor
import com.actionmental.core.action.ActionResult
import com.actionmental.core.http.HttpCall
import com.actionmental.core.sync.SyncConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpSequenceActionTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val request = Action.HttpRequest(id = "r1", url = "https://api.example.com/hook?x=1#top")

    @Test
    fun keyGoesWhereAuthSays() {
        val bearer = HttpCall.of(request.copy(auth = Action.HttpRequest.Auth.BEARER), "k&1")
        assertTrue("Authorization" to "Bearer k&1" in bearer.headers)

        val header = HttpCall.of(request.copy(auth = Action.HttpRequest.Auth.HEADER, authName = "X-API-Key"), "k&1")
        assertTrue("X-API-Key" to "k&1" in header.headers)
        assertEquals(request.url, header.url)

        val query = HttpCall.of(request.copy(auth = Action.HttpRequest.Auth.QUERY, authName = "api_key"), "k&1")
        assertEquals("https://api.example.com/hook?x=1&api_key=k%261#top", query.url)
        assertFalse(query.headers.any { it.first == "Authorization" })
    }

    @Test
    fun bodyOnlyForBodyMethodsAndExplicitContentTypeWins() {
        val get = HttpCall.of(request.copy(body = "{}"), null)
        assertNull(get.body)
        assertTrue(get.headers.isEmpty())

        val post = HttpCall.of(request.copy(method = Action.HttpRequest.Method.POST, body = "{}"), null)
        assertEquals("{}", post.body)
        assertTrue("Content-Type" to Action.HttpRequest.JSON in post.headers)

        val custom = HttpCall.of(
            request.copy(method = Action.HttpRequest.Method.PATCH, body = "a=1", headers = "content-type: text/plain"),
            null,
        )
        assertEquals(listOf("content-type" to "text/plain"), custom.headers)
    }

    @Test
    fun placeholdersAreEscapedForWhereTheyLand() {
        val call = HttpCall.of(
            request.copy(
                url = "https://h/q?code={{input}}",
                method = Action.HttpRequest.Method.POST,
                body = "{\"codes\":[\"{{input}}\"],\"note\":\"{{clipboard}}\"}",
            ),
            key = null,
            input = "a b&c",
            clipboard = "say \"hi\"\n",
        )
        assertEquals("https://h/q?code=a+b%26c", call.url)
        assertEquals("{\"codes\":[\"a b&c\"],\"note\":\"say \\\"hi\\\"\\n\"}", call.body)
    }

    @Test
    fun headerLinesWithoutNameAreSkipped() {
        val parsed = HttpCall.parseHeaders("Accept: application/json\n\nbroken line\n: nameless\nX-A:  b:c ")
        assertEquals(listOf("Accept" to "application/json", "X-A" to "b:c"), parsed)
    }

    @Test
    fun configProblemsAndRedaction() {
        assertNotNull(HttpCall.problem(request.copy(url = "api.example.com")))
        assertNotNull(HttpCall.problem(request.copy(auth = Action.HttpRequest.Auth.QUERY)))
        assertNull(HttpCall.problem(request.copy(url = "http://192.168.6.209:8123/api")))
        assertEquals("GET https://h/?k=••••", HttpCall.redact("GET https://h/?k=a%2Fb", "a/b"))
    }

    @Test
    fun sequenceWithNestedStepsSurvivesSerializationWithoutKey() {
        val sync = Action.FolderSync(SyncConfig(key = "s", localPath = "/sdcard/a", host = "nas", share = "Public"))
        val action: Action = Action.Sequence(listOf(sync, request.copy(auth = Action.HttpRequest.Auth.BEARER)))
        val raw = json.encodeToString(Action.serializer(), action)

        assertEquals(action, json.decodeFromString(Action.serializer(), raw))
        assertTrue(raw.contains("\"type\":\"sequence\""))
        assertFalse(raw.contains("apiKey", ignoreCase = true))
    }

    @Test
    fun sequenceStopsAtFirstFailureAndNamesTheStep() = runBlocking {
        val ran = mutableListOf<Action>()
        val steps = listOf(Action.ClipboardHistory, request, Action.SpeechToText)
        val result = ActionExecutor.runSteps(steps, { _, _, _ -> }) { step ->
            ran += step
            if (step == request) ActionResult.Failed(ActionResult.Reason.HTTP_STATUS, "HTTP 500") else ActionResult.OK
        }

        assertEquals(listOf(Action.ClipboardHistory, request), ran)
        result as ActionResult.Failed
        assertEquals(ActionResult.Reason.HTTP_STATUS, result.reason)
        assertTrue(result.detail.startsWith("步骤 2/3"))
        assertTrue(result.detail.endsWith("HTTP 500"))
    }

    @Test
    fun sequenceSuccessKeepsLastOutput() = runBlocking {
        val result = ActionExecutor.runSteps(listOf(Action.ClipboardHistory, request), { _, _, _ -> }) { step ->
            if (step == request) ActionResult.Ok("HTTP 200", output = "{\"ok\":true}") else ActionResult.OK
        }
        assertEquals("{\"ok\":true}", (result as ActionResult.Ok).output)
    }
}
