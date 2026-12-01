package com.paperdesk.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

interface CloudRemote {
    suspend fun list(path: String): List<BaiduFile>
    suspend fun directory(path: String)
    suspend fun upload(file: File, path: String, progress: (Float) -> Unit)
    suspend fun download(file: BaiduFile, target: File, limit: Long, progress: (Float) -> Unit)
}
class BaiduRemote(private val client: BaiduClient, private val token: String) : CloudRemote {
    override suspend fun list(path: String) = client.list(path, token)
    override suspend fun directory(path: String) = client.directory(path, token)
    override suspend fun upload(file: File, path: String, progress: (Float) -> Unit) = client.upload(file, path, token, progress)
    override suspend fun download(file: BaiduFile, target: File, limit: Long, progress: (Float) -> Unit) = client.download(file, target, token, limit, progress)
}
object CloudTransfer {
    suspend fun catalog(version: BaiduFile, root: String, remote: CloudRemote, temporary: File): CloudSnapshot {
        require(version.path == "${BaiduPaths.root(root)}/snapshots/${version.name}" && !version.name.contains('/') && version.name.endsWith(".json")) { "云端版本路径无效。" }
        val manifest = File(temporary, "download.json")
        remote.download(version, manifest, CloudArchive.MAX_MANIFEST) {}
        return CloudArchive.decode(manifest.readText())
    }
    suspend fun latest(root: String, remote: CloudRemote): BaiduFile? {
        val folder = BaiduPaths.root(root) + "/snapshots"
        val entries = try { remote.list(folder) } catch (e: BaiduFailure) { if (e.code !in listOf("-9", "31066")) throw e; emptyList() }
        return entries.filter { !it.directory && it.name.endsWith(".json") && it.path == "$folder/${it.name}" && !it.name.contains('/') }.maxByOrNull { it.name }
    }
    suspend fun fetch(snapshot: CloudSnapshot, root: String, remote: CloudRemote, temporary: File,
        local: Map<String, File>, progress: (Float, String) -> Unit): Pair<CloudSnapshot, Map<String, File>> {
        val root = BaiduPaths.root(root)
        CloudArchive.validateMobile(snapshot)
        val objects = if (snapshot.papers.isEmpty()) emptyList() else remote.list("$root/objects")
        val files = mutableMapOf<String, File>()
        snapshot.papers.forEachIndexed { index, paper ->
            currentCoroutineContext().ensureActive()
            val localFile = local[paper.hash]
            if (localFile != null && runCatching { CloudArchive.validateFile(localFile, paper) }.isSuccess) files[paper.hash] = localFile
            else {
                val file = objects.find { it.path == "$root/objects/${paper.hash}.pdf" && !it.directory && it.size == paper.byteCount }
                    ?: error("云端版本缺少完整的 PDF，未修改本地书库。")
                val destination = File(temporary, "${paper.hash}.pdf")
                remote.download(file, destination, ImportPolicy.MAX_BYTES) { fraction -> progress((index + fraction) / maxOf(1, snapshot.papers.size), "下载 ${index + 1}/${snapshot.papers.size}：${paper.title}") }
                CloudArchive.validateFile(destination, paper); files[paper.hash] = destination
            }
        }
        return snapshot to files
    }
    suspend fun save(snapshot: CloudSnapshot, files: Map<String, File>, root: String, remote: CloudRemote,
        temporary: File, progress: (Float, String) -> Unit) {
        val root = BaiduPaths.root(root); val json = snapshot.encode()
        // Check the entire source set before creating a published version.
        snapshot.papers.forEach { paper -> currentCoroutineContext().ensureActive(); files[paper.hash]?.let { CloudArchive.validateFile(it, paper) } }
        val parts = root.trim('/').split('/')
        for (size in 2..parts.size) remote.directory("/" + parts.take(size).joinToString("/"))
        remote.directory("$root/objects"); remote.directory("$root/snapshots")
        val existing = remote.list("$root/objects")
        snapshot.papers.forEachIndexed { index, paper ->
            currentCoroutineContext().ensureActive()
            val path = "$root/objects/${paper.hash}.pdf"; val prior = existing.find { it.path == path }
            if (prior != null) require(!prior.directory && prior.size == paper.byteCount) { "云端存在大小异常的 PDF，请检查网盘目录。" }
            else remote.upload(files[paper.hash] ?: error("云端论文的 PDF 已缺失，未发布新版本。请先在原设备修复。"), path) { fraction -> progress((index + fraction) / (snapshot.papers.size + 2), "上传 ${index + 1}/${snapshot.papers.size}：${paper.title}") }
        }
        currentCoroutineContext().ensureActive(); progress(.95f, "保存笔记和文件夹…")
        val notes = File(temporary, "notes.md").apply { writeText(snapshot.markdown()) }
        remote.upload(notes, "$root/snapshots/${snapshot.filename.removeSuffix(".json")}-notes.md") {}
        currentCoroutineContext().ensureActive()
        // Publish the manifest last: readers never see a snapshot of unfinished uploads.
        val manifest = File(temporary, "upload.json").apply { writeText(json) }
        remote.upload(manifest, "$root/snapshots/${snapshot.filename}") {}
        progress(1f, "论文和笔记已保存到百度网盘")
    }
}
