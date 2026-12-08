package com.paperdesk.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ArxivArticle(val id: String, val title: String, val authors: List<String> = emptyList(),
    val summary: String = "", val published: String = "", val category: String = "") {
    val abstractUrl get() = "https://arxiv.org/abs/$id"
    val pdfUrl get() = "https://arxiv.org/pdf/$id"
    companion object {
        fun reference(input: String) = ArxivIdentifier.parse(input)?.let { ArxivArticle(it, "arXiv $it") }
    }
}

object ArxivIdentifier {
    private val pattern = Regex("(?:[0-9]{4}\\.[0-9]{4,5}|[a-zA-Z][a-zA-Z.-]+/[0-9]{7})(?:v[1-9][0-9]*)?")
    fun parse(input: String): String? {
        var value = input.trim().removePrefix("arXiv:").removePrefix("arxiv:").trim()
        if (value.contains("://")) {
            val url = value.toHttpUrlOrNull() ?: return null
            if (url.host !in hosts || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.port != (if (url.isHttps) 443 else 80)) return null
            if (!url.encodedPath.startsWith("/abs/") && !url.encodedPath.startsWith("/pdf/")) return null
            value = url.encodedPath.drop(5)
        }
        value = value.removeSuffix(".pdf")
        return value.takeIf { pattern.matches(it) }
    }
    fun base(input: String) = parse(input)?.replace(Regex("v[0-9]+$"), "")?.lowercase()
    internal val hosts = setOf("arxiv.org", "www.arxiv.org", "export.arxiv.org")
    fun allowed(url: HttpUrl) = url.isHttps && url.host in hosts && url.port == 443 &&
        url.username.isEmpty() && url.password.isEmpty()
    fun browserUrl(query: String): String = parse(query)?.let { "https://arxiv.org/abs/$it" }
        ?: "https://arxiv.org/search/".toHttpUrl().newBuilder().addQueryParameter("query", query.trim())
            .addQueryParameter("searchtype", "all").addQueryParameter("abstracts", "show")
            .addQueryParameter("order", "-announced_date_first").build().toString()
}

data class ArxivSearchPage(val articles: List<ArxivArticle>, val total: Int, val start: Int) {
    val next get() = start + articles.size
    val hasMore get() = articles.isNotEmpty() && next < total
}
class ArxivFailure(message: String, val retryAt: Long? = null, val statusCode: Int? = null) : IOException(message)

