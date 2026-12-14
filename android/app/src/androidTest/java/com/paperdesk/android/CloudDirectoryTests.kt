package com.paperdesk.android

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class CloudDirectoryTests {
    private val root = "/apps/Fixture"
    private class Remote : CloudRemote {
        val files = mutableMapOf<String, ByteArray>()
        val downloads = mutableListOf<String>()
        val uploads = mutableListOf<String>()
        var beforeTransfer: () -> Unit = {}
        override suspend fun list(path: String) = files.filterKeys { it.substringBeforeLast('/') == path }.entries.mapIndexed { index, (name, bytes) ->
            BaiduFile(index.toLong(), name, name.substringAfterLast('/'), bytes.size.toLong(), false)
        }
        override suspend fun directory(path: String) { beforeTransfer() }
        override suspend fun upload(file: File, path: String, progress: (Float) -> Unit) {
            beforeTransfer()
            files[path] = file.readBytes()
            uploads.add(path)
        }
        override suspend fun download(file: BaiduFile, target: File, limit: Long, progress: (Float) -> Unit) {
            if (file.name.endsWith(".pdf")) beforeTransfer()
            downloads.add(file.path)
            target.writeBytes(files.getValue(file.path))
        }
    }

    private fun folder(name: String, parent: JSONObject? = null) = JSONObject()
        .put("id", UUID.randomUUID().toString()).put("name", name)
        .put("parentID", parent?.getString("id")).put("createdAt", 800000000.0)
    private fun paper(folder: JSONObject, file: File? = null): CloudPaper {
        val hash = file?.let { CloudArchive.hash(it) } ?: "e".repeat(64)
        return CloudPaper(JSONObject().put("id", UUID.randomUUID().toString()).put("title", "Test")
            .put("filename", "$hash.pdf").put("fingerprint", hash).put("folderID", folder.getString("id"))
            .put("pageCount", if (file == null) 2100 else 1).put("currentPage", 0)
            .put("addedAt", 800000000.0).put("lastOpenedAt", 800000000.0), emptyList(), file?.length() ?: 101L * 1024 * 1024)
    }
    private fun fixture(temp: File, name: String): File {
        val file = File(temp, "$name.pdf")
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
            page.canvas.drawText("Synthetic $name", 40f, 80f, Paint().apply { textSize = 20f })
            pdf.finishPage(page)
            file.outputStream().use { pdf.writeTo(it) }
        } finally { pdf.close() }
        return file
    }

    private fun isolated(test: suspend (LibraryStore, Remote, File) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "folders-qa-${UUID.randomUUID()}"
        val temp = File(context.cacheDir, name).apply { mkdirs() }
        val store = LibraryStore(context, "$name.db", name)
        try { test(store, Remote(), temp) }
        finally {
            store.close(); context.deleteDatabase("$name.db")
            temp.deleteRecursively(); File(context.filesDir, name).deleteRecursively()
        }
    }

    @Test fun refreshPersistsTheEntireTreeAndEmptyFoldersWithoutAnyPdfs() = isolated { store, remote, temp ->
        val first = folder("研究"); val second = folder("阅读")
        val child = folder("笔记", first); val other = folder("笔记", second)
        val empty = folder("空目录", child)
        val path = "$root/snapshots/version.json"
        remote.files[path] = CloudSnapshot(listOf(empty, other, second, child, first), listOf(paper(other))).encode().toByteArray()
        val sync = CloudLibrarySync(store, remote, root, temp, {}, { _, _ -> })
        repeat(2) { sync.sync(catalogOnly = true) }
        store.close() // The helper reopens the same on-disk database on the next query.
        val library = store.library()
        assertTrue(library.papers.isEmpty())
        assertEquals(5, library.folders.size)
        assertEquals("研究 / 笔记 / 空目录", FolderRules.path(empty.getString("id"), library.folders))
        assertEquals("阅读 / 笔记", FolderRules.path(other.getString("id"), library.folders))
        assertEquals(listOf(path, path), remote.downloads)
        assertTrue(remote.uploads.isEmpty())
        val newer = folder("仅有文件夹")
        remote.files[path] = CloudSnapshot(listOf(newer), emptyList()).encode().toByteArray()
        sync.sync(catalogOnly = true)
        assertEquals(6, store.library().folders.size)
    }

    @Test fun foldersPrecedeUploadAndSelectedDownloadAndKeepLocalIdsAcrossRenames() = isolated { store, remote, temp ->
        val local = store.createFolder("robotics", null)
        val child = store.createFolder("Local", local.id)
        val localPdf = fixture(temp, "local")
        val saved = store.importArxiv(localPdf, ArxivArticle.reference("2512.05964")!!, child.id) { _, _ -> }.first
        val parent = folder("Robotics")
        val cloudOnly = folder("Remote", parent)
        val empty = folder("Empty", cloudOnly)
        val selectedPdf = fixture(temp, "selected")
        val selected = paper(parent, selectedPdf)
        val cloudPath = "$root/objects/${selected.hash}.pdf"
        remote.files[cloudPath] = selectedPdf.readBytes()
        val path = "$root/snapshots/1000000000_original.json"
        remote.files[path] = CloudSnapshot(listOf(empty, cloudOnly, parent), listOf(selected)).encode().toByteArray()
        val sync = CloudLibrarySync(store, remote, root, temp, {}, { _, _ -> })
        remote.beforeTransfer = {
            val folders = store.library().folders
            assertEquals(4, folders.size)
            assertEquals("Robotics / Remote / Empty", FolderRules.path(empty.getString("id"), folders))
            assertEquals("Robotics / Local", FolderRules.path(child.id, folders))
        }
        sync.sync(catalogOnly = false)
        assertEquals(listOf(path), remote.downloads)
        assertEquals(1, store.library().papers.size)
        assertEquals(1, remote.uploads.count { it.endsWith(".pdf") })
        val uploaded = CloudArchive.decode(String(remote.files.getValue(remote.uploads.last())))
        assertEquals(4, uploaded.folders.size)
        assertEquals(parent.getString("id"), uploaded.folders.single { it.getString("id") == child.id }.getString("parentID"))
        assertEquals(child.id, uploaded.papers.single { it.hash == saved.hash }.document.getString("folderID"))
        assertTrue(uploaded.papers.any { it.hash == selected.hash })
        store.close()
        val newRoot = folder("Archive")
        val renamed = JSONObject(parent.toString()).put("name", "Robots").put("parentID", newRoot.getString("id"))
        val newPath = "$root/snapshots/9999999999_newer.json"
        remote.files[newPath] = CloudSnapshot(listOf(empty, cloudOnly, renamed, newRoot), listOf(selected)).encode().toByteArray()
        remote.beforeTransfer = {
            val folders = store.library().folders
            assertEquals(5, folders.size)
            assertEquals("Archive / Robots", FolderRules.path(local.id, folders))
            assertEquals("Archive / Robots / Local", FolderRules.path(child.id, folders))
        }
        sync.download(selected.hash)
        assertEquals(listOf(path, newPath, cloudPath), remote.downloads)
        assertEquals(local.id, store.library().papers.single { it.hash == selected.hash }.folderId)
        assertEquals(child.id, store.library().papers.single { it.hash == saved.hash }.folderId)
    }

    @Test fun badDirectoryOrCollisionStopsPublishAndKeepsOriginalTree() = isolated { store, remote, temp ->
        val original = store.createFolder("Original", null)
        store.createFolder("Occupied", null)
        val before = store.library()
        val path = "$root/snapshots/version.json"
        val sync = CloudLibrarySync(store, remote, root, temp, {}, { _, _ -> })
        val moved = folder("Occupied").put("id", original.id)
        val valid = CloudSnapshot(listOf(folder("New"), moved), emptyList()).encode()
        for (payload in listOf(valid, "{broken")) {
            remote.files[path] = payload.toByteArray()
            try { sync.sync(catalogOnly = false); fail("Invalid folder merge published") }
            catch (_: IllegalStateException) {} catch (_: IllegalArgumentException) {}
            assertEquals(before, store.library())
            assertTrue(remote.uploads.isEmpty())
        }
    }
}
