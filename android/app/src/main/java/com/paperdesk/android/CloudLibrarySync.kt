package com.paperdesk.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** One operation, one validated manifest and one remote-to-local folder map. */
internal class CloudLibrarySync(
    private val store: LibraryStore,
    private val remote: CloudRemote,
    private val root: String,
    private val temporary: File,
    private val onCatalog: (CloudSnapshot?) -> Unit,
    private val progress: (Float, String) -> Unit
) {
    private data class Directory(val catalog: CloudSnapshot?, val mapping: Map<String, String>)

    private suspend fun readDirectory(): Directory {
        progress(0f, "读取云端目录和论文列表…")
        val version = CloudTransfer.latest(root, remote)
        val catalog = version?.let { CloudTransfer.catalog(it, root, remote, temporary) }
        currentCoroutineContext().ensureActive()
        val mapping = if (catalog != null) {
            progress(.05f, "同步 ${catalog.folders.size} 个云端文件夹…")
            store.mergeCloudFolders(catalog.folders)
        } else emptyMap()
        onCatalog(catalog)
        currentCoroutineContext().ensureActive()
        return Directory(catalog, mapping)
    }

    private fun localFiles() = store.library().papers.associate { it.hash to store.file(it) }

    suspend fun sync(catalogOnly: Boolean) {
        val (catalog, mapping) = readDirectory()
        if (catalogOnly) {
            progress(1f, if (catalog == null) "此目录还没有云端版本。可以点击同步，将手机论文保存到网盘。"
                else "已同步 ${mapping.size} 个文件夹，云端共 ${catalog.papers.size} 篇论文。未下载 PDF。")
            return
        }
        if (catalog != null) {
            val files = localFiles()
            val shared = catalog.select(files.keys)
            if (shared.papers.isNotEmpty()) store.mergeCloud(shared, files, mapping) { fraction, detail ->
                progress(.1f + fraction * .15f, detail)
            }
        }
        val local = store.captureCloud()
        val combined = CloudArchive.union(catalog, local, mapping)
        currentCoroutineContext().ensureActive()
        CloudTransfer.save(combined, localFiles(), root, remote, temporary) { fraction, detail ->
            progress(.25f + fraction * .75f, detail)
        }
        onCatalog(combined)
        progress(1f, "已同步 ${combined.folders.size} 个文件夹，本机 ${local.papers.size} 篇已保存，云端共 ${combined.papers.size} 篇。")
    }

    suspend fun download(hash: String) {
        // Refresh even when the displayed catalog is stale, then fetch only this PDF.
        val (catalog, mapping) = readDirectory()
        val selected = catalog?.select(setOf(hash)) ?: error("此目录还没有云端版本。")
        require(selected.papers.size == 1) { "最新云端版本中没有此论文，请刷新列表。" }
        val (_, files) = CloudTransfer.fetch(selected, root, remote, temporary, localFiles()) { fraction, detail ->
            progress(.1f + fraction * .7f, detail)
        }
        store.mergeCloud(selected, files, mapping) { fraction, detail -> progress(.8f + fraction * .2f, detail) }
        progress(1f, "已下载到手机：${selected.papers.single().title}")
    }
}
