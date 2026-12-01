package com.paperdesk.android

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

class CoreTests {
    @Test fun nestedFoldersAndSiblingValidation() {
        val root = Folder("root", "机器学习"); val child = Folder("child", "生成模型", "root")
        val other = Folder("other", "生成模型")
        val folders = listOf(root, child, other)
        assertEquals("机器学习 / 生成模型", FolderRules.path("child", folders))
        assertEquals(setOf("root", "child"), FolderRules.descendants("root", folders))
        assertThrows(IllegalArgumentException::class.java) { FolderRules.validate(" 生成模型 ", "root", folders) }
        assertEquals("新目录", FolderRules.validate(" 新目录 ", "root", folders))
        assertThrows(IllegalArgumentException::class.java) { FolderRules.validate("ok", "missing", folders) }
        assertThrows(IllegalArgumentException::class.java) { FolderRules.validate("a\nb", null, folders) }
        assertThrows(IllegalArgumentException::class.java) { FolderRules.validate(" ", null, folders) }
    }
    @Test fun cyclicFolderInputCannotLoop() {
        val cycle = listOf(Folder("a", "A", "b"), Folder("b", "B", "a"))
        assertEquals(setOf("a", "b"), FolderRules.descendants("a", cycle))
        assertTrue(FolderRules.path("a", cycle).length < 20)
    }
    @Test fun wholePaperQuestionIsNotLimitedToVisiblePage() {
        val pages = mapOf(0 to "Abstract: VAE contributions", 1 to "Background", 2 to "Current unrelated details", 8 to "Conclusion: improved policy alignment")
        val sources = ContextBuilder.build("总结这篇论文的贡献", Scope.AUTO, 2, pages)
        assertTrue(sources.any { it.page == 0 }); assertTrue(sources.any { it.page == 8 })
        assertEquals(listOf(2), ContextBuilder.build("解释当前页", Scope.AUTO, 2, pages).map { it.page })
        assertEquals(listOf(1), ContextBuilder.build("anything", Scope.PAGE, 1, pages).map { it.page })
    }
    @Test fun explicitPageAndContextBudget() {
        val pages = (0..30).associateWith { "Page $it " + "long evidence ".repeat(500) }
        val sources = ContextBuilder.build("解释第 29 页", Scope.DOCUMENT, 0, pages)
        assertTrue(sources.any { it.page == 28 }); assertTrue(sources.sumOf { it.text.length } <= ContextBuilder.MAX_CHARS)
        assertTrue(sources.all { it.text.length <= 4000 })
        assertEquals(listOf(Source(20, "selected")), ContextBuilder.build("why", Scope.SELECTION, 0, pages, listOf(Source(20, "selected"))))
        assertThrows(IllegalArgumentException::class.java) { ContextBuilder.build("why", Scope.SELECTION, 0, pages) }
    }
    @Test fun boundedImportUsesContentHash() {
        val input = "synthetic fixture".toByteArray(); val a = ByteArrayOutputStream(); val b = ByteArrayOutputStream()
        assertEquals(ImportPolicy.copy(ByteArrayInputStream(input), a), ImportPolicy.copy(ByteArrayInputStream(input), b))
        assertArrayEquals(input, a.toByteArray())
        assertThrows(IllegalArgumentException::class.java) { ImportPolicy.copy(ByteArrayInputStream(byteArrayOf()), b) }
        val unlimited = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { b.fill(0); return len }
        }
        val sink = object : java.io.OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, off: Int, len: Int) {} }
        assertThrows(IllegalArgumentException::class.java) { ImportPolicy.copy(unlimited, sink) }
    }
    @Test fun apiEndpointsAreCredentialSafe() {
        assertEquals("https://example.com/v1", ModelEndpoint.root("https://example.com/v1/chat/completions/"))
        listOf("http://example.com/v1", "https://name:pass@example.com/v1", "https://example.com/v1?key=secret", "https://example.com/#fragment", "not a url").forEach {
            assertThrows(IllegalArgumentException::class.java) { ModelEndpoint.root(it) }
        }
    }
}
