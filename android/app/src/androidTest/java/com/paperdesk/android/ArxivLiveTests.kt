package com.paperdesk.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** Explicitly opt in with -Pandroid.testInstrumentationRunnerArguments.liveArxiv=true. */
class ArxivLiveTests {
    @Test fun officialSearchOrCooldownAndRealPdfDownloadImport() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveArxiv") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>(); val name = "qa-arxiv-${UUID.randomUUID()}"
        val store = LibraryStore(context, "$name.db", name); val client = ArxivClient()
        val file = File(context.cacheDir, "$name.pdf")
        val report = File(context.getExternalFilesDir(null), "arxiv-live-check.txt")
        var searchStatus = ""
        try {
            val reference = ArxivArticle.reference("2512.05964")!!
            val article = try {
                val result = client.search(reference.id)
                assertTrue(result.articles.isNotEmpty()); searchStatus = "Search API: OK"
                result.articles.first()
            } catch (e: ArxivFailure) {
                assertTrue(e.message, e.statusCode in listOf(403, 429, 503))
                assertNotNull(e.retryAt); searchStatus = "Search API: HTTP ${e.statusCode}, cooldown active"
                reference
            }
            client.download(article, file) { _, _ -> }
            val folder = store.createFolder("Live check", null)
            val (paper, created) = store.importArxiv(file, article, folder.id) { _, _ -> }
            assertTrue(created); assertTrue(paper.pageCount > 0); assertEquals(folder.id, paper.folderId)
            store.open(paper).use { assertEquals(paper.pageCount, it.pageCount) }
            report.writeText("$searchStatus\nPDF download/import: OK (${paper.pageCount} pages, ${file.length()} bytes)\n")
        } finally {
            store.close(); context.deleteDatabase("$name.db"); File(context.filesDir, name).deleteRecursively(); file.delete()
        }
    }
    @Test fun androidXmlParserAcceptsAtomAndRejectsExternalEntities() {
        val xml = """<feed xmlns="http://www.w3.org/2005/Atom" xmlns:o="http://a9.com/-/spec/opensearch/1.1/">
            <o:totalResults>1</o:totalResults><o:startIndex>0</o:startIndex><entry><id>http://arxiv.org/abs/2512.05964v1</id><title>Fixture</title></entry></feed>"""
        assertEquals("Fixture", ArxivFeed.parse(xml).articles.single().title)
        assertThrows(ArxivFailure::class.java) { ArxivFeed.parse("<!DOCTYPE feed [<!ENTITY x SYSTEM 'file:///private'>]>$xml") }
    }
}
