package com.paperdesk.android

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ArxivTests {
    private fun feed(id: String = "2512.05964v1", start: Int = 0, total: Int = 1) = """
        <feed xmlns="http://www.w3.org/2005/Atom" xmlns:opensearch="http://a9.com/-/spec/opensearch/1.1/" xmlns:arxiv="http://arxiv.org/schemas/atom">
        <opensearch:totalResults>$total</opensearch:totalResults><opensearch:startIndex>$start</opensearch:startIndex>
        <entry><id>http://arxiv.org/abs/$id</id><title> A Synthetic
        Research Paper </title><author><name>Test Author</name></author><summary>Evidence &amp; results.</summary>
        <published>2025-12-01T00:00:00Z</published><arxiv:primary_category term="cs.AI"/>
        <link href="http://untrusted.invalid/ignored.pdf" title="pdf"/></entry></feed>
    """.trimIndent()
    private fun response(request: Request, body: String, code: Int = 200, headers: Map<String, String> = emptyMap()) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .body(body.toResponseBody("application/atom+xml".toMediaType())).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
    private fun client(block: (Request) -> Response) = OkHttpClient.Builder().addInterceptor { block(it.request()) }.build()

    @Test fun validatesIdentifiersAndBuildsHttpsUrlsWithoutTrustingInputLinks() {
        assertEquals("2512.05964v2", ArxivIdentifier.parse(" https://arxiv.org/pdf/2512.05964v2.pdf?download=1 "))
        assertEquals("hep-th/9901001", ArxivIdentifier.parse("arXiv:hep-th/9901001"))
        assertEquals("2512.05964", ArxivIdentifier.base("2512.05964v20"))
        listOf("https://arxiv.org.attacker.com/abs/2512.05964", "https://user:secret@arxiv.org/abs/2512.05964",
            "https://arxiv.org:8443/pdf/2512.05964", "https://arxiv.org/pdf/%2e%2e/secret", "file:///abs/2512.05964", "2512.05964v0").forEach { assertNull(it, ArxivIdentifier.parse(it)) }
        assertFalse(ArxivIdentifier.allowed("http://arxiv.org/pdf/2512.05964".toHttpUrl()))
        val browser = ArxivIdentifier.browserUrl("world models & robots").toHttpUrl()
        assertEquals("world models & robots", browser.queryParameter("query")); assertEquals("arxiv.org", browser.host)
        assertEquals("https://arxiv.org/abs/2512.05964", ArxivIdentifier.browserUrl("2512.05964"))
    }
    @Test fun parsesNamespacedFeedAndRejectsXxeHtmlAndMalformedEntries() {
        val page = ArxivFeed.parse(feed(start = 20, total = 30))
        assertEquals(21, page.next); assertTrue(page.hasMore)
        val paper = page.articles.single()
        assertEquals("A Synthetic Research Paper", paper.title); assertEquals("Evidence & results.", paper.summary)
        assertEquals(listOf("Test Author"), paper.authors); assertEquals("cs.AI", paper.category)
        assertEquals("https://arxiv.org/pdf/2512.05964v1", paper.pdfUrl)
        listOf("<html>captcha</html>", "<!DOCTYPE feed [<!ENTITY x SYSTEM 'file:///private'>]>" + feed(),
            feed("../invalid"), feed().replace("</entry>", "")).forEach { xml -> assertThrows(ArxivFailure::class.java) { ArxivFeed.parse(xml) } }
    }
    @Test fun searchesPagesCachesResultsAndNeverSendsCredentialsOrCookies() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<Request>())
        val client = ArxivClient(client { request ->
            requests.add(request)
            response(request, feed(start = request.url.queryParameter("start")!!.toInt(), total = 50), headers = mapOf("Set-Cookie" to "secret=value"))
        }, intervalMillis = 0)
        assertEquals(1, client.search("world models").articles.size)
        client.search("world models"); client.search("world models", 20); client.search("2512.05964v1")
        assertEquals(3, requests.size)
        assertEquals("all:\"world\" AND all:\"models\"", requests[0].url.queryParameter("search_query"))
        assertEquals("20", requests[1].url.queryParameter("start")); assertEquals("2512.05964v1", requests[2].url.queryParameter("id_list"))
        assertTrue(requests.all { it.url.isHttps && it.header("Authorization") == null && it.header("Cookie") == null })
    }
    @Test fun denialCooldownStopsRepeatedSearchButAllowsExplicitPdfDownload() = runBlocking {
        val calls = AtomicInteger(); val temp = Files.createTempFile("arxiv-test", ".pdf").toFile()
        val client = ArxivClient(client { request ->
            calls.incrementAndGet()
            if (request.url.host == "export.arxiv.org") response(request, "private diagnostic", 403)
            else response(request, "%PDF-1.7 synthetic fixture")
        }, intervalMillis = 0)
        try {
            repeat(2) {
                try { client.search("query"); fail() } catch (e: ArxivFailure) {
                    assertTrue(e.message!!.contains("403")); assertFalse(e.message!!.contains("diagnostic")); assertTrue(e.retryAt!! > System.currentTimeMillis())
                }
            }
            assertEquals(1, calls.get())
            client.download(ArxivArticle.reference("2512.05964")!!, temp) { _, _ -> }
            assertTrue(temp.readText().startsWith("%PDF-")); assertEquals(2, calls.get())
        } finally { temp.delete() }
    }
    @Test fun retryAfterDatesAndSecondsAreHonoredAndCachedResultsSurviveLimit() = runBlocking {
        assertEquals(121_000, ArxivClient.retryTime("120", 1000))
        assertEquals(61_000, ArxivClient.retryTime("invalid", 1000))
        assertEquals(61_000, ArxivClient.retryTime("-1", 1000))
        assertEquals(1_445_412_480_000, ArxivClient.retryTime("Wed, 21 Oct 2015 07:28:00 GMT", 1000))
        val calls = AtomicInteger()
        val client = ArxivClient(client { request ->
            if (calls.incrementAndGet() == 1) response(request, feed()) else response(request, "secret", 429, mapOf("Retry-After" to "120"))
        }, intervalMillis = 0, now = { 1000L })
        val cached = client.search("cached")
        try { client.search("other"); fail() } catch (e: ArxivFailure) { assertEquals(121_000L, e.retryAt) }
        assertEquals(cached, client.search("cached")); assertEquals(2, calls.get())
    }
    @Test fun redirectsRejectForeignHostsAndCleartextAndPdfLimitsRemovePartialFiles() = runBlocking {
        for (location in listOf("http://arxiv.org/pdf/2512.05964", "https://attacker.invalid/pdf", "https://user:secret@arxiv.org/pdf/2512.05964")) {
            val calls = AtomicInteger()
            val client = ArxivClient(client { request -> calls.incrementAndGet(); response(request, "", 302, mapOf("Location" to location)) }, intervalMillis = 0)
            try { client.search("query"); fail() } catch (_: ArxivFailure) { }
            assertEquals(1, calls.get())
        }
        val temp = Files.createTempFile("arxiv-test", ".pdf").toFile()
        try {
            val bad = ArxivClient(client { request -> response(request, "<html>not a pdf</html>") }, intervalMillis = 0)
            try { bad.download(ArxivArticle.reference("2512.05964")!!, temp) { _, _ -> }; fail() } catch (_: ArxivFailure) { }
            assertFalse(temp.exists())
            val large = ArxivClient(client { request -> response(request, "x".repeat(2 * 1024 * 1024 + 1)) }, intervalMillis = 0)
            try { large.search("query"); fail() } catch (_: ArxivFailure) { }
        } finally { temp.delete() }
    }
    @Test fun searchAndDownloadShareSingleConnectionAndSpacing() = runBlocking {
        val starts = Collections.synchronizedList(mutableListOf<Long>()); val active = AtomicInteger(); val maximum = AtomicInteger()
        val client = ArxivClient(client { request ->
            starts.add(System.nanoTime()); maximum.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            Thread.sleep(30); active.decrementAndGet()
            response(request, if (request.url.host == "export.arxiv.org") feed() else "%PDF-1.7 fixture")
        }, intervalMillis = 80)
        val temp = Files.createTempFile("arxiv-test", ".pdf").toFile()
        try {
            val a = async { client.search("query") }; val b = async { client.download(ArxivArticle.reference("2512.05964")!!, temp) { _, _ -> } }
            a.await(); b.await()
            assertEquals(1, maximum.get()); assertTrue((starts[1] - starts[0]) / 1_000_000 >= 100)
        } finally { temp.delete() }
    }
    @Test fun cancellationStopsNetworkAndOldResultsCannotRepopulateClearedSearch() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeadersDelay(1, TimeUnit.SECONDS).setBody(feed()))
            // Test-only transport routing; production URL validation still sees the official HTTPS address.
            val http = OkHttpClient.Builder().addInterceptor { chain -> chain.proceed(chain.request().newBuilder().url(server.url("/fixture")).build()) }.build()
            val controller = ArxivSearchController(this, ArxivClient(http, intervalMillis = 0))
            controller.edit("old query"); controller.search(); delay(150); controller.edit(""); delay(150)
            assertFalse(controller.state.value.loading); assertTrue(controller.state.value.articles.isEmpty()); assertEquals("", controller.state.value.query)
            assertEquals(0, http.dispatcher.runningCallsCount())
        }
    }
}
