package com.paperdesk.android

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

data class CloudState(val loaded: Boolean = false, val appKey: String = "", val secret: String = "", val root: String = "/apps/PaperDesk",
    val connected: Boolean = false, val account: String? = null, val busy: Boolean = false, val code: BaiduCode? = null,
    val progress: Float = 0f, val status: String = "可选：上传本机论文，按需下载云端论文。", val error: String? = null,
    val catalog: CloudSnapshot? = null)

class CloudController(private val context: Context, private val scope: CoroutineScope, private val store: LibraryStore,
    private val onChanged: () -> Unit) {
    private val vault = CloudVault(context)
    private val client = BaiduClient()
    private val mutable = MutableStateFlow(CloudState())
    val state = mutable.asStateFlow()
    private var credentials: CloudCredentials? = null
    private var task: Job? = null
    private var automatic: Job? = null
    init {
        scope.launch(Dispatchers.IO) {
            try { credentials = vault.read(); credentials?.let { c -> mutable.update { it.copy(appKey = c.appKey, secret = c.secret, root = c.root, connected = c.token != null, account = c.account) } } }
            catch (e: Exception) { mutable.update { it.copy(error = e.message) } }
            finally { mutable.update { it.copy(loaded = true) }; localChanged() }
        }
    }
    private suspend fun configure(key: String, secret: String, root: String): CloudCredentials {
        require(key.isNotBlank() && secret.isNotBlank()) { "请填写与 Mac 相同的 AppKey 和 SecretKey。" }
        val old = credentials
        val same = old?.appKey == key.trim() && old.secret == secret.trim()
        val value = CloudCredentials(key.trim(), secret.trim(), BaiduPaths.root(root), if (same) old.token else null, if (same) old.account else null)
        vault.save(value); credentials = value
        mutable.update { it.copy(appKey = value.appKey, secret = value.secret, root = value.root, connected = value.token != null, account = value.account,
            catalog = if (same && old.root == value.root) it.catalog else null) }
        return value
    }
    private fun launch(status: String, block: suspend () -> Unit) {
        if (!state.value.loaded || state.value.busy) return
        mutable.update { it.copy(busy = true, error = null, status = status, progress = 0f) }
        task = scope.launch(Dispatchers.IO) {
            try { block() }
            catch (_: CancellationException) { mutable.update { it.copy(status = "已取消。已完成的本地合并和云端版本保留。") } }
            catch (e: Exception) {
                // Provider JSON and transport exceptions must not echo tokens or private URLs.
                val message = when (e) {
                    is BaiduFailure, is IllegalArgumentException, is IllegalStateException -> e.message ?: "同步失败，请重试。"
                    else -> "网盘操作失败，请检查网络、PDF 格式和剩余空间后重试。"
                }
                mutable.update { it.copy(error = message, status = "操作未完成，可重新尝试。") }
            } finally { mutable.update { it.copy(busy = false, code = null) }; onChanged() }
        }
    }
    fun connect(key: String, secret: String, root: String) = launch("获取百度登录码…") {
        val config = configure(key, secret, root).copy(token = null, account = null)
        vault.save(config); credentials = config
        mutable.update { it.copy(catalog = null, connected = false, account = null) }
        val code = client.deviceCode(config.appKey); mutable.update { it.copy(code = code, status = "请打开百度授权页面，完成后会自动连接。") }
        val deadline = android.os.SystemClock.elapsedRealtime() + code.expires * 1000L; var interval = code.interval
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(interval * 1000L)
            try {
                val token = client.token(config.appKey, config.secret, code.device)
                val connected = config.copy(token = token)
                vault.save(connected); credentials = connected
                mutable.update { it.copy(connected = true, code = null, status = "已连接百度网盘。可以开始同步。") }
                // Account name is optional; a successful authorization must survive a uinfo failure.
                val name = try { client.account(token.access) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                if (name != null) { credentials = connected.copy(account = name); vault.save(credentials!!); mutable.update { it.copy(account = name) } }
                localChanged()
                return@launch
            } catch (e: BaiduFailure) {
                when (e.code) { "authorization_pending" -> Unit; "slow_down" -> interval = minOf(30, interval + 5); else -> throw e }
            }
        }
        throw BaiduFailure("expired_token", "登录码已过期，请重新登录。")
    }
    private suspend fun remote(config: CloudCredentials): CloudRemote {
        var token = config.token ?: error("请先登录百度网盘。")
        if (token.expiresAt - System.currentTimeMillis() < 300000) {
            token = client.refresh(config.appKey, config.secret, token.refresh)
            val refreshed = config.copy(token = token); vault.save(refreshed); credentials = refreshed
        }
        return BaiduRemote(client, token.access)
    }
    fun sync(key: String, secret: String, root: String, catalogOnly: Boolean = false) = launch("读取云端论文列表…") {
        val config = configure(key, secret, root); val remote = remote(config)
        val temp = File.createTempFile("cloud-", ".tmp", context.cacheDir).apply { delete(); check(mkdir()) }
        try {
            val version = CloudTransfer.latest(config.root, remote)
            val catalog = version?.let { CloudTransfer.catalog(it, config.root, remote, temp) }
            mutable.update { it.copy(catalog = catalog) }
            currentCoroutineContext().ensureActive()
            if (catalogOnly) {
                update(1f, if (catalog == null) "此目录还没有云端版本。可以点击同步，将手机论文保存到网盘。" else "已获取 ${catalog.papers.size} 篇云端论文，仅下载列表，未下载 PDF。")
            } else {
                val files = store.library().papers.associate { it.hash to store.file(it) }
                if (catalog != null) {
                    val localCloud = catalog.select(files.keys)
                    if (localCloud.papers.isNotEmpty()) store.mergeCloud(localCloud, files) { fraction, detail -> update(fraction * .25f, detail) }
                    onChanged()
                }
                val local = store.captureCloud(); val combined = CloudArchive.union(catalog, local)
                val currentFiles = store.library().papers.associate { it.hash to store.file(it) }
                CloudTransfer.save(combined, currentFiles, config.root, remote, temp) { fraction, detail -> update(.25f + fraction * .75f, detail) }
                mutable.update { it.copy(catalog = combined) }
                update(1f, "同步完成：本机 ${local.papers.size} 篇已保存到云端，云端共 ${combined.papers.size} 篇。未下载其他 PDF。")
            }
        } finally { temp.deleteRecursively() }
    }
    fun download(hash: String) = launch("准备下载选中的论文…") {
        val config = credentials ?: error("请先登录百度网盘。")
        val remote = remote(config)
        val temp = File.createTempFile("cloud-", ".tmp", context.cacheDir).apply { delete(); check(mkdir()) }
        try {
            // Re-read the manifest so a stale list can never select a different account's objects.
            val version = CloudTransfer.latest(config.root, remote) ?: error("此目录还没有云端版本。")
            val catalog = CloudTransfer.catalog(version, config.root, remote, temp)
            mutable.update { it.copy(catalog = catalog) }
            val selected = catalog.select(setOf(hash)); require(selected.papers.size == 1) { "最新云端版本中没有此论文，请刷新列表。" }
            val local = store.library().papers.associate { it.hash to store.file(it) }
            val (_, files) = CloudTransfer.fetch(selected, config.root, remote, temp, local) { fraction, detail -> update(fraction * .8f, detail) }
            store.mergeCloud(selected, files) { fraction, detail -> update(.8f + fraction * .2f, detail) }
            update(1f, "已下载到手机：${selected.papers.single().title}")
        } finally { temp.deleteRecursively() }
    }
    private fun update(progress: Float, status: String) { mutable.update { it.copy(progress = progress.coerceIn(0f, 1f), status = status) } }
    /** Coalesce local writes and retry on the next launch/change; never loop on a network failure. */
    fun localChanged() {
        scope.launch {
            if (!state.value.connected) return@launch
            automatic?.cancel()
            automatic = scope.launch {
                delay(5000)
                while (state.value.busy) delay(1000)
                val config = state.value
                if (config.connected) sync(config.appKey, config.secret, config.root)
            }
        }
    }
    fun cancel() { automatic?.cancel(); task?.cancel() }
    fun disconnect() = launch("移除手机上的网盘授权…") {
        automatic?.cancel()
        vault.clear(); credentials = null
        mutable.update { CloudState(loaded = true, busy = true, root = it.root, appKey = it.appKey, status = "已断开连接，本地和云端论文均保留。") }
    }
}
