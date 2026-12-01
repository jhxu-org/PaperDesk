package com.paperdesk.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BaiduFailure(val code: String, message: String) : IOException(message)
data class BaiduToken(val access: String, val refresh: String, val expiresAt: Long)
data class BaiduCode(val device: String, val user: String, val url: String, val expires: Int, val interval: Int)
data class BaiduFile(val id: Long, val path: String, val name: String, val size: Long, val directory: Boolean)

object BaiduPaths {
    fun root(value: String): String {
        val path = value.trim().trim('/'); val parts = path.split('/')
        require(parts.size in 2..12 && parts.first() == "apps" && path.toByteArray().size <= 500 && parts.all {
            it.isNotEmpty() && it != "." && it != ".." && it.none { c -> c == '\\' || c.isISOControl() }
        }) { "请输入应用专属目录，例如 /apps/你的应用目录名/PaperDesk；与 Mac 上的路径保持一致。" }
        return "/$path"
    }
    fun allowed(url: HttpUrl): Boolean = url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
        listOf("baidu.com", "baidupcs.com").any { url.host == it || url.host.endsWith(".$it") }
}

/** HTTPS only, explicit validated download redirects, no cookies, cache or credential logging. */
class BaiduClient(client: OkHttpClient = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(90, TimeUnit.SECONDS).callTimeout(30, TimeUnit.MINUTES).build()) {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES).cache(null).build()
    private fun url(endpoint: String, params: Map<String, String>): HttpUrl = endpoint.toHttpUrlOrNull()!!.newBuilder().apply {
        params.forEach { (k, v) -> addQueryParameter(k, v) }
    }.build()
    private fun invalid(): Nothing = throw BaiduFailure("response", "百度网盘返回了无法识别的数据，请稍后重试。")
    private suspend fun <T> execute(request: Request, consume: (Response) -> T): T {
        require(BaiduPaths.allowed(request.url)) { "百度网盘返回了不受信任的连接地址。" }
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request); continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(BaiduFailure("network", "无法连接百度网盘，请检查网络后重试。"))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use(consume)
                        if (continuation.isActive) continuation.resume(result)
                    } catch (e: Exception) {
                        val safe = e as? BaiduFailure ?: BaiduFailure("response", "网盘传输中断或数据无效，请检查网络和剩余空间后重试。")
                        if (continuation.isActive) continuation.resumeWithException(safe)
                    }
                }
            })
        }
    }
    private suspend fun request(endpoint: String, params: Map<String, String>, body: RequestBody? = null): JSONObject {
        val request = Request.Builder().url(url(endpoint, params)).header("User-Agent", "pan.baidu.com PaperDesk-Android/0.2")
            .apply { if (body != null) post(body) }.build()
        return execute(request) { response ->
            val source = response.body?.source() ?: invalid(); val buffer = okio.Buffer(); var count = 0L
            while (true) { val n = source.read(buffer, 8192); if (n < 0) break; count += n; if (count > 8 * 1024 * 1024) invalid() }
            val json = JSONObject(buffer.readUtf8())
            json.optional("error")?.let { code -> throw BaiduFailure(code, when (code) {
                "authorization_pending" -> "等待百度页面授权。"; "slow_down" -> "等待百度授权，请稍候。"
                "expired_token" -> "登录码已过期，请重新登录。"
                "access_denied", "authorization_declined" -> "百度授权已取消。"
                else -> "百度授权失败，请检查 AppKey、SecretKey 和应用权限，重新登录。"
            }) }
            val code = json.optInt("errno", json.optInt("error_code", 0))
            if (code != 0) throw BaiduFailure(code.toString(), when (code) {
                -6, 110, 111, 31045 -> "百度网盘授权已失效，请重新登录。"
                -7, 6, 31024 -> "没有此目录的访问权限，请检查应用权限和 /apps/ 后的目录名。"
                -9, 31066 -> "云端文件或目录不存在。"
                31112 -> "百度网盘剩余空间不足。"
                else -> "百度网盘请求失败（错误码 $code），请稍后重试。"
            })
            if (!response.isSuccessful) throw BaiduFailure("http", "百度网盘请求失败（HTTP ${response.code}）。")
            json
        }
    }
    private fun form(values: Map<String, String>): RequestBody = FormBody.Builder().apply { values.forEach { (k, v) -> add(k, v) } }.build()
    private suspend fun api(method: String, token: String, query: Map<String, String> = emptyMap(), body: Map<String, String>? = null) =
        request("https://pan.baidu.com/rest/2.0/xpan/file", query + mapOf("method" to method, "access_token" to token), body?.let(::form))
    suspend fun deviceCode(key: String): BaiduCode {
        val json = request("https://openapi.baidu.com/oauth/2.0/device/code", mapOf("response_type" to "device_code", "client_id" to key, "scope" to "basic,netdisk"))
        val uri = json.getString("verification_url").toHttpUrlOrNull() ?: invalid()
        if (!BaiduPaths.allowed(uri) || uri.host != "openapi.baidu.com") invalid()
        val device = json.getString("device_code"); val user = json.getString("user_code")
        if (device.isBlank() || user.isBlank()) invalid()
        return BaiduCode(device, user, uri.newBuilder().setQueryParameter("code", user).build().toString(),
            json.optInt("expires_in", 300).coerceIn(30, 1800), json.optInt("interval", 5).coerceIn(5, 30))
    }
    suspend fun token(key: String, secret: String, code: String) = exchange(mapOf("grant_type" to "device_token", "code" to code, "client_id" to key, "client_secret" to secret))
    suspend fun refresh(key: String, secret: String, token: String) = exchange(mapOf("grant_type" to "refresh_token", "refresh_token" to token, "client_id" to key, "client_secret" to secret))
    private suspend fun exchange(values: Map<String, String>): BaiduToken {
        val json = request("https://openapi.baidu.com/oauth/2.0/token", emptyMap(), form(values))
        val access = json.getString("access_token"); val refresh = json.getString("refresh_token"); val seconds = json.getLong("expires_in")
        if (access.isBlank() || refresh.isBlank() || seconds !in 1..315360000) invalid()
        return BaiduToken(access, refresh, System.currentTimeMillis() + seconds * 1000)
    }
    suspend fun account(token: String): String {
        val json = request("https://pan.baidu.com/rest/2.0/xpan/nas", mapOf("method" to "uinfo", "access_token" to token))
        return (json.optional("netdisk_name") ?: json.optional("baidu_name") ?: "百度网盘").take(100)
    }
    suspend fun list(path: String, token: String): List<BaiduFile> {
        val all = mutableListOf<BaiduFile>()
        for (page in 0 until 100) {
            currentCoroutineContext().ensureActive()
            val entries = api("list", token, mapOf("dir" to path, "start" to "${page * 1000}", "limit" to "1000", "order" to "name", "desc" to "1")).getJSONArray("list").objects()
            entries.forEach { j ->
                val name = j.getString("server_filename"); val full = j.getString("path"); val size = j.getLong("size")
                if (name.isEmpty() || name in listOf(".", "..") || name.contains('/') || full != "$path/$name" || size < 0) invalid()
                all.add(BaiduFile(j.getLong("fs_id"), full, name, size, j.getInt("isdir") == 1))
            }
            if (entries.size < 1000) return all
        }
        throw BaiduFailure("limit", "云端目录文件过多，请使用专属 PaperDesk 目录。")
    }
    suspend fun directory(path: String, token: String) {
        try {
            val json = api("create", token, body = mapOf("path" to path, "isdir" to "1", "rtype" to "0"))
            if (json.optInt("isdir") != 1 || json.optString("path") != path) invalid()
        } catch (e: BaiduFailure) { if (e.code != "-8") throw e; list(path, token) }
    }
    suspend fun upload(file: File, path: String, token: String, progress: (Float) -> Unit = {}) {
        require(file.length() in 1..ImportPolicy.MAX_BYTES) { "上传文件超过手机端大小限制。" }
        val size = file.length(); val blockSize = 4 * 1024 * 1024
        val hashes = mutableListOf<String>()
        RandomAccessFile(file, "r").use { input ->
            var position = 0L
            while (position < size) {
                currentCoroutineContext().ensureActive()
                val block = ByteArray(minOf(blockSize.toLong(), size - position).toInt()); input.readFully(block)
                hashes.add(MessageDigest.getInstance("MD5").digest(block).hex()); position += block.size
            }
        }
        val fields = mapOf("path" to path, "size" to "$size", "isdir" to "0", "rtype" to "0", "block_list" to JSONArray(hashes).toString())
        val pre = api("precreate", token, body = fields + ("autoinit" to "1"))
        if (pre.optInt("return_type") == 2) { progress(1f); return }
        val upload = pre.getString("uploadid"); val array = pre.getJSONArray("block_list")
        val blocks = (0 until array.length()).map { array.getInt(it) }
        if (upload.isEmpty() || blocks.toSet().size != blocks.size || blocks.any { it !in hashes.indices }) invalid()
        RandomAccessFile(file, "r").use { input -> blocks.forEachIndexed { done, index ->
            currentCoroutineContext().ensureActive()
            val start = index.toLong() * blockSize; val block = ByteArray(minOf(blockSize.toLong(), size - start).toInt())
            input.seek(start); input.readFully(block)
            val body = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("file", "block", block.toRequestBody("application/octet-stream".toMediaType())).build()
            val part = request("https://d.pcs.baidu.com/rest/2.0/pcs/superfile2", mapOf("method" to "upload", "type" to "tmpfile", "access_token" to token,
                "path" to path, "uploadid" to upload, "partseq" to "$index"), body)
            if (part.optString("md5").lowercase() != hashes[index]) invalid()
            progress((done + 1f) / maxOf(1, blocks.size))
        } }
        val result = api("create", token, body = fields + ("uploadid" to upload))
        if (result.optString("path") != path || result.optLong("size") != size) invalid()
    }
    suspend fun download(file: BaiduFile, destination: File, token: String, limit: Long, progress: (Float) -> Unit = {}) {
        require(!file.directory && file.size in 1..limit) { "云端文件大小超出限制。" }
        val metadata = request("https://pan.baidu.com/rest/2.0/xpan/multimedia", mapOf("method" to "filemetas", "access_token" to token, "fsids" to "[${file.id}]", "dlink" to "1"))
        val item = metadata.getJSONArray("list").getJSONObject(0)
        if (item.getLong("fs_id") != file.id) invalid()
        var remote = item.getString("dlink").toHttpUrlOrNull() ?: invalid()
        if (!BaiduPaths.allowed(remote)) invalid()
        remote = remote.newBuilder().setQueryParameter("access_token", token).build()
        var complete = false
        try {
            for (hop in 0..5) {
                currentCoroutineContext().ensureActive()
                val next = execute(Request.Builder().url(remote).header("User-Agent", "pan.baidu.com").build()) { response ->
                    if (response.code in 300..399) {
                        val redirect = response.header("Location")?.let { remote.resolve(it) } ?: invalid()
                        if (!BaiduPaths.allowed(redirect)) invalid()
                        redirect
                    } else {
                        if (response.code != 200 || (response.body?.contentLength() ?: -1) > file.size) invalid()
                        val input = response.body?.byteStream() ?: invalid()
                        destination.outputStream().use { output ->
                            val buffer = ByteArray(65536); var total = 0L
                            while (true) {
                                val n = input.read(buffer); if (n < 0) break; total += n
                                if (total > file.size || total > limit) invalid()
                                output.write(buffer, 0, n); progress(total.toFloat() / file.size)
                            }
                            if (total != file.size) invalid()
                        }
                        null
                    }
                }
                if (next == null) { complete = true; return }; remote = next
            }
            invalid()
        } finally { if (!complete) destination.delete() }
    }
}
