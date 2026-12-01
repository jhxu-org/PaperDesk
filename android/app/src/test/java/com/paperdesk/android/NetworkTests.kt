package com.paperdesk.android

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class NetworkTests {
    @Test fun acceptsFinalEventWithoutTrailingNewline() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {\"choices\":[{\"delta\":{\"content\":\"final\"}}]}"))
            assertEquals("final", ModelClient().stream(Request.Builder().url(server.url("/")).build()) {})
        }
    }
    @Test fun streamAssemblesMultilineEventsAndStopsAtDone() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(": heartbeat\n\ndata: {\ndata: \"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"论文\"}}]}\n\ndata: [DONE]\n\n"))
            val chunks = mutableListOf<String>()
            val result = ModelClient().stream(Request.Builder().url(server.url("/")).build()) { chunks.add(it) }
            assertEquals("你好论文", result); assertEquals(listOf("你好", "你好论文"), chunks)
        }
    }
    @Test fun rejectsRedirectWithoutSendingKeyToOtherHostOrReusingCookie() = runBlocking {
        MockWebServer().use { first -> MockWebServer().use { foreign ->
            first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", foreign.url("/steal")).setHeader("Set-Cookie", "private=value"))
            first.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"))
            val request = Request.Builder().url(first.url("/chat")).header("Authorization", "Bearer fixture-value").build()
            val client = ModelClient()
            try { client.stream(request) {}; fail("redirect accepted") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("重定向")) }
            assertNull(foreign.takeRequest(100, TimeUnit.MILLISECONDS))
            assertEquals("ok", client.stream(request) {})
            first.takeRequest(); assertNull(first.takeRequest().getHeader("Cookie"))
        } }
    }
    @Test fun cancellationClosesSlowRequest() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeadersDelay(2, TimeUnit.SECONDS).setBody("unused"))
            val http = OkHttpClient.Builder().followRedirects(false).build()
            val task = async { ModelClient(http).stream(Request.Builder().url(server.url("/")).build()) {} }
            delay(200); task.cancel(); task.join(); delay(100)
            assertTrue(task.isCancelled); assertEquals(0, http.dispatcher.runningCallsCount())
        }
    }
    @Test fun payloadIncludesEvidenceHistoryAndOptInImagesOnly() {
        val client = ModelClient(); val settings = ModelSettings("https://example.com/v1", "fixture-model")
        val sources = listOf(Source(3, "Evidence from page four"))
        val history = listOf(Message(paperId = "p", role = "user", text = "Previous question"), Message(paperId = "p", role = "assistant", text = "Failed answer", status = "failed"))
        val request = client.request(settings, "", "Explain", sources, history, null)
        val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
        val json = JSONObject(buffer.readUtf8()); val data = json.toString()
        assertTrue(data.contains("[p4]")); assertTrue(data.contains("Previous question")); assertFalse(data.contains("Failed answer")); assertFalse(data.contains("image_url"))
        assertNull(request.header("Authorization")); assertTrue(json.getBoolean("stream"))
    }
    @Test fun errorBodiesNeverLeakIntoMessages() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("secret upstream diagnostic"))
            try { ModelClient().stream(Request.Builder().url(server.url("/")).build()) {}; fail() }
            catch (e: IllegalStateException) { assertFalse(e.message!!.contains("diagnostic")); assertTrue(e.message!!.contains("授权")) }
        }
    }
}