/** One connection and >=3 seconds between requests, shared by search and PDF downloads. */
class ArxivClient(client: OkHttpClient = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS).callTimeout(10, TimeUnit.MINUTES).build(),
    private val intervalMillis: Long = 3000, private val now: () -> Long = System::currentTimeMillis) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).cookieJar(CookieJar.NO_COOKIES).cache(null).build()
    private val gate = Mutex()
    private var nextRequest = 0L
    private val restrictions = mutableMapOf<Boolean, ArxivFailure>()
    private val cache = linkedMapOf<String, Pair<Long, ArxivSearchPage>>()

    suspend fun search(query: String, start: Int = 0): ArxivSearchPage = gate.withLock {
        val clean = query.trim()
        require(clean.isNotEmpty() && clean.length <= 500) { "请输入 1–500 个字符的关键词或 arXiv 编号。" }
        require(start in 0..10_000) { "搜索结果过多，请缩小关键词范围。" }
        val key = "$start:$clean"
        cache[key]?.takeIf { now() - it.first < 5 * 60_000 }?.let { return@withLock it.second }
        val url = "https://export.arxiv.org/api/query".toHttpUrl().newBuilder().apply {
            val id = ArxivIdentifier.parse(clean)
            if (id != null) addQueryParameter("id_list", id)
            else {
                // Support arXiv's explicit field syntax; ordinary words search all metadata.
                addQueryParameter("search_query", if (Regex("\\b(all|ti|au|abs|cat|id):").containsMatchIn(clean)) clean
                    else Regex("\"([^\"]+)\"|(\\S+)").findAll(clean).map {
                        val term = (it.groups[1]?.value ?: it.value).replace("\"", "").replace("\\", " ")
                        "all:\"$term\""
                    }.joinToString(" AND "))
                addQueryParameter("sortBy", "relevance"); addQueryParameter("sortOrder", "descending")
            }
            addQueryParameter("start", "$start"); addQueryParameter("max_results", "20")
        }.build()
        val page = request(url, false) { response ->
            val body = response.body ?: throw ArxivFailure("arXiv 返回了空响应。")
            if (body.contentLength() > MAX_FEED) throw ArxivFailure("arXiv 搜索结果过大，请缩小关键词范围。")
            val buffer = okio.Buffer(); val source = body.source()
            while (source.read(buffer, 8192) != -1L) {
                if (buffer.size > MAX_FEED) throw ArxivFailure("arXiv 搜索结果过大，请缩小关键词范围。")
            }
            ArxivFeed.parse(buffer.readUtf8())
        }
        cache[key] = now() to page
        while (cache.size > 10) cache.remove(cache.keys.first())
        page
    }

    suspend fun download(article: ArxivArticle, destination: File, progress: (Long, Long?) -> Unit) = gate.withLock {
        require(ArxivIdentifier.parse(article.id) == article.id) { "arXiv 编号无效。" }
        val context = currentCoroutineContext()
        var complete = false
        try {
            request(article.pdfUrl.toHttpUrl(), true) { response ->
                var saved = false
                try {
                    context.ensureActive()
                    val body = response.body ?: throw ArxivFailure("arXiv 返回了空文件。")
                    val length = body.contentLength().takeIf { it > 0 }
                    if (length != null && length > ImportPolicy.MAX_BYTES) throw ArxivFailure("PDF 超过 100 MB，无法导入手机。")
                    val source = body.source()
                    if (!source.request(5) || source.buffer.snapshot(5).utf8() != "%PDF-") throw ArxivFailure("下载结果不是 PDF，请在浏览器确认论文是否提供 PDF。")
                    destination.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024); var received = 0L
                        while (true) {
                            context.ensureActive()
                            val count = source.read(buffer); if (count < 0) break
                            received += count
                            if (received > ImportPolicy.MAX_BYTES) throw ArxivFailure("PDF 超过 100 MB，无法导入手机。")
                            output.write(buffer, 0, count); progress(received, length)
                        }
                        if (length != null && length != received) throw ArxivFailure("PDF 下载不完整，请重试。")
                    }
                    context.ensureActive(); saved = true
                } finally { if (!saved) destination.delete() }
            }
            context.ensureActive(); complete = true
        } finally { if (!complete) destination.delete() }
    }

    private suspend fun <T> request(initial: HttpUrl, pdf: Boolean, consume: (Response) -> T): T {
        var url = initial
        repeat(4) { hop ->
            if (!ArxivIdentifier.allowed(url)) throw ArxivFailure("arXiv 返回了不受信任的跳转地址。")
            restrictions[pdf]?.takeIf { now() < (it.retryAt ?: 0) }?.let { throw it }
            delay((nextRequest - now()).coerceAtLeast(0))
            currentCoroutineContext().ensureActive()
            val result: Pair<HttpUrl?, T?>
            try {
                result = execute(Request.Builder().url(url).header("User-Agent", "PaperDesk (+https://github.com/jhxu-org/PaperDesk; Android research reader)")
                    .header("Accept", if (pdf) "application/pdf" else "application/atom+xml, application/xml").build(), pdf) { response ->
                    if (response.code in listOf(301, 302, 303, 307, 308)) {
                        val redirect = response.header("Location")?.let(url::resolve)
                        if (hop == 3 || redirect == null || !ArxivIdentifier.allowed(redirect)) throw ArxivFailure("arXiv 返回了不受信任或过多的跳转。")
                        redirect to null
                    } else {
                        if (!response.isSuccessful) {
                            val retry = if (response.code in listOf(403, 429, 503)) retryTime(response.header("Retry-After"), now()) else null
                            val message = when (response.code) {
                                403 -> if (pdf) "arXiv 拒绝 PDF 下载（HTTP 403），请检查网络或稍后重试。"
                                    else "arXiv 拒绝请求（HTTP 403）。可使用浏览器搜索，找到论文后粘贴链接或编号直接下载。"
                                429 -> "arXiv 暂时限流（HTTP 429），请等待后重试。"
                                else -> "arXiv 请求失败（HTTP ${response.code}），请稍后重试。"
                            }
                            val failure = ArxivFailure(message, retry, response.code)
                            if (retry != null) restrictions[pdf] = failure
                            throw failure
                        }
                        null to consume(response)
                    }
                }
            } finally { nextRequest = now() + intervalMillis }
            result.first?.let { url = it } ?: return result.second!!
        }
        throw ArxivFailure("arXiv 跳转次数过多。")
    }

    private suspend fun <T> execute(request: Request, pdf: Boolean, consume: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        call.timeout().timeout(if (pdf) 600 else 45, TimeUnit.SECONDS)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(ArxivFailure("无法连接 arXiv，请检查网络后重试。"))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        if (!continuation.isActive) return
                        val result = consume(it)
                        if (continuation.isActive) continuation.resume(result)
                    }
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(when (e) {
                        is ArxivFailure, is CancellationException -> e
                        else -> ArxivFailure("arXiv 数据无效或传输中断，请检查网络和存储空间后重试。")
                    })
                }
            }
        })
    }
    companion object {
        const val MAX_FEED = 2L * 1024 * 1024
        internal fun retryTime(header: String?, now: Long): Long {
            val seconds = header?.trim()?.toLongOrNull()?.takeIf { it >= 0 && it <= (Long.MAX_VALUE - now) / 1000 }
            val date = runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            return seconds?.let { now + it * 1000 } ?: date?.takeIf { it > now } ?: (now + 60_000)
        }
    }
}

