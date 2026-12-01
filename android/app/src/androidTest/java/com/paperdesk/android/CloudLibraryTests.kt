package com.paperdesk.android

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CloudLibraryTests {
    @Test fun onDemandImportRoundTripPreservesMacMetadataAndLocalEditsWithAtomicFailure() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>(); val namespace = "cloud-qa-${UUID.randomUUID()}"
        val temp = File(context.cacheDir, namespace).apply { mkdirs() }; val database = "$namespace.db"
        var store = LibraryStore(context, database, namespace)
        fun fixture(name: String): File {
            val file = File(temp, "$name.pdf"); val pdf = PdfDocument()
            for (i in 0..1) {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, i + 1).create())
                page.canvas.drawText("Synthetic cloud paper $name, page ${i + 1}", 40f, 80f, Paint().apply { textSize = 20f })
                pdf.finishPage(page)
            }
            file.outputStream().use { pdf.writeTo(it) }; pdf.close(); return file
        }
        try {
            val file = fixture("selected"); val unselected = fixture("cloud-only")
            val parent = Folder(name = "研究"); val child = Folder(name = "精读", parentId = parent.id)
            val folders = listOf(parent, child).map { JSONObject().put("id", it.id).put("name", it.name).put("parentID", it.parentId).put("createdAt", 800000000.5) }
            fun cloud(file: File): CloudPaper {
                val id = UUID.randomUUID().toString()
                return CloudPaper(JSONObject().put("id", id).put("title", file.name).put("filename", file.name).put("fingerprint", CloudArchive.hash(file))
                    .put("pageCount", 2).put("currentPage", 1).put("addedAt", 800000000.5).put("lastOpenedAt", 800000001.5).put("folderID", child.id)
                    .put("sourceURL", "https://arxiv.org/abs/2401.00001"), listOf(JSONObject().put("id", UUID.randomUUID().toString()).put("documentID", id)
                    .put("page", 1).put("quote", "Synthetic").put("body", "Mac note").put("createdAt", 800000000.5)
                    .put("rects", JSONArray().put(JSONObject().put("x", 40.0).put("y", 80.0).put("width", 100.0).put("height", 20.0)))), file.length())
            }
            val p1 = cloud(file); val p2 = cloud(unselected); val catalog = CloudSnapshot(folders, listOf(p1, p2))
            val selected = catalog.select(setOf(p1.hash))
            assertEquals(1, store.mergeCloud(selected, mapOf(p1.hash to file)) { _, _ -> })
            val local = store.library().papers.single(); assertEquals(p1.hash, local.hash); assertEquals(1, local.page)
            assertEquals("研究 / 精读", FolderRules.path(local.folderId, store.library().folders))
            assertTrue(store.pages(local.id).getValue(0).contains("Synthetic"))
            assertFalse(File(context.filesDir, "$namespace/${p2.hash}.pdf").exists())
            store.position(local, 0); store.move(local, null)
            store.save(Note(paperId = local.id, page = 0, body = "Mobile note"))
            repeat(2) { assertEquals(0, store.mergeCloud(selected, mapOf(p1.hash to file)) { _, _ -> }) }
            assertEquals(2, store.notes(local.id).size); assertEquals(0, store.library().papers.single().page); assertNull(store.library().papers.single().folderId)
            val captured = store.captureCloud(); val restored = captured.papers.single()
            assertEquals("https://arxiv.org/abs/2401.00001", restored.document.getString("sourceURL"))
            assertEquals(1, restored.notes.first { it.getString("body") == "Mac note" }.getJSONArray("rects").length())
            val combined = CloudArchive.union(catalog, captured)
            assertEquals(2, combined.papers.size); assertEquals(2, combined.papers.first { it.hash == p1.hash }.notes.size)
            // Simulate a v1 installation: migration adds metadata without replacing user tables.
            store.writableDatabase.execSQL("DROP TABLE cloud_metadata"); store.writableDatabase.version = 1
            store.close(); store = LibraryStore(context, database, namespace)
            assertEquals(2, store.writableDatabase.version); assertEquals(1, store.library().papers.size); assertEquals(2, store.notes(local.id).size)
            val corrupt = File(temp, "corrupt").apply { writeText("not a PDF") }
            try { store.mergeCloud(catalog, mapOf(p1.hash to file, p2.hash to corrupt)) { _, _ -> }; fail("corrupt import succeeded") } catch (_: IllegalArgumentException) {}
            assertEquals(1, store.library().papers.size); assertEquals(2, store.notes(local.id).size)
            assertFalse(File(context.filesDir, "$namespace/${p2.hash}.pdf").exists())
        } finally { store.close(); context.deleteDatabase(database); File(context.filesDir, namespace).deleteRecursively(); temp.deleteRecursively() }
    }
    @Test fun cloudCredentialsAreEncryptedAndDisconnectClearsOnlyAuthorization() {
        val context = ApplicationProvider.getApplicationContext<Context>(); val name = "qa-vault-${UUID.randomUUID()}"
        val vault = CloudVault(context, name)
        val config = CloudCredentials("synthetic-app-key", "synthetic-secret", "/apps/Test", BaiduToken("synthetic-access", "synthetic-refresh", 2000000000000), "Synthetic account")
        try {
            vault.save(config); assertEquals(config, CloudVault(context, name).read())
            val disk = context.getSharedPreferences(name, Context.MODE_PRIVATE).all.values.joinToString()
            listOf(config.appKey, config.secret, config.token!!.access, config.token.refresh).forEach { assertFalse(disk.contains(it)) }
            vault.clear(); assertNull(vault.read())
        } finally { context.deleteSharedPreferences(name) }
    }
}
