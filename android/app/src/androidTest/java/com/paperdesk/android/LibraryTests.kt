package com.paperdesk.android

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LibraryTests {
    @Test fun arxivDownloadImportsIntoNestedFolderPreservesMetadataAndDeduplicatesVersions() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>(); val name = "qa-${UUID.randomUUID()}"
        var store = LibraryStore(context, "$name.db", name)
        val fixture = File(context.cacheDir, "qa/arxiv-${UUID.randomUUID()}.pdf").apply { parentFile!!.mkdirs() }
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
            page.canvas.drawText("Synthetic arXiv import fixture", 40f, 80f, Paint().apply { textSize = 18f })
            pdf.finishPage(page); fixture.outputStream().use { pdf.writeTo(it) }
        } finally { pdf.close() }
        try {
            val parent = store.createFolder("研究", null); val child = store.createFolder("机器人", parent.id)
            val article = ArxivArticle("2512.05964v1", "Synthetic Research", listOf("Test Author"), "Summary", "2025-12-01", "cs.AI")
            val (paper, created) = store.importArxiv(fixture, article, child.id) { _, _ -> }
            assertTrue(created); assertEquals(child.id, paper.folderId); assertEquals("Synthetic Research", paper.title)
            val duplicate = store.importArxiv(fixture, article.copy(id = "2512.05964v2"), null) { _, _ -> }
            assertFalse(duplicate.second); assertEquals(child.id, duplicate.first.folderId)
            assertEquals(1, store.library().papers.size)
            val cloud = store.captureCloud().papers.single().document
            assertEquals(article.abstractUrl, cloud.getString("sourceURL")); assertEquals("Test Author", cloud.getJSONObject("arxiv").getJSONArray("authors").getString(0))
            store.close(); store = LibraryStore(context, "$name.db", name)
            assertEquals(article.id, store.library().papers.single().arxivId)
            store.open(paper).use { assertEquals(1, it.pageCount) }
            try { store.importArxiv(fixture, article, "missing-folder") { _, _ -> }; fail() } catch (_: IllegalArgumentException) { }
            assertEquals(1, store.library().papers.size)
        } finally { store.close(); context.deleteDatabase("$name.db"); File(context.filesDir, name).deleteRecursively(); fixture.delete() }
    }
    @Test fun importsIndexesDeduplicatesAndPersistsNestedFoldersNotesAndProgress() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val namespace = "qa-${UUID.randomUUID()}"; val database = "$namespace.db"
        val fixture = File(context.cacheDir, "qa/paper-${UUID.randomUUID()}.pdf").apply { parentFile!!.mkdirs() }
        val pdf = PdfDocument()
        for (index in 0..2) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
            page.canvas.drawText("PaperDesk synthetic research page ${index + 1}", 40f, 80f, Paint().apply { textSize = 18f })
            page.canvas.drawText("Evidence: policy alignment improves with references.", 40f, 115f, Paint().apply { textSize = 14f })
            pdf.finishPage(page)
        }
        fixture.outputStream().use { pdf.writeTo(it) }; pdf.close()
        var store = LibraryStore(context, database, namespace)
        try {
            val parent = store.createFolder("研究", null); val child = store.createFolder("子目录", parent.id)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".qa", fixture)
            val (paper, created) = store.import(uri, child.id) { _, _ -> }
            assertTrue(created); assertEquals(3, paper.pageCount); assertEquals(child.id, paper.folderId)
            assertEquals(3, store.pages(paper.id).size); assertTrue(store.pages(paper.id).getValue(2).contains("page 3"))
            val duplicate = store.import(uri, null) { _, _ -> }
            assertFalse(duplicate.second); assertEquals(child.id, duplicate.first.folderId)
            assertEquals(1, store.library().papers.size)
            store.position(paper, 2)
            store.save(Note(paperId = paper.id, page = 2, quote = "evidence", body = "Useful method"))
            store.save(Message(paperId = paper.id, role = "assistant", text = "Result [p3]", sources = listOf(Source(2, "Evidence"))))
            store.close(); store = LibraryStore(context, database, namespace)
            assertEquals(2, store.library().papers.single().page)
            assertEquals("研究 / 子目录", FolderRules.path(child.id, store.library().folders))
            assertEquals("Useful method", store.notes(paper.id).single().body)
            assertEquals(2, store.messages(paper.id).single().sources.single().page)
            assertTrue(store.exportNotes(paper).contains("第 3 页"))
            store.open(paper).use { assertEquals(3, it.pageCount) }
        } finally { store.close(); context.deleteDatabase(database); File(context.filesDir, namespace).deleteRecursively(); fixture.delete() }
    }
    @Test fun invalidPdfRollsBackFilesAndMetadata() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>(); val name = "qa-${UUID.randomUUID()}"
        val store = LibraryStore(context, "$name.db", name)
        val bad = File(context.cacheDir, "qa/bad-${UUID.randomUUID()}.pdf").apply { parentFile!!.mkdirs(); writeText("not a pdf") }
        try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".qa", bad)
            try { store.import(uri, null) { _, _ -> }; fail("invalid document imported") } catch (_: Exception) { }
            assertTrue(store.library().papers.isEmpty()); assertTrue(File(context.filesDir, name).listFiles()!!.isEmpty())
        } finally { store.close(); context.deleteDatabase("$name.db"); File(context.filesDir, name).deleteRecursively(); bad.delete() }
    }
}