internal object ArxivFeed {
    fun parse(xml: String): ArxivSearchPage {
        // Parse decoded UTF-8 only, reject DTDs before any parser can resolve external entities.
        if (xml.length > ArxivClient.MAX_FEED || xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true))
            throw ArxivFailure("arXiv 返回了不支持的 XML 数据。")
        val articles = mutableListOf<ArxivArticle>(); val stack = mutableListOf<String>()
        val text = StringBuilder(); var values = mutableMapOf<String, String>(); var authors = mutableListOf<String>()
        var category = ""; var feed = false; var total: Int? = null; var start = 0
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        listOf("http://xml.org/sax/features/external-general-entities", "http://xml.org/sax/features/external-parameter-entities",
            "http://apache.org/xml/features/nonvalidating/load-external-dtd").forEach { runCatching { parser.setFeature(it, false) } }
        parser.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw ArxivFailure("arXiv XML 不允许外部引用。") }
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
                stack.add(localName); text.setLength(0)
                if (stack.size == 1) feed = localName == "feed" && uri == "http://www.w3.org/2005/Atom"
                if (localName == "entry") { values = mutableMapOf(); authors = mutableListOf(); category = "" }
                if (localName == "primary_category") category = attrs.getValue("term").orEmpty().take(100)
            }
            override fun characters(ch: CharArray, offset: Int, length: Int) { text.append(ch, offset, length) }
            override fun endElement(uri: String, localName: String, qName: String) {
                val clean = text.toString().trim().replace(Regex("\\s+"), " ")
                if ("entry" in stack) {
                    if (stack.takeLast(2) == listOf("author", "name")) authors.add(clean.take(200))
                    if (stack.dropLast(1).lastOrNull() == "entry") values[localName] = clean
                    if (localName == "entry") {
                        val id = ArxivIdentifier.parse(values["id"].orEmpty()) ?: throw ArxivFailure("arXiv 返回了无效的论文信息，请调整搜索词。")
                        val title = values["title"].orEmpty().take(500)
                        if (title.isBlank() || articles.size >= 100) throw ArxivFailure("arXiv 返回了无效的搜索结果。")
                        articles.add(ArxivArticle(id, title, authors.take(100), values["summary"].orEmpty().take(20_000), values["published"].orEmpty().take(40), category))
                    }
                } else if (localName == "totalResults") total = clean.toIntOrNull()
                else if (localName == "startIndex") start = clean.toIntOrNull() ?: 0
                stack.removeAt(stack.lastIndex); text.setLength(0)
            }
        }
        parser.contentHandler = handler; parser.errorHandler = handler
        try { parser.parse(InputSource(StringReader(xml))) }
        catch (e: ArxivFailure) { throw e }
        catch (_: Exception) { throw ArxivFailure("arXiv 返回了无法解析的搜索结果。") }
        if (!feed || total == null || total!! < 0 || start < 0) throw ArxivFailure("arXiv 返回了无法识别的搜索结果。")
        return ArxivSearchPage(articles.distinctBy { it.id }, total!!, start)
    }
}
